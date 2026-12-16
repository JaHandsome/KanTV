package com.kantv.app.catalog

import androidx.core.content.edit
import com.kantv.app.data.ImportSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 契约 §6 的刷新语义，以及枢纽通道的端到端决策链。
 *
 * 覆盖验收要求的五类场景：首次无订阅 / 拉取失败保留旧数据 / 播放中不应用 /
 * schema 过高拒绝 / 304 不重建。
 */
class HubRefreshPolicyTest {
    @get:Rule val folder = TemporaryFolder()

    private val client = HubClientIdentity(client = "kantv", app = "0.1.8", device = "tcl-q10m-pro")

    // ---------- 纯策略 ----------

    @Test fun `first launch with no subscription is due immediately`() {
        val state = HubSubscriptionState()
        assertTrue(HubRefreshPolicy.shouldRefresh(state, nowMs = 1_000L))
        assertTrue(HubRefreshPolicy.shouldSeedBundledFallback(state, hasChannels = false))
        assertEquals(HubCatalogSource.NONE, HubRefreshPolicy.catalogSource(state, hasChannels = false))
    }

    @Test fun `pending payload from legacy upgrade is always due for promotion`() {
        val pending = HubSubscriptionState(
            etag = "\"v2\"",
            seq = 42L,
            pendingPayload = "{}",
            lastAppliedSeq = 42L,
            lastAppliedEtag = "\"v1\"",
            lastSuccessAtMs = 1_000L,
        )
        assertTrue(pending.hasPendingApply)
        assertTrue(HubRefreshPolicy.shouldApplyPending(pending, playbackActive = false))
        assertTrue(HubRefreshPolicy.shouldApplyPending(pending, playbackActive = true))
        val applied = pending.copy(appliedPayload = pending.pendingPayload, pendingPayload = null, lastAppliedEtag = "\"v2\"")
        assertFalse(HubRefreshPolicy.shouldApplyPending(applied, playbackActive = false))
    }

    @Test fun `refresh respects custom minIntervalMs and fixed 2h max payload age`() {
        val attempted = HubSubscriptionState(
            etag = "\"v1\"",
            lastAttemptAtMs = 10_000L,
            lastSuccessAtMs = 10_000L,
            appliedPayload = "{}",
        )
        assertEquals(2L * 60L * 60L * 1_000L, HubRefreshPolicy.MAX_PAYLOAD_AGE_MS)
        assertFalse(HubRefreshPolicy.shouldRefresh(attempted, nowMs = 10_000L + HubRefreshPolicy.REFRESH_INTERVAL_MS - 1))
        assertTrue(HubRefreshPolicy.shouldRefresh(attempted, nowMs = 10_000L + HubRefreshPolicy.REFRESH_INTERVAL_MS))
        assertTrue(HubRefreshPolicy.shouldRefresh(attempted, nowMs = 10_000L, force = true))

        // Foreground short cadence (e.g. 5m) triggers refresh without omitting If-None-Match before 2h.
        val fiveMinLater = 10_000L + HubRefreshPolicy.DEFAULT_FOREGROUND_INTERVAL_MS
        assertFalse(HubRefreshPolicy.shouldRefresh(attempted, nowMs = fiveMinLater - 1, minIntervalMs = HubRefreshPolicy.DEFAULT_FOREGROUND_INTERVAL_MS))
        assertTrue(HubRefreshPolicy.shouldRefresh(attempted, nowMs = fiveMinLater, minIntervalMs = HubRefreshPolicy.DEFAULT_FOREGROUND_INTERVAL_MS))
        assertFalse(HubRefreshPolicy.shouldOmitIfNoneMatch(attempted, nowMs = fiveMinLater))
        assertFalse(HubRefreshPolicy.shouldOmitIfNoneMatch(attempted, nowMs = 10_000L + 60L * 60L * 1_000L))
        assertTrue(HubRefreshPolicy.shouldOmitIfNoneMatch(attempted, nowMs = 10_000L + HubRefreshPolicy.MAX_PAYLOAD_AGE_MS))
    }

    @Test fun `failure backoff escalates 30s to 2m to 5m instead of 60m lockout`() {
        assertEquals(30_000L, HubRefreshPolicy.failureBackoffMs(1))
        assertEquals(120_000L, HubRefreshPolicy.failureBackoffMs(2))
        assertEquals(300_000L, HubRefreshPolicy.failureBackoffMs(3))
        assertEquals(300_000L, HubRefreshPolicy.failureBackoffMs(10))

        val store = HubSubscriptionStore()
        store.recordAttempt(10_000L)
        store.recordFailure(HubSubscriptionStatus.NETWORK_TIMEOUT, 10_000L)
        assertFalse(HubRefreshPolicy.shouldRefresh(store.state(), nowMs = 39_999L))
        assertTrue(HubRefreshPolicy.shouldRefresh(store.state(), nowMs = 40_000L))

        store.recordAttempt(40_000L)
        store.recordFailure(HubSubscriptionStatus.NETWORK_TIMEOUT, 40_000L)
        assertFalse(HubRefreshPolicy.shouldRefresh(store.state(), nowMs = 159_999L))
        assertTrue(HubRefreshPolicy.shouldRefresh(store.state(), nowMs = 160_000L))

        store.recordAttempt(160_000L)
        store.recordFailure(HubSubscriptionStatus.NETWORK_TIMEOUT, 160_000L)
        assertFalse(HubRefreshPolicy.shouldRefresh(store.state(), nowMs = 459_999L))
        assertTrue(HubRefreshPolicy.shouldRefresh(store.state(), nowMs = 460_000L))
    }

