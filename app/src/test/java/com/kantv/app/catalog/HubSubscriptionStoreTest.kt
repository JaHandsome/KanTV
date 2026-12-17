package com.kantv.app.catalog

import androidx.core.content.edit
import com.kantv.app.data.ImportSummary
import com.kantv.app.playback.PlaybackActivityFlag
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HubSubscriptionStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()
    private val prefs = FakeSharedPreferences()
    private val appliedFile get() = File(temporaryFolder.root, "hub_subscription_payload.json")

    private fun reopen(file: File = appliedFile) =
        HubSubscriptionStore(SharedPreferencesHubSubscriptionPersistence(prefs, file))

    @Test fun metadataOnlyUpdatesDoNotOpenTheTemporaryFile() {
        val payload = File(temporaryFolder.root, "subscription.json")
        val store = reopen(payload)
        store.recordSuccess(LEGACY_PAYLOAD, "etag", 1L, 100L, applied = true)
        temporaryFolder.newFolder("subscription.json.tmp")
        store.recordAttempt(200L)
        store.recordNotModified(300L)
        assertEquals(300L, store.state().lastAttemptAtMs)
        assertEquals(100L, store.state().lastSuccessAtMs)
        assertEquals(HubSubscriptionStatus.NOT_MODIFIED, store.state().status)
        assertEquals(LEGACY_PAYLOAD, payload.readText())
    }

    @Test fun unchangedPayloadIsRestoredIfMissingAndNullDeletesIt() {
        val payload = File(temporaryFolder.root, "subscription.json")
        val persistence = SharedPreferencesHubSubscriptionPersistence(FakeSharedPreferences(), payload)
        val state = HubSubscriptionState(appliedPayload = LEGACY_PAYLOAD)
        persistence.write(state)
        assertTrue(payload.delete())
        persistence.write(state)
        assertEquals(LEGACY_PAYLOAD, payload.readText())
        payload.writeText("{}")
        persistence.write(state)
        assertEquals(LEGACY_PAYLOAD, payload.readText())
        persistence.write(state.copy(appliedPayload = null))
        assertFalse(payload.exists())
    }

    @Test fun failedLegacyMigrationKeepsInlinePayloadReadableUntilRetrySucceeds() {
        prefs.edit {
            putString("status", HubSubscriptionStatus.SUCCESS)
            putString("payload", LEGACY_PAYLOAD)
        }
        val payload = File(temporaryFolder.root, "subscription.json")
        val blocked = temporaryFolder.newFolder("subscription.json.tmp")
        val store = reopen(payload)
        assertEquals(LEGACY_PAYLOAD, store.state().appliedPayload)
        assertEquals(LEGACY_PAYLOAD, prefs.getString("payload", null))
        store.recordAttempt(25L)
        assertEquals(LEGACY_PAYLOAD, prefs.getString("payload", null))
        assertFalse(payload.exists())
        assertTrue(blocked.delete())
        assertEquals(LEGACY_PAYLOAD, store.state().appliedPayload)
        assertEquals(LEGACY_PAYLOAD, payload.readText())
        assertFalse(prefs.contains("payload"))
    }

    @Test fun failedTemporaryWritePreservesPreviousBodyAndMetadata() {
        val payload = File(temporaryFolder.root, "subscription.json")
        val store = reopen(payload)
        val previous = store.recordSuccess(LEGACY_PAYLOAD, "old", 9L, 100L, applied = true)
        temporaryFolder.newFolder("subscription.json.tmp")
        assertThrows(java.io.IOException::class.java) {
            store.recordSuccess("{}", "new", 10L, 200L, applied = true)
        }
        assertEquals(previous, store.state())
        assertEquals(LEGACY_PAYLOAD, payload.readText())
        temporaryFolder.newFolder("hub_subscription_pending_payload.json.tmp")
        assertThrows(java.io.IOException::class.java) {
            store.recordSuccess("{}", "new", 10L, 200L, applied = false)
        }
        assertEquals(previous, store.state())
        assertEquals(LEGACY_PAYLOAD, payload.readText())
    }

    @Test fun pendingFileIsAtomicAndSkippedOnMetadataWritesAndDeletedOnPromotion() {
        val payload = File(temporaryFolder.root, "hub_subscription_payload.json")
        val pending = File(temporaryFolder.root, "hub_subscription_pending_payload.json")
        fun open() = reopen(payload)
        val store = open()
        store.recordSuccess(LEGACY_PAYLOAD, "v1", 9L, 100L, applied = true)
        val next = """{"hub_schema":2,"seq":10,"channels":[]}"""
        val appliedBlock = temporaryFolder.newFolder(payload.name + ".tmp")
        val deferred = store.recordSuccess(next, "v2", 10L, 200L, applied = false, signedParamsFingerprint = "fp2")
        assertEquals(deferred, open().state())
        assertEquals(LEGACY_PAYLOAD, open().appliedPayload())
        assertEquals(LEGACY_PAYLOAD, payload.readText())
        assertEquals(next, pending.readText())
        assertEquals("fp2", deferred.signedParamsFingerprint)
        assertEquals(200L, deferred.lastSuccessAtMs)
        assertEquals(9L, deferred.lastAppliedSeq)
        assertEquals("v1", deferred.lastAppliedEtag)

        temporaryFolder.newFolder(pending.name + ".tmp")
        store.recordNotModified(300L)
        val previous = store.state()
        assertThrows(java.io.IOException::class.java) {
            store.recordSuccess("{}", "v3", 11L, 400L, applied = false)
        }
        assertEquals(previous, open().state())
        assertEquals(next, pending.readText())
        assertThrows(java.io.IOException::class.java) {
            store.recordSuccess(next, "v2", 10L, 500L, applied = true)
        }
        assertEquals(previous, open().state())

        assertTrue(appliedBlock.delete())
        val promoted = store.recordSuccess(next, "v2", 10L, 600L, applied = true)
        assertNull(promoted.pendingPayload)
        assertFalse(promoted.hasPendingApply)
        assertEquals(promoted, open().state())
        assertEquals(next, open().appliedPayload())
        assertEquals(next, payload.readText())
        assertFalse(pending.exists())
    }

    @Test fun explicitPendingBodySurvivesIdenticalValidators() {
        val store = HubSubscriptionStore()
        store.recordSuccess(LEGACY_PAYLOAD, "v1", 9L, 100L, applied = true)
        val deferred = store.recordSuccess("{}", "v1", 9L, 200L, applied = false)
        assertTrue(deferred.hasPendingApply)
        assertEquals(LEGACY_PAYLOAD, deferred.appliedPayload)
        assertEquals("{}", deferred.pendingPayload)
    }

    @Test fun failedRenameDoesNotPublishNewMetadata() {
        val payload = temporaryFolder.newFolder("subscription.json")
        val persistence = SharedPreferencesHubSubscriptionPersistence(prefs, payload)
        assertThrows(java.io.IOException::class.java) {
            persistence.write(HubSubscriptionState(seq = 1L, appliedPayload = "{}"))
        }
        assertTrue(payload.isDirectory)
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun `legacy inline payload is migrated to the payload file on first read`() {
        // v24 时代的落盘形状：payload 以内联键放在 prefs 里，尚无 payload 文件。
        prefs.edit(commit = true) {
            putString("status", HubSubscriptionStatus.SUCCESS)
            putString("etag", "\"v24\"")
            putLong("seq", 9L)
            putLong("last_attempt_at_ms", 100L)
            putLong("last_success_at_ms", 100L)
            putLong("last_applied_seq", 9L)
            putString("payload", LEGACY_PAYLOAD)
        }

        val state = SharedPreferencesHubSubscriptionPersistence(prefs, appliedFile).read()!!

        assertEquals(LEGACY_PAYLOAD, state.appliedPayload)
        assertEquals("\"v24\"", state.etag)
        assertEquals(9L, state.seq)
        assertTrue(state.hasSuccessfulSubscription)
        assertTrue(appliedFile.isFile)
        assertEquals(LEGACY_PAYLOAD, appliedFile.readText(Charsets.UTF_8))
        assertFalse("legacy inline key must be removed after migration", prefs.contains("payload"))
    }

    @Test fun `clear removes the prefs keys and deletes the payload file`() = runBlocking {
        val store = reopen()
        store.recordSuccess(LEGACY_PAYLOAD, "\"v24\"", seq = 9L, nowMs = 1_000L, applied = true)
        store.recordSuccess("{}", "v25", seq = 10L, nowMs = 2_000L, applied = false)
        val pending = File(temporaryFolder.root, "hub_subscription_pending_payload.json")
        assertTrue(pending.isFile)
        assertTrue(appliedFile.isFile)
        assertTrue(prefs.contains("status"))

        store.clear()

        assertTrue(prefs.all.isEmpty())
        assertFalse(appliedFile.exists())
        assertFalse(pending.exists())
        val state = store.state()
        assertFalse(state.hasSuccessfulSubscription)
        assertNull(state.etag)
        assertEquals(HubSubscriptionStatus.NEVER_FETCHED, state.status)
    }

    @Test fun `payload file takes precedence over a leftover legacy inline key`() {
        prefs.edit(commit = true) {
            putString("status", HubSubscriptionStatus.SUCCESS)
            putString("payload", LEGACY_PAYLOAD)
        }
        appliedFile.writeText("""{"hub_schema":1,"seq":10}""", Charsets.UTF_8)

        val state = SharedPreferencesHubSubscriptionPersistence(prefs, appliedFile).read()!!

        assertEquals("""{"hub_schema":1,"seq":10}""", state.appliedPayload)
        assertEquals("""{"hub_schema":1,"seq":10}""", appliedFile.readText(Charsets.UTF_8))
        assertFalse(prefs.contains("payload"))
    }

    @Test fun `reader instance sees payload written by another instance of the same persistence`() {
        val reader = reopen()
        val writer = reopen()

        reader.recordSuccess(LEGACY_PAYLOAD, "\"v24\"", seq = 9L, nowMs = 1_000L, applied = true)
        assertEquals(LEGACY_PAYLOAD, reader.state().appliedPayload)

        val refreshedPayload = """
            {"hub_schema":1,"seq":10,"generated_at":"2026-08-01T01:00:00+08:00","channels":[]}
        """.trimIndent()
        writer.recordSuccess(refreshedPayload, "\"v25\"", seq = 10L, nowMs = 2_000L, applied = true)

        val reread = reader.state()
        assertEquals("reader must observe the payload written by the writer instance", refreshedPayload, reread.appliedPayload)
        assertEquals(10L, reread.seq)
        assertEquals(refreshedPayload, appliedFile.readText(Charsets.UTF_8))
    }

    @Test fun `signed params fingerprint persists across store instances`() = runBlocking {
        val writer = reopen()
        val reader = reopen()

        // 旧版服务端未投递指纹：recordSuccess 不得清掉既有锚点
        writer.recordSuccess(LEGACY_PAYLOAD, "\"v24\"", seq = 9L, nowMs = 1_000L, applied = true)
        assertNull(reader.state().signedParamsFingerprint)
        writer.recordSuccess(LEGACY_PAYLOAD, "\"v24\"", seq = 9L, nowMs = 2_000L, applied = true,
            signedParamsFingerprint = "aaa111")
        writer.recordSuccess(LEGACY_PAYLOAD, "\"v24\"", seq = 9L, nowMs = 3_000L, applied = true)

        val reread = reader.state()
        assertEquals("aaa111", reread.signedParamsFingerprint)
        assertTrue("prefs 必须持久化指纹锚点", prefs.contains("signed_params_fingerprint"))

        writer.clear()
        assertNull(reader.state().signedParamsFingerprint)
    }

    @Test fun `applied etag survives a deferred success with the same seq`() {
        val writer = reopen()
        val reader = reopen()

        writer.recordSuccess(LEGACY_PAYLOAD, "\"v1\"", seq = 9L, nowMs = 1_000L, applied = true)
        writer.recordSuccess("""{"hub_schema":1,"seq":9,"channels":[]}""", "\"v2\"", seq = 9L, nowMs = 2_000L, applied = false)

        val state = reader.state()
        assertEquals("\"v2\"", state.etag)
        assertEquals("\"v1\"", state.lastAppliedEtag)
        assertEquals(9L, state.seq)
        assertEquals(9L, state.lastAppliedSeq)
        assertTrue(state.hasPendingApply)
        assertTrue(prefs.contains("last_applied_etag"))
    }

    @Test fun `repeated state reads and metadata updates hit memory cache with zero disk reads`() {
        val persistence = SharedPreferencesHubSubscriptionPersistence(prefs, appliedFile)
        val store = HubSubscriptionStore(persistence)

        store.recordSuccess(LEGACY_PAYLOAD, "\"v1\"", seq = 9L, nowMs = 1_000L, applied = true)
        val readsAfterWrite = persistence.diskReadCount

        repeat(6) {
            assertEquals(LEGACY_PAYLOAD, store.state().appliedPayload)
            assertEquals(LEGACY_PAYLOAD, store.appliedPayload())
        }
        store.recordAttempt(2_000L)
        store.recordNotModified(2_500L)
        assertEquals(LEGACY_PAYLOAD, store.state().appliedPayload)
        assertEquals(readsAfterWrite, persistence.diskReadCount)
    }

    @Test fun `failure backoff counters and retry-after persist and reset on 304 or success`() {
        val writer = reopen()
        val reader = reopen()

        writer.recordAttempt(1_000L)
        writer.recordFailure(HubSubscriptionStatus.NETWORK_TIMEOUT, 1_000L)
        assertEquals(1, reader.state().consecutiveFailures)
        assertEquals(1_000L + HubRefreshPolicy.FAILURE_BACKOFF_INITIAL_MS, reader.state().nextRetryAtMs)

        writer.recordAttempt(40_000L)
        writer.recordFailure(HubSubscriptionStatus.http(503), 40_000L, retryAfterSeconds = 60L)
        assertEquals(2, reader.state().consecutiveFailures)
        assertEquals(100_000L, reader.state().nextRetryAtMs)

        writer.recordAttempt(100_000L)
        writer.recordNotModified(100_000L)
        assertEquals(0, reader.state().consecutiveFailures)
        assertEquals(0L, reader.state().nextRetryAtMs)
    }

    private fun payload(name: String) =
        """{"hub_schema":2,"seq":9,"channels":[{"channel_id":"one","display":"$name"}]}"""

    @Test fun registryNeverPublishesPendingEvenOnFirstFetchOrColdStart() = runBlocking {
        val store = HubSubscriptionStore()
        val registry = HubRouteRegistry(store)
        val id = HubChannelIdentity.internalId("one")
        store.recordSuccess(payload("first"), null, 9, 100, applied = false)
        assertNull(registry.subscription())
        assertNull(registry.serverChannelIdForInternal(id))
        store.recordSuccess(payload("first"), "v1", 9, 200, applied = true)
        assertEquals("first", registry.subscription()?.channels?.single()?.display)
        assertEquals("one", registry.serverChannelIdForInternal(id))
        store.recordSuccess(payload("second"), "v2", 9, 300, applied = false)
        assertEquals("first", registry.subscription()?.channels?.single()?.display)
        assertEquals("first", registry.channelForInternal(id)?.display)
        assertEquals("first", HubRouteRegistry(store).subscription()?.channels?.single()?.display)
        store.clear()
        assertNull(registry.channelForInternal(id))
        assertNull(registry.serverChannelIdForInternal(id))
    }

    @Test fun bothTwoFileLayoutsRetainTheAppliedBodyWhenWatermarksDiffer() = runBlocking {
        for (hasMarker in listOf(false, true)) {
            prefs.edit(commit = true) {
                putString("status", HubSubscriptionStatus.SUCCESS)
                putLong("seq", 9L)
                putLong("last_applied_seq", 8L)
                if (hasMarker) putBoolean("has_pending_payload", true)
            }
            appliedFile.writeText(payload("active"))
            val name = if (hasMarker) appliedFile.name + ".pending" else "hub_subscription_pending_payload.json"
            File(temporaryFolder.root, name).writeText(payload("new"))
            val registry = HubRouteRegistry(reopen())
            assertEquals("active", registry.subscription()?.channels?.single()?.display)
            assertEquals(payload("new"), reopen().state().pendingPayload)
            reopen().recordNotModified(200L)
            assertEquals(payload("active"), reopen().state().appliedPayload)
            assertEquals(payload("new"), reopen().state().pendingPayload)
            reopen().clear()
            assertTrue(temporaryFolder.root.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun onlyLatestPendingSurvivesRestartAndBecomesVisibleAfterRoomReturns() = runBlocking {
        val store = reopen()
        store.recordSuccess(payload("applied"), null, 9, 100, applied = true)
        store.recordSuccess(payload("middle"), null, 9, 200, applied = false)
        store.recordSuccess(payload("latest"), null, 9, 300, applied = false)
        store.recordNotModified(350)
        store.recordFailure(HubSubscriptionStatus.NETWORK_TIMEOUT, 400)
        val reader = reopen()
        val registry = HubRouteRegistry(reader)
        assertEquals(payload("applied"), appliedFile.readText())
        assertEquals(payload("applied"), reader.state().appliedPayload)
        assertEquals(payload("latest"), reader.state().pendingPayload)
        assertTrue(reader.state().hasPendingApply)
        var count = 0
        val coordinator = HubSubscriptionCoordinator(
            store = reader,
            client = HubSubscriptionClient("https://example.invalid", HubClientIdentity(app = "test", device = "test")),
            sink = object : HubCatalogSink {
                override suspend fun applyHubSubscription(
                    subscription: HubSubscription,
                    startedAtMs: Long,
                    publish: () -> Unit,
                ): CatalogImportResult {
                    assertEquals("applied", registry.subscription()?.channels?.single()?.display)
                    assertEquals("latest", subscription.channels.single().display)
                    publish()
                    count++
                    return CatalogImportResult.Imported(ImportSummary(1, 0, emptySet()), 1, 0)
                }
            },
        )
        PlaybackActivityFlag.acquire("pending-test")
        try {
            // B1：旧版升级残留的 pending 在播放中也可后台无感补应用，不打断播放流。
            assertTrue(coordinator.applyDeferredIfAny(500) is HubRefreshOutcome.Applied)
            assertEquals(1, count)
        } finally {
            PlaybackActivityFlag.release("pending-test")
        }
        assertEquals("latest", registry.subscription()?.channels?.single()?.display)
        assertNull(coordinator.applyDeferredIfAny(700))
        assertEquals(1, count)
        assertNull(reopen().state().pendingPayload)
        assertEquals(payload("latest"), reopen().state().appliedPayload)
        assertEquals(300L, reopen().state().lastSuccessAtMs)
        assertEquals(listOf(appliedFile), temporaryFolder.root.listFiles()?.toList())
    }

    @Test fun hostRegistriesSeeTheSameScoresAndBadgesAcrossAPendingRefresh() {
        val first = """{"hub_schema":2,"seq":9,"channels":[{"channel_id":"one","routes":[
            {"route":"flv","url":"a","score":50,"media":{"label":"4K"}},
            {"route":"hls-ts","url":"b","score":90,"media":{"label":"1080p","fps":50}}
        ]}]}"""
        val second = first.replace(":50,", ":100,")
        val id = HubChannelIdentity.internalId("one")
        val channel = ChannelEntity(id, 0, null, "one", null, null, "")
        val store = reopen()
        val main = HubRouteRegistry(store)
        fun requests(registry: HubRouteRegistry) = buildCatalogPlaybackRequests(
            channel, emptyList(), registry.plansForInternal(id),
        )
        store.recordSuccess(first, "v1", 9, 100, applied = true)
        val before = requests(main)
        assertEquals(listOf("1080p · 50fps", "4K"), before.map { it.mediaLabel })
        store.recordSuccess(second, "v2", 9, 200, applied = false)
        val reopened = HubRouteRegistry(reopen())
        assertEquals(before, requests(reopened))
        assertEquals(before, requests(main))
        store.recordSuccess(second, "v2", 9, 300, applied = true)
        assertEquals(before.reversed(), requests(reopened))
        assertEquals(requests(reopened), requests(main))
    }

    @Test fun legacyFileWithDifferentSeqOrEtagIsQuarantinedUntilApplied() = runBlocking {
        for ((seq, etag) in listOf(8L to "v1", 9L to "v2")) {
            prefs.edit(commit = true) {
                putString("status", HubSubscriptionStatus.SUCCESS)
                putLong("seq", 9L)
                putLong("last_applied_seq", seq)
                putString("etag", "v1")
                putString("last_applied_etag", etag)
            }
            appliedFile.writeText(payload("pending"))
            assertNull(HubRouteRegistry(reopen()).subscription())
            assertEquals(payload("pending"), reopen().state().pendingPayload)
            assertNull(reopen().state().appliedPayload)
            assertFalse(appliedFile.exists())
            reopen().recordNotModified(300L)
            assertNull(HubRouteRegistry(reopen()).subscription())
            assertEquals(payload("pending"), reopen().state().pendingPayload)
            reopen().clear()
            assertTrue(temporaryFolder.root.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun matchingLegacyWatermarksKeepExistingPayloadAndNewImmediateSuccessSupersedesPending() = runBlocking {
        prefs.edit(commit = true) {
            putString("status", HubSubscriptionStatus.SUCCESS)
            putLong("seq", 9L)
            putLong("last_applied_seq", 9L)
        }
        appliedFile.writeText(payload("first"))
        val store = reopen()
        assertEquals("first", HubRouteRegistry(store).subscription()?.channels?.single()?.display)
        assertFalse(store.state().hasPendingApply)
        store.recordSuccess(payload("pending"), "v2", 9, 200, applied = false)
        store.recordSuccess(payload("new"), "v3", 9, 300, applied = true)
        assertEquals(payload("new"), reopen().state().appliedPayload)
        assertNull(reopen().state().pendingPayload)
        assertEquals(listOf(appliedFile), temporaryFolder.root.listFiles()?.toList())
        store.recordSuccess(payload("pending"), "v4", 9, 400, applied = false)
        store.clear()
        assertTrue(temporaryFolder.root.listFiles().orEmpty().isEmpty())
    }

    private companion object {
        /** 脱敏 fixture：形状与 v24 payload 一致，不含任何真实流地址。 */
        val LEGACY_PAYLOAD = """
            {"hub_schema":1,"seq":9,"generated_at":"2026-08-01T00:00:00+08:00","channels":[]}
        """.trimIndent()
    }
}
