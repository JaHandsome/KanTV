package com.kantv.app.catalog

import com.kantv.app.data.ImportSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * P0-2 方案 C 客户端落地：服务端 `signed_params.fingerprint`（契约加法字段）的
 * 解析、持久化锚点与变化检测。客户端不新增本地 url_key 计算，指纹变化只留痕。
 */
class HubSubscriptionCoordinatorTest {

    private class QueueTransport(private vararg val responses: HubHttpResponse) : HubHttpTransport {
        var calls = 0
            private set

        override fun get(uri: String, ifNoneMatch: String?): HubHttpResponse {
            calls++
            return responses[(calls - 1).coerceIn(responses.indices)]
        }
    }

    private class NoopSink : HubCatalogSink {
        override suspend fun applyHubSubscription(
            subscription: HubSubscription,
            startedAtMs: Long,
            publish: () -> Unit,
        ): CatalogImportResult {
            publish()
            return CatalogImportResult.Preserved(
                ImportSummary(acceptedChannels = 0, rejectedLines = 0, issueCodes = emptySet()),
            )
        }
    }

    private fun payload(seq: Long, fingerprint: String?) = """
        {
          "hub_schema": 2,
          "seq": $seq,
          "server": { "app": "1.0.0", "caps_supported": [] },
          "groups": [],
          "signed_params": {
            "global": ["token"],
            "by_host": {}${fingerprint?.let { ",\n            \"fingerprint\": \"$it\"" } ?: ""}
          },
          "channels": [
            { "channel_id": "ch1", "display": "ch1", "coverage": "ok",
              "routes": [ { "route": "hls-ts", "url": "https://a.invalid/x.m3u8",
                            "url_key": "${"a".repeat(40)}", "score": 1 } ] }
          ],
          "aliases": []
        }
    """.trimIndent()

    private fun response(body: String) = HubHttpResponse(
        code = 200,
        etag = "\"tag-${body.hashCode()}\"",
        contentType = "application/json; charset=utf-8",
        body = body.toByteArray(Charsets.UTF_8),
    )

    private fun coordinator(
        transport: HubHttpTransport,
        store: HubSubscriptionStore = HubSubscriptionStore(),
        sink: HubCatalogSink = NoopSink(),
        aliases: ChannelAliasCache? = null,
        onFingerprintChange: (previous: String?, current: String) -> Unit = { _, _ -> },
    ) = HubSubscriptionCoordinator(
        store = store,
        client = HubSubscriptionClient(
            endpoint = "http://hub.invalid",
            identity = HubClientIdentity(app = "test", device = "test"),
            transport = transport,
        ),
        sink = sink,
        aliasCache = aliases,
        onSignedParamsFingerprintChange = onFingerprintChange,
    )

    @Test fun preferenceFailureAfterCommitCannotRestoreOldRouteMetadata() = runBlocking {
        val store = HubSubscriptionStore()
        val aliases = ChannelAliasCache()
        val sink = object : HubCatalogSink {
            override suspend fun applyHubSubscription(
                subscription: HubSubscription,
                startedAtMs: Long,
                publish: () -> Unit,
            ): CatalogImportResult {
                publish()
                throw CatalogPostCommitException(IOException("preferences"))
            }
        }
        val sync = coordinator(QueueTransport(response(payload(2, null))), store, sink, aliases)
        val error = runCatching { sync.forceSync(nowMs = 100) }.exceptionOrNull()
        assertTrue(error is CatalogPostCommitException)
        assertEquals(2L, HubRouteRegistry(store, emptyList()).subscription()?.seq)
        assertEquals("ch1", aliases.current().channelIdForIdentity("ch1"))
    }

    @Test fun explicitTransportCancellationIsRethrownAfterRollingBackTheAttempt() = runBlocking {
        val store = HubSubscriptionStore()
        val cancellation = CancellationException("stopped")
        val transport = object : HubHttpTransport {
            override fun get(uri: String, ifNoneMatch: String?): HubHttpResponse = throw cancellation
        }
        val error = runCatching { coordinator(transport, store).forceSync(nowMs = 100) }.exceptionOrNull()
        assertTrue(error is CancellationException)
        // Coroutine stack-trace recovery can wrap the original cancellation on dispatcher handoff.
        assertSame(cancellation, generateSequence(error) { it.cause }.last())
        assertEquals(HubSubscriptionState(), store.state())
    }

    @Test fun clearWaitsForThePublicationAlreadyInsideTheMutationLock() = runBlocking {
        val store = HubSubscriptionStore()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val writer = launch {
            store.mutate {
                entered.complete(Unit)
                release.await()
                store.recordSuccess(payload(1, null), "old", 1, 100, applied = true)
            }
        }
        entered.await()
        val clear = async(start = CoroutineStart.UNDISPATCHED) { store.clear() }
        assertFalse(clear.isCompleted)
        release.complete(Unit)
        writer.join()
        clear.await()
        assertEquals(HubSubscriptionState(), store.state())
    }