    @Test fun `304 keeps the previous catalog and never rebuilds`() {
        val decision = HubRefreshPolicy.decide(HubFetchOutcome.NotModified, playbackActive = false, supportedSchema = 1)
        assertEquals(HubApplyAction.KEEP_PREVIOUS, decision.action)
        assertEquals(HubApplyReason.NOT_MODIFIED, decision.reason)
        assertFalse(decision.shouldRebuildCatalog)
    }

    @Test fun `fetch failure keeps the previous catalog`() {
        val decision = HubRefreshPolicy.decide(
            HubFetchOutcome.Failed(HubSubscriptionStatus.NETWORK_UNAVAILABLE),
            playbackActive = false,
            supportedSchema = 1,
        )
        assertEquals(HubApplyAction.KEEP_PREVIOUS, decision.action)
        assertEquals(HubApplyReason.FETCH_FAILED, decision.reason)
        assertFalse(decision.shouldRebuildCatalog)
    }

    @Test fun `higher schema is rejected and flagged for reporting`() {
        val decision = HubRefreshPolicy.decide(
            fetched(schema = 3),
            playbackActive = false,
            supportedSchema = 2,
        )
        assertEquals(HubApplyAction.KEEP_PREVIOUS, decision.action)
        assertEquals(HubApplyReason.SCHEMA_UNSUPPORTED, decision.reason)
        assertTrue(decision.shouldReportSchemaMismatch)
        assertFalse(decision.shouldRebuildCatalog)
    }

    @Test fun `equal supported schema is accepted`() {
        // hub_schema=2（本机支持值）：等于时应用，不触发 schema_unsupported
        val decision = HubRefreshPolicy.decide(
            fetched(schema = 2),
            playbackActive = false,
            supportedSchema = 2,
        )
        assertEquals(HubApplyAction.APPLY, decision.action)
        assertEquals(HubApplyReason.FETCH_SUCCEEDED, decision.reason)
        assertTrue(decision.shouldRebuildCatalog)
        assertFalse(decision.shouldReportSchemaMismatch)
    }

    @Test fun `subscription applies silently during active playback under B1`() {
        val decision = HubRefreshPolicy.decide(fetched(schema = 2), playbackActive = true, supportedSchema = 2)
        assertEquals(HubApplyAction.APPLY, decision.action)
        assertEquals(HubApplyReason.FETCH_SUCCEEDED, decision.reason)
        assertTrue(decision.shouldRebuildCatalog)
    }

    @Test fun `bundled fallback is used only before the first successful subscription`() {
        assertTrue(HubRefreshPolicy.shouldSeedBundledFallback(HubSubscriptionState(), hasChannels = false))
        assertFalse(
            HubRefreshPolicy.shouldSeedBundledFallback(
                HubSubscriptionState(lastSuccessAtMs = 1L, appliedPayload = "{}"),
                hasChannels = false,
            ),
        )
        assertEquals(
            HubCatalogSource.HUB_CACHE,
            HubRefreshPolicy.catalogSource(HubSubscriptionState(lastSuccessAtMs = 1L, appliedPayload = "{}"), hasChannels = true),
        )
        assertEquals(
            HubCatalogSource.BUNDLED_FALLBACK,
            HubRefreshPolicy.catalogSource(HubSubscriptionState(), hasChannels = true),
        )
    }

    // ---------- 存储语义 ----------

    @Test fun `failing refresh preserves the last successful payload`() {
        val persistence = InMemoryHubSubscriptionPersistence()
        val store = HubSubscriptionStore(persistence)
        store.recordAttempt(1_000L)
        store.recordSuccess(PAYLOAD, "\"etag-1\"", seq = 7L, nowMs = 1_000L, applied = true)
        store.recordAttempt(2_000L)
        store.recordFailure(HubSubscriptionStatus.NETWORK_TIMEOUT, 2_000L)
        val state = store.state()
        assertEquals(PAYLOAD, state.appliedPayload)
        assertEquals(7L, state.seq)
        assertEquals(1_000L, state.lastSuccessAtMs)
        assertTrue(state.hasSuccessfulSubscription)
        assertEquals(HubSubscriptionStatus.NETWORK_TIMEOUT, state.status)
    }