    @Test fun rollbackBypassesPersistedRetryAndResetsFreshnessOnSuccess() = runBlocking {
        val persistence = InMemoryHubSubscriptionPersistence()
        val old = HubSubscriptionStore(persistence)
        old.recordSuccess(payload(1, null), "old", 1, 80_000, applied = true)
        old.recordFailure("HTTP_503", 90_000, retryAfterSeconds = 60)
        val reopened = HubSubscriptionStore(persistence)
        val transport = object : HubHttpTransport {
            override fun get(uri: String, ifNoneMatch: String?): HubHttpResponse {
                assertNull(ifNoneMatch)
                return response(payload(2, null))
            }
        }
        val outcome = coordinator(transport, reopened).syncIfDue(nowMs = 100)
        assertTrue(outcome is HubRefreshOutcome.Applied)
        val fresh = reopened.state()
        assertEquals(100L, fresh.lastAttemptAtMs)
        assertEquals(100L, fresh.lastSuccessAtMs)
        assertEquals(0L, fresh.nextRetryAtMs)
        assertEquals(2L, fresh.lastAppliedSeq)
        assertEquals(50L, reopened.recordNotModified(50).lastAttemptAtMs)
        assertEquals(25L, reopened.recordFailure("HTTP_503", 25).lastAttemptAtMs)
    }

    private class PausedTransport(private val result: HubHttpResponse) : HubHttpTransport {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)