    @Test fun `a stale response cannot overwrite a newer result`() = runBlocking {
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        val old = store.recordAttempt(4_000L)
        val current = store.recordAttempt(5_000L)
        store.complete(current) {
            store.recordSuccess(PAYLOAD, "\"etag-new\"", seq = 10L, nowMs = 5_000L, applied = true)
        }
        assertNull(store.complete(old) {
            store.recordSuccess("{\"hub_schema\":1,\"seq\":9}", "\"etag-old\"", seq = 9L, nowMs = 4_000L, applied = true)
        })
        assertEquals(10L, store.state().seq)
        assertEquals("\"etag-new\"", store.state().etag)
    }

    // ---------- 端到端决策链（假传输 + 假落库） ----------

    @Test fun `applied subscription rebuilds the catalog and stores the alias table`() = runBlocking {
        val transport = FakeTransport(HubHttpResponse(code = 200, etag = "\"v1\"", contentType = "application/json", body = PAYLOAD.toByteArray()))
        val sink = RecordingSink()
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        val aliasCache = ChannelAliasCache(InMemoryChannelAliasPersistence())
        val outcome = coordinator(transport, sink, store, aliasCache).refresh(force = true, nowMs = 1_000L)
        assertTrue(outcome is HubRefreshOutcome.Applied)
        assertEquals(1, sink.applied.size)
        assertEquals("\"v1\"", store.state().etag)
        assertEquals(42L, store.state().lastAppliedSeq)
        assertEquals("無線新聞台", ChannelIdentity.resolveChannelId("无线新闻", aliasCache.current()))
    }

    @Test fun `failed fetch leaves catalog and store untouched`() = runBlocking {
        val transport = FakeTransport(HubHttpResponse(code = 503))
        val sink = RecordingSink()
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        val outcome = coordinator(transport, sink, store).refresh(force = true, nowMs = 2_000L)
        assertEquals(HubRefreshOutcome.Failed(HubSubscriptionStatus.http(503)), outcome)
        assertTrue(sink.applied.isEmpty())
        assertNull(store.state().appliedPayload)
        assertEquals(HubSubscriptionStatus.http(503), store.state().status)
    }

    @Test fun `304 does not rebuild the catalog`() = runBlocking {
        val sink = RecordingSink()
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        val transport = FakeTransport(HubHttpResponse(code = 304))
        val outcome = coordinator(transport, sink, store).refresh(force = true, nowMs = 3_000L)
        assertEquals(HubRefreshOutcome.Unchanged, outcome)
        assertTrue(sink.applied.isEmpty())
        assertEquals(HubSubscriptionStatus.NOT_MODIFIED, store.state().status)
    }

    @Test fun `if none match is sent only after a successful subscription`() = runBlocking {
        val sink = RecordingSink()
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        val transport = FakeTransport(
            HubHttpResponse(code = 200, etag = "\"v2\"", contentType = "application/json", body = PAYLOAD.toByteArray()),
            HubHttpResponse(code = 304),
        )
        val coordinator = coordinator(transport, sink, store)
        coordinator.refresh(force = true, nowMs = 1_000L)
        assertNull(transport.observedIfNoneMatch.first())
        coordinator.refresh(force = true, nowMs = 2_000L)
        assertEquals("\"v2\"", transport.observedIfNoneMatch.last())
    }

    @Test fun `payload older than two refresh intervals must be revalidated unconditionally`() {
        assertEquals(2 * HubRefreshPolicy.REFRESH_INTERVAL_MS, HubRefreshPolicy.MAX_PAYLOAD_AGE_MS)
        val state = HubSubscriptionState(
            etag = "\"v1\"",
            appliedPayload = "{}",
            lastAttemptAtMs = 10_000L,
            lastSuccessAtMs = 10_000L,
        )
        assertFalse(HubRefreshPolicy.shouldOmitIfNoneMatch(state, nowMs = 10_000L + HubRefreshPolicy.MAX_PAYLOAD_AGE_MS - 1))
        assertTrue(HubRefreshPolicy.shouldOmitIfNoneMatch(state, nowMs = 10_000L + HubRefreshPolicy.MAX_PAYLOAD_AGE_MS))
    }

    @Test fun `stale payload omits if-none-match so the server must answer 200`() = runBlocking {
        val transport = FakeTransport(
            HubHttpResponse(code = 200, etag = "\"v3\"", contentType = "application/json", body = PAYLOAD.toByteArray()),
        )
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        store.recordSuccess(PAYLOAD, "\"v1\"", seq = 41L, nowMs = 1_000L, applied = true)

        val outcome = coordinator(transport, RecordingSink(), store)
            .refresh(force = true, nowMs = 1_000L + HubRefreshPolicy.MAX_PAYLOAD_AGE_MS)

        assertTrue(outcome is HubRefreshOutcome.Applied)
        assertNull(transport.observedIfNoneMatch.single())
        assertEquals("\"v3\"", store.state().etag)
    }

    @Test fun `fresh payload still sends the stored etag and 304 handling is unchanged`() = runBlocking {
        val transport = FakeTransport(HubHttpResponse(code = 304))
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        store.recordSuccess(PAYLOAD, "\"v1\"", seq = 41L, nowMs = 1_000L, applied = true)

        val outcome = coordinator(transport, RecordingSink(), store)
            .refresh(force = true, nowMs = 1_000L + HubRefreshPolicy.MAX_PAYLOAD_AGE_MS - 1)

        assertEquals(HubRefreshOutcome.Unchanged, outcome)
        assertEquals("\"v1\"", transport.observedIfNoneMatch.single())
        assertEquals(HubSubscriptionStatus.NOT_MODIFIED, store.state().status)
    }

    @Test fun `higher schema is rejected without touching the catalog`() = runBlocking {
        // 本机支持值=2，服务端回 3 → 拒绝应用（§5.2 高于自身支持值即拒绝）
        val higherSchema = PAYLOAD.replace("\"hub_schema\": 2", "\"hub_schema\": 3")
        val transport = FakeTransport(
            HubHttpResponse(code = 200, etag = "\"v9\"", contentType = "application/json", body = higherSchema.toByteArray()),
        )
        val sink = RecordingSink()
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        val notes = mutableListOf<HubNotice>()
        val outcome = coordinator(transport, sink, store, onNote = notes::add).refresh(force = true, nowMs = 4_000L)
        assertEquals(HubRefreshOutcome.SchemaUnsupported(3), outcome)
        assertTrue(sink.applied.isEmpty())
        assertEquals(HubSubscriptionStatus.SCHEMA_UNSUPPORTED, store.state().status)
        // v1.1 §5.2：协议级事件通过 notices[] 上报（detail 只写协商事实，不含 URL/凭据）
        assertEquals(
            listOf(HubNotice(HubNotice.CODE_SCHEMA_UNSUPPORTED, "client supports 2, server sent 3")),
            notes,
        )
    }

    @Test fun `subscription fetched during playback applies silently without pending lag`() = runBlocking {
        val transport = FakeTransport(
            HubHttpResponse(code = 200, etag = "\"v3\"", contentType = "application/json", body = PAYLOAD.toByteArray()),
        )
        val sink = RecordingSink()
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        val aliasCache = ChannelAliasCache(InMemoryChannelAliasPersistence())
        val coordinator = coordinator(transport, sink, store, aliasCache)

        val applied = coordinator.refresh(force = true, playbackActive = { true }, nowMs = 5_000L)
        assertTrue(applied is HubRefreshOutcome.Applied)
        assertEquals(1, sink.applied.size)
        assertEquals(PAYLOAD, store.state().appliedPayload)
        assertNull(store.state().pendingPayload)
        assertFalse(store.state().hasPendingApply)
        assertEquals("無線新聞台", ChannelIdentity.resolveChannelId("无线新闻", aliasCache.current()))
    }

    @Test fun `legacy pending payload with changed etag and same seq promotes cleanly`() = runBlocking {
        val updated = PAYLOAD.replace("token=B", "token=C").replace("\"无线新闻\"", "\"新别名\"")
        val sink = RecordingSink()
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        val aliases = ChannelAliasCache(InMemoryChannelAliasPersistence())
        val coordinator = coordinator(FakeTransport(), sink, store, aliases)
        val registry = HubRouteRegistry(store)
        val id = HubChannelIdentity.internalId("無線新聞台")

        store.recordSuccess(PAYLOAD, "\"v1\"", seq = 42L, nowMs = 1_000L, applied = true)
        store.recordSuccess(updated, "\"v2\"", seq = 42L, nowMs = 2_000L, applied = false)
        assertTrue(registry.plansForInternal(id).single().uri.endsWith("token=B"))

        val applied = coordinator.applyDeferredIfAny(nowMs = 3_000L, playbackActive = { true })
        assertTrue(applied is HubRefreshOutcome.Applied)
        assertEquals(updated, store.state().appliedPayload)
        assertNull(store.state().pendingPayload)
        assertEquals("\"v2\"", store.state().lastAppliedEtag)
        assertEquals("無線新聞台", ChannelIdentity.resolveChannelId("新别名", aliases.current()))
        assertTrue(registry.plansForInternal(id).single().uri.endsWith("token=C"))
        assertEquals("https://example.invalid/news.m3u8?sig=A&token=C", sink.applied.last().channels.single().routes.single().url)
        assertNull(coordinator.applyDeferredIfAny(nowMs = 4_000L))
    }