        override fun get(uri: String, ifNoneMatch: String?): HubHttpResponse {
            entered.complete(Unit)
            assertTrue(release.await(5, TimeUnit.SECONDS))
            return result
        }
    }

    @Test fun clearInvalidatesBothConditionalAndFullResponsesAlreadyInFlight() = runBlocking {
        for (result in listOf(HubHttpResponse(304), response(payload(2, null)))) {
            val store = HubSubscriptionStore()
            store.recordSuccess(payload(1, null), "old", 1, 100, applied = true)
            val transport = PausedTransport(result)
            val pending = async { coordinator(transport, store).forceSync(nowMs = 200) }
            try {
                withTimeout(5_000L) { transport.entered.await() }
                store.clear()
            } finally {
                transport.release.countDown()
            }
            assertEquals(HubRefreshOutcome.Skipped("STALE"), pending.await())
            assertEquals(HubSubscriptionState(), store.state())
        }
    }

    @Test fun cancelledFetchRestoresBackoffAndDoesNotUndoANewerSameMillisecondAttempt() = runBlocking {
        for (overlap in listOf(false, true)) {
            val store = HubSubscriptionStore()
            val previous = store.recordFailure("HTTP_503", 20, retryAfterSeconds = 15)
            val transport = PausedTransport(response(payload(1, null)))
            val pending = launch { coordinator(transport, store).syncIfDue(nowMs = 20_000) }
            try {
                withTimeout(5_000L) { transport.entered.await() }
                assertEquals(HubSubscriptionStatus.UPDATING, store.state().status)
                if (overlap) {
                    coordinator(QueueTransport(response(payload(2, null))), store).forceSync(nowMs = 20_000)
                }
                pending.cancel()
            } finally {
                transport.release.countDown()
            }
            pending.join()
            assertTrue(pending.isCancelled)
            if (overlap) {
                assertEquals(2L, store.state().lastAppliedSeq)
                assertEquals(HubSubscriptionStatus.SUCCESS, store.state().status)
            } else {
                assertEquals(previous, store.state())
                assertTrue(HubRefreshPolicy.shouldRefresh(store.state(), 20_000))
            }
        }
    }

    @Test fun cancellationInsideCatalogTransactionRestoresThePreviousSnapshot() = runBlocking {
        val store = HubSubscriptionStore()
        val before = store.recordSuccess(payload(1, null), "v1", 1, 100, applied = true)
        val aliases = ChannelAliasCache()
        val published = CompletableDeferred<Unit>()
        val sink = object : HubCatalogSink {
            override suspend fun applyHubSubscription(
                subscription: HubSubscription,
                startedAtMs: Long,
                publish: () -> Unit,
            ): CatalogImportResult {
                publish()
                published.complete(Unit)
                awaitCancellation()
            }
        }
        val sync = coordinator(QueueTransport(response(payload(2, null))), store, sink, aliases)
        val job = launch { sync.forceSync(nowMs = 200) }
        withTimeout(5_000L) { published.await() }
        assertFalse(aliases.current().isEmpty)
        job.cancelAndJoin()
        assertEquals(before, store.state())
        assertTrue(aliases.current().isEmpty)
    }

    @Test fun failedDiskRollbackStillRestoresTheInMemoryAliases() = runBlocking {
        val backing = InMemoryHubSubscriptionPersistence()
        val diskFailure = IOException("restore failed")
        val store = HubSubscriptionStore(object : HubSubscriptionPersistence by backing {
            override fun write(state: HubSubscriptionState) {
                if (backing.read()?.lastAppliedSeq == 2L) throw diskFailure
                backing.write(state)
            }
        })
        val aliases = ChannelAliasCache()
        val original = aliases.current()
        val transactionFailure = IOException("commit failed")
        val sink = object : HubCatalogSink {
            override suspend fun applyHubSubscription(
                subscription: HubSubscription,
                startedAtMs: Long,
                publish: () -> Unit,
            ): CatalogImportResult {
                publish()
                assertFalse(aliases.current().isEmpty)
                throw transactionFailure
            }
        }
        val sync = coordinator(QueueTransport(response(payload(2, null))), store, sink, aliases)
        val failure = runCatching { sync.forceSync(nowMs = 100) }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(transactionFailure.message, failure?.message)
        assertSame(diskFailure, transactionFailure.suppressed.single())
        assertSame(original, aliases.current())
    }

    @Test fun storeFailureAbortsRoomPublicationAndAllowsAConsistentRetry() = runBlocking {
        val backing = InMemoryHubSubscriptionPersistence()
        var failWrite = true
        val store = HubSubscriptionStore(object : HubSubscriptionPersistence by backing {
            override fun write(state: HubSubscriptionState) {
                backing.write(state)
                if (failWrite) {
                    failWrite = false
                    throw IOException("metadata commit failed")
                }
            }
        })
        val old = payload(1, "original")
        backing.write(HubSubscriptionState(appliedPayload = old, lastAppliedSeq = 1, etag = "old"))
        val registry = HubRouteRegistry(store, emptyList())
        val aliases = ChannelAliasCache()
        val next = payload(2, "next").replace("ch1", "ch2")
        var committed = 0
        val sink = object : HubCatalogSink {
            override suspend fun applyHubSubscription(
                subscription: HubSubscription,
                startedAtMs: Long,
                publish: () -> Unit,
            ): CatalogImportResult {
                assertEquals(1L, registry.subscription()?.seq)
                publish()
                // Simulate an observer notified immediately at Room commit.
                assertEquals(subscription, registry.subscription())
                assertEquals("ch2", ChannelIdentity.resolveChannelId("ch2", aliases.current()))
                committed++
                return CatalogImportResult.Imported(ImportSummary(1, 0, emptySet()), 1, 1)
            }
        }
        val sync = coordinator(QueueTransport(response(next)), store, sink, aliases)
        assertEquals(HubRefreshOutcome.Failed(HubSubscriptionStatus.STORAGE_IO), sync.forceSync(nowMs = 100))
        assertEquals(0, committed)
        assertEquals(old, store.appliedPayload())
        assertEquals("old", store.state().etag)
        assertTrue(aliases.current().isEmpty)
        assertTrue(sync.forceSync(nowMs = 200) is HubRefreshOutcome.Applied)
        assertEquals(1, committed)
        assertEquals(2L, registry.subscription()?.seq)
    }

    @Test fun `fingerprint change is detected and new anchor is persisted`() = runBlocking {
        val store = HubSubscriptionStore()
        val seen = mutableListOf<Pair<String?, String>>()
        val coord = coordinator(
            QueueTransport(response(payload(seq = 1, fingerprint = "aaa111")), response(payload(seq = 2, fingerprint = "bbb222"))),
            store = store,
            onFingerprintChange = { previous, current -> seen.add(previous to current) },
        )

        val first = coord.refresh(nowMs = 1_000L)
        assertTrue(first is HubRefreshOutcome.Applied)
        assertEquals(listOf(null to "aaa111"), seen)   // 首次见到指纹也回调（previous=null）
        assertEquals("aaa111", store.state().signedParamsFingerprint)

        val second = coord.refresh(force = true, nowMs = 2_000L)
        assertTrue(second is HubRefreshOutcome.Applied)
        assertEquals(listOf(null to "aaa111", "aaa111" to "bbb222"), seen)
        assertEquals("bbb222", store.state().signedParamsFingerprint)
    }

    @Test fun `unchanged fingerprint does not fire callback`() = runBlocking {
        val store = HubSubscriptionStore()
        var fired = 0
        val coord = coordinator(
            QueueTransport(response(payload(seq = 1, fingerprint = "aaa111")), response(payload(seq = 2, fingerprint = "aaa111"))),
            store = store,
            onFingerprintChange = { _, _ -> fired++ },
        )
        coord.refresh(nowMs = 1_000L)
        coord.refresh(force = true, nowMs = 2_000L)
        assertEquals(1, fired)   // 仅首次（null -> aaa111）
    }

    @Test fun `legacy server without fingerprint keeps anchor and stays silent`() = runBlocking {
        val store = HubSubscriptionStore()
        var fired = 0
        val coord = coordinator(
            QueueTransport(response(payload(seq = 1, fingerprint = null))),
            store = store,
            onFingerprintChange = { _, _ -> fired++ },
        )
        coord.refresh(nowMs = 1_000L)
        assertEquals(0, fired)
        assertNull(store.state().signedParamsFingerprint)
    }
}