    @Test fun legacyDeferredBodyIsPromotedOnceWithoutFetching() = runBlocking {
        val prefs = FakeSharedPreferences()
        prefs.edit(commit = true) {
            putString("status", HubSubscriptionStatus.SUCCESS)
            putLong("seq", 42L)
            putLong("last_applied_seq", 41L)
            putLong("last_success_at_ms", 1_000L)
            putString("payload", PAYLOAD)
        }
        val file = folder.root.resolve("subscription.json")
        val store = HubSubscriptionStore(SharedPreferencesHubSubscriptionPersistence(prefs, file))
        assertNull(HubRouteRegistry(store).subscription())
        val sink = RecordingSink()
        val transport = FakeTransport()
        val coordinator = coordinator(transport, sink, store)

        assertTrue(coordinator.applyDeferredIfAny(2_000L) { false } is HubRefreshOutcome.Applied)
        assertEquals(42L, sink.applied.single().seq)
        assertEquals(42L, store.state().lastAppliedSeq)
        assertEquals(1_000L, store.state().lastSuccessAtMs)
        assertEquals(PAYLOAD, store.appliedPayload())
        assertNull(store.state().pendingPayload)
        assertNull(coordinator.applyDeferredIfAny(3_000L))
        assertEquals(0, transport.calls)
    }

    @Test fun `not-due refresh promotes any legacy pending payload without touching network`() = runBlocking {
        val updated = PAYLOAD.replace("token=B", "token=C")
        val transport = FakeTransport()
        val sink = RecordingSink()
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        val coordinator = coordinator(transport, sink, store)

        store.recordAttempt(1_000L)
        store.recordSuccess(PAYLOAD, "\"v1\"", seq = 42L, nowMs = 1_000L, applied = true)
        store.recordAttempt(2_000L)
        store.recordSuccess(updated, "\"v2\"", seq = 42L, nowMs = 2_000L, applied = false)

        val caughtUp = coordinator.refresh(force = false, playbackActive = { true }, nowMs = 3_000L)
        assertTrue(caughtUp is HubRefreshOutcome.Applied)
        assertEquals(0, transport.calls)
        assertEquals(
            "https://example.invalid/news.m3u8?sig=A&token=C",
            sink.applied.last().channels.single().routes.single().url,
        )
        assertFalse(store.state().hasPendingApply)
    }

    @Test fun `304 promotes legacy pending payload without re-fetching`() = runBlocking {
        val updated = PAYLOAD.replace("token=B", "token=C")
        val transport = FakeTransport(HubHttpResponse(code = 304))
        val sink = RecordingSink()
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        val coordinator = coordinator(transport, sink, store)

        store.recordSuccess(PAYLOAD, "\"v1\"", seq = 42L, nowMs = 1_000L, applied = true)
        store.recordSuccess(updated, "\"v2\"", seq = 42L, nowMs = 2_000L, applied = false)

        val caughtUp = coordinator.refresh(force = true, playbackActive = { false }, nowMs = 3_000L)
        assertTrue(caughtUp is HubRefreshOutcome.Applied)
        assertEquals(1, sink.applied.size)
        assertEquals(
            "https://example.invalid/news.m3u8?sig=A&token=C",
            sink.applied.last().channels.single().routes.single().url,
        )
        assertFalse(store.state().hasPendingApply)
        assertEquals("\"v2\"", transport.observedIfNoneMatch.last())
    }

    @Test fun `failed refresh preserves last-good snapshot and honors 503 retry-after`() = runBlocking {
        val transport = FakeTransport(
            HubHttpResponse(code = 200, etag = "\"v1\"", contentType = "application/json", body = PAYLOAD.toByteArray()),
            HubHttpResponse(code = 503, retryAfterSeconds = 60L),
            HubHttpResponse(code = 304),
        )
        val sink = RecordingSink()
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        val coordinator = coordinator(transport, sink, store)

        assertTrue(coordinator.forceSync(nowMs = 1_000L) is HubRefreshOutcome.Applied)
        assertEquals(
            HubRefreshOutcome.Failed(HubSubscriptionStatus.http(503)),
            coordinator.syncIfDue(minIntervalMs = 20_000L, nowMs = 30_000L),
        )
        assertEquals(PAYLOAD, store.state().appliedPayload)
        assertEquals(90_000L, store.state().nextRetryAtMs)

        // Within 60s Retry-After window: skipped even if minIntervalMs is 15s.
        assertEquals(
            HubRefreshOutcome.Skipped("NOT_DUE"),
            coordinator.syncIfDue(minIntervalMs = 15_000L, nowMs = 89_999L),
        )
        assertEquals(2, transport.calls)

        // Exactly at 60s Retry-After boundary: retries and resets backoff on 304.
        assertEquals(
            HubRefreshOutcome.Unchanged,
            coordinator.syncIfDue(minIntervalMs = HubRefreshPolicy.REFRESH_INTERVAL_MS, nowMs = 90_000L),
        )
        assertEquals(3, transport.calls)
        assertEquals(0, store.state().consecutiveFailures)
        assertEquals(0L, store.state().nextRetryAtMs)
    }

    @Test fun `syncForPlaybackRecovery throttles 20s and returns true only on newer applied payload`() = runBlocking {
        val updated = PAYLOAD.replace("token=B", "token=HEALED")
        val transport = FakeTransport(
            HubHttpResponse(code = 200, etag = "\"v1\"", contentType = "application/json", body = PAYLOAD.toByteArray()),
            HubHttpResponse(code = 304),
            HubHttpResponse(code = 200, etag = "\"v2\"", contentType = "application/json", body = updated.toByteArray()),
            HubHttpResponse(code = 200, etag = "\"v2\"", contentType = "application/json", body = updated.toByteArray()),
        )
        val sink = RecordingSink()
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        val coordinator = coordinator(transport, sink, store)

        // Initial apply.
        assertTrue(coordinator.syncIfDue(minIntervalMs = 20_000L, nowMs = 1_000L) is HubRefreshOutcome.Applied)

        // Within 20s throttle -> false, 0 extra network calls.
        assertFalse(coordinator.syncForPlaybackRecovery(minIntervalMs = 20_000L, nowMs = 15_000L))
        assertEquals(1, transport.calls)

        // At 20s -> 304 Not Modified -> false.
        assertFalse(coordinator.syncForPlaybackRecovery(minIntervalMs = 20_000L, nowMs = 21_000L))
        assertEquals(2, transport.calls)

        // At next 20s -> server returns healed payload (even during active playback!) -> true.
        assertTrue(coordinator.syncForPlaybackRecovery(minIntervalMs = 20_000L, nowMs = 41_000L))
        assertEquals(3, transport.calls)
        assertEquals(updated, store.state().appliedPayload)
        assertEquals(
            "https://example.invalid/news.m3u8?sig=A&token=HEALED",
            sink.applied.last().channels.single().routes.single().url,
        )

        // Unchanged 200 (identical payload & etag after max payload age) -> returns false.
        assertFalse(
            coordinator.syncForPlaybackRecovery(
                minIntervalMs = 20_000L,
                nowMs = 41_000L + HubRefreshPolicy.MAX_PAYLOAD_AGE_MS,
            ),
        )
        assertEquals(4, transport.calls)
    }

    @Test fun `syncOnPlaybackFailed honors 15s debounce and applies updated lineup`() = runBlocking {
        val updated = PAYLOAD.replace("token=B", "token=FRESH")
        val transport = FakeTransport(
            HubHttpResponse(code = 200, etag = "\"v1\"", contentType = "application/json", body = PAYLOAD.toByteArray()),
            HubHttpResponse(code = 200, etag = "\"v2\"", contentType = "application/json", body = updated.toByteArray()),
        )
        val sink = RecordingSink()
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        val coordinator = coordinator(transport, sink, store)

        assertTrue(coordinator.forceSync(nowMs = 1_000L) is HubRefreshOutcome.Applied)
        assertEquals(
            HubRefreshOutcome.Skipped("NOT_DUE"),
            coordinator.syncOnPlaybackFailed(nowMs = 10_000L),
        )
        assertEquals(1, transport.calls)

        val healed = coordinator.syncOnPlaybackFailed(nowMs = 16_000L)
        assertTrue(healed is HubRefreshOutcome.Applied)
        assertEquals(2, transport.calls)
        assertEquals(updated, store.state().appliedPayload)
    }

    @Test fun `invalid payload is treated as a failure and keeps the previous result`() = runBlocking {
        val transport = FakeTransport(
            HubHttpResponse(code = 200, etag = "\"bad\"", contentType = "application/json", body = "not json".toByteArray()),
        )
        val sink = RecordingSink()
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        val outcome = coordinator(transport, sink, store).refresh(force = true, nowMs = 7_000L)
        assertEquals(HubRefreshOutcome.Failed(HubSubscriptionStatus.INVALID_PAYLOAD), outcome)
        assertTrue(sink.applied.isEmpty())
    }

    @Test fun `wrong content type is rejected`() = runBlocking {
        val transport = FakeTransport(
            HubHttpResponse(code = 200, contentType = "text/html", body = PAYLOAD.toByteArray()),
        )
        val outcome = coordinator(transport, RecordingSink(), HubSubscriptionStore(InMemoryHubSubscriptionPersistence()))
            .refresh(force = true, nowMs = 8_000L)
        assertEquals(HubRefreshOutcome.Failed(HubSubscriptionStatus.CONTENT_TYPE_INVALID), outcome)
    }

    @Test fun `older in-flight refresh cannot replace a newer catalog`() = runBlocking {
        val updated = PAYLOAD.replace("token=B", "token=C")
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val slow = FakeTransport(
            HubHttpResponse(code = 200, etag = "\"v1\"", contentType = "application/json", body = PAYLOAD.toByteArray()),
            onRequest = {
                entered.complete(Unit)
                assertTrue(release.await(5, TimeUnit.SECONDS))
            },
        )
        val fast = FakeTransport(
            HubHttpResponse(code = 200, etag = "\"v2\"", contentType = "application/json", body = updated.toByteArray()),
        )
        val sink = RecordingSink()
        val store = HubSubscriptionStore()
        val first = async { coordinator(slow, sink, store).refresh(force = true, nowMs = 5_000L) }
        try {
            withTimeout(5_000L) { entered.await() }
            // 后发的请求遇到时钟回拨，仍必须胜出。
            assertTrue(coordinator(fast, sink, store).refresh(nowMs = 1_000L) is HubRefreshOutcome.Applied)
        } finally {
            release.countDown()
        }
        val stale = first.await()
        assertEquals(1_000L, store.state().lastAttemptAtMs)
        assertEquals(HubRefreshOutcome.Skipped("STALE"), stale)
        assertEquals(1, sink.applied.size)
        assertEquals(
            "https://example.invalid/news.m3u8?sig=A&token=C",
            sink.applied.single().channels.single().routes.single().url,
        )
        assertEquals("\"v2\"", store.state().etag)
        assertEquals("\"v2\"", store.state().lastAppliedEtag)
    }

    @Test fun `playback state changes during fetch still apply cleanly under B1`() = runBlocking {
        var playing = false
        val transport = FakeTransport(
            HubHttpResponse(code = 200, etag = "\"v1\"", contentType = "application/json", body = PAYLOAD.toByteArray()),
            onRequest = { playing = true },
        )
        val sink = RecordingSink()
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        val outcome = coordinator(transport, sink, store).refresh(
            force = true,
            playbackActive = { playing },
            nowMs = 2_000L,
        )
        assertTrue(outcome is HubRefreshOutcome.Applied)
        assertEquals(1, sink.applied.size)
        assertFalse(store.state().hasPendingApply)
    }

    @Test fun `applying a legacy deferred payload does not discard the refresh already in flight`() = runBlocking {
        val pending = PAYLOAD.replace("token=B", "token=C")
        val latest = PAYLOAD.replace("token=B", "token=D")
        val transport = FakeTransport(
            HubHttpResponse(code = 200, etag = "\"v3\"", contentType = "application/json", body = latest.toByteArray()),
        )
        val sink = RecordingSink()
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        val coordinator = coordinator(transport, sink, store)

        store.recordSuccess(PAYLOAD, "\"v1\"", seq = 42L, nowMs = 1_000L, applied = true)
        store.recordSuccess(pending, "\"v2\"", seq = 42L, nowMs = 2_000L, applied = false)
        // 下一轮已经记了尝试、响应还在路上。补应用的墙钟更晚，不能把这次响应判成过期。
        store.recordAttempt(3_000L)
        assertTrue(coordinator.applyDeferredIfAny(nowMs = 3_500L) is HubRefreshOutcome.Applied)
        assertEquals(
            "https://example.invalid/news.m3u8?sig=A&token=C",
            sink.applied.last().channels.single().routes.single().url,
        )

        val inFlight = coordinator.refresh(force = true, playbackActive = { false }, nowMs = 3_000L)
        assertTrue(inFlight is HubRefreshOutcome.Applied)
        assertEquals(
            "https://example.invalid/news.m3u8?sig=A&token=D",
            sink.applied.last().channels.single().routes.single().url,
        )
        assertEquals("\"v3\"", store.state().etag)
        assertEquals("\"v3\"", store.state().lastAppliedEtag)
        assertFalse(store.state().hasPendingApply)
    }

    @Test fun earlierPromotionTimeCannotLeaveRegistryBehindTheCatalog() = runBlocking {
        val v2 = PAYLOAD.replace("token=B", "token=C").replace("\"seq\": 42", "\"seq\": 43")
        val store = HubSubscriptionStore()
        val registry = HubRouteRegistry(store)
        val sink = RecordingSink()
        val coordinator = coordinator(FakeTransport(), sink, store)
        store.recordSuccess(PAYLOAD, "\"v1\"", seq = 42L, nowMs = 1_000L, applied = true)
        store.recordSuccess(v2, "\"v2\"", seq = 43L, nowMs = 2_000L, applied = false)
        assertEquals(42L, registry.subscription()?.seq)
        assertEquals(v2, store.state().pendingPayload)

        val stale = store.recordAttempt(3_500L)
        store.recordAttempt(4_000L)
        assertTrue(coordinator.applyDeferredIfAny(nowMs = 3_000L) is HubRefreshOutcome.Applied)
        assertEquals(listOf(43L), sink.applied.map { it.seq })
        assertEquals(v2, store.appliedPayload())
        assertEquals(sink.applied.last(), registry.subscription())
        val promoted = store.state()
        assertNull(promoted.pendingPayload)
        assertEquals("\"v2\"", promoted.lastAppliedEtag)
        assertEquals(43L, promoted.lastAppliedSeq)
        assertEquals(4_000L, promoted.lastAttemptAtMs)
        assertEquals(2_000L, promoted.lastSuccessAtMs)
        assertNull(coordinator.applyDeferredIfAny(nowMs = 4_100L))
        assertNull(store.complete(stale) {
            store.recordSuccess(PAYLOAD, "\"v1\"", 42L, 3_500L, applied = true)
        })
        assertEquals(promoted, store.state())
    }

    @Test fun `deferred apply does not restart the payload freshness clock`() = runBlocking {
        val updated = PAYLOAD.replace("token=B", "token=C")
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        val coordinator = coordinator(FakeTransport(), RecordingSink(), store)
        val fetchedAt = 2_000L
        val applyAt = fetchedAt + 90 * 60 * 1_000L

        store.recordSuccess(PAYLOAD, "\"v1\"", seq = 42L, nowMs = 1_000L, applied = true)
        store.recordSuccess(updated, "\"v2\"", seq = 42L, nowMs = fetchedAt, applied = false)
        assertTrue(coordinator.applyDeferredIfAny(nowMs = applyAt) is HubRefreshOutcome.Applied)

        val state = store.state()
        assertEquals(fetchedAt, state.lastSuccessAtMs)
        assertEquals("\"v2\"", state.lastAppliedEtag)
        assertFalse(state.hasPendingApply)
        assertFalse(HubRefreshPolicy.shouldOmitIfNoneMatch(state, fetchedAt + HubRefreshPolicy.MAX_PAYLOAD_AGE_MS - 1))
        assertTrue(HubRefreshPolicy.shouldOmitIfNoneMatch(state, fetchedAt + HubRefreshPolicy.MAX_PAYLOAD_AGE_MS))
    }

    @Test fun `not due refresh never touches the network`() = runBlocking {
        val transport = FakeTransport()
        val store = HubSubscriptionStore(InMemoryHubSubscriptionPersistence())
        store.recordAttempt(1_000L)
        val outcome = coordinator(transport, RecordingSink(), store).refresh(force = false, nowMs = 1_500L)
        assertEquals(HubRefreshOutcome.Skipped("NOT_DUE"), outcome)
        assertEquals(0, transport.calls)
    }

    // ---------- 辅助 ----------

    private fun fetched(schema: Int): HubFetchOutcome {
        val payload = PAYLOAD.replace("\"hub_schema\": 2", "\"hub_schema\": $schema")
        val parsed = HubSubscriptionParser.parse(payload) as HubParseOutcome.Parsed
        return HubFetchOutcome.Fetched(payload, parsed.subscription, "\"etag\"", parsed.skippedChannels)
    }

    private fun coordinator(
        transport: HubHttpTransport,
        sink: HubCatalogSink,
        store: HubSubscriptionStore,
        aliasCache: ChannelAliasCache? = null,
        onNote: (HubNotice) -> Unit = {},
    ): HubSubscriptionCoordinator = HubSubscriptionCoordinator(
        store = store,
        client = HubSubscriptionClient(
            endpoint = "http://192.168.1.10:8420",
            identity = client,
            transport = transport,
        ),
        sink = sink,
        aliasCache = aliasCache,
        supportedSchema = 2,
        onProtocolNote = onNote,
    )

    private class FakeTransport(
        private vararg val responses: HubHttpResponse,
        private val onRequest: () -> Unit = {},
    ) : HubHttpTransport {
        val observedIfNoneMatch = mutableListOf<String?>()
        var calls = 0
            private set

        override fun get(uri: String, ifNoneMatch: String?): HubHttpResponse {
            onRequest()
            observedIfNoneMatch += ifNoneMatch
            val response = responses.getOrElse(calls) { responses.lastOrNull() ?: HubHttpResponse(500) }
            calls++
            return response
        }
    }

    private class RecordingSink : HubCatalogSink {
        val applied = mutableListOf<HubSubscription>()

        override suspend fun applyHubSubscription(
            subscription: HubSubscription,
            startedAtMs: Long,
            publish: () -> Unit,
        ): CatalogImportResult {
            publish()
            applied += subscription
            return CatalogImportResult.Imported(
                summary = ImportSummary(subscription.channels.size, 0, emptySet()),
                channelCount = subscription.channels.size,
                sourceCount = subscription.channels.sumOf { it.routes.size },
            )
        }
    }

    private companion object {
        val PAYLOAD = """
            {
              "hub_schema": 2,
              "seq": 42,
              "generated_at": "2026-09-11T19:00:00+08:00",
              "server": { "app": "1.3.0", "caps_supported": ["hls-ts","dash-clearkey","web-embed"] },
              "groups": [ { "id": "hk_tw", "title": "🌊港澳台", "order": 4 } ],
              "channels": [
                {
                  "channel_id": "無線新聞台",
                  "display": "无线新闻台",
                  "group_id": "hk_tw",
                  "logo": "https://example.invalid/logo.png",
                  "epg_id": "無線新聞台",
                  "coverage": "ok",
                  "routes": [
                    {
                      "route": "hls-ts",
                      "url": "https://example.invalid/news.m3u8?sig=A&token=B",
                      "container": "ts",
                      "quality": "1080p",
                      "score": 92,
                      "verified_at": "2026-09-11T18:30:00+08:00"
                    }
                  ],
                  "fallback": { "route": "web-embed", "url": "https://news.tvb.com/tc/live/83" }
                }
              ],
              "aliases": [ { "name": "无线新闻", "channel_id": "無線新聞台" } ]
            }
        """.trimIndent()
    }
}
