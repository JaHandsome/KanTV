package com.kantv.app.catalog

import androidx.work.ExistingWorkPolicy
import com.kantv.app.data.ImportIssue
import com.kantv.app.data.ImportSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PlaylistRefreshPolicyTest {
    private val nowMs = 2 * PlaylistRefreshPolicy.REFRESH_INTERVAL_MS

    @Test fun rollbackIsDueImmediatelyButOnlyTheLatestAttemptMayWrite() {
        val original = subscription(nowMs + 1, nowMs - 1, "rollback")
        assertTrue(PlaylistRefreshPolicy.shouldRefresh(original, nowMs))
        val first = PlaylistAttempt(nowMs)
        val updating = requireNotNull(first.begin(original))
        assertEquals(nowMs, updating.lastAttemptAtMs)
        val newer = PlaylistAttempt(100)
        assertTrue(newer.claim(original.id))
        assertFalse(first.claim(original.id))
        assertEquals(null, first.rollback(updating))
        assertTrue(PlaylistAttempt(100).claim(original.id))
        assertFalse(newer.claim(original.id))
        assertFalse(PlaylistRefreshPolicy.shouldRefresh(original.copy(lastAttemptAtMs = 100, lastSuccessAtMs = nowMs), 101))
    }

    @Test fun cancellationRestoresOnlyThePreviousOwner() {
        val row = subscription(100, 50, "previous-owner")
        val stale = PlaylistAttempt()
        val previous = PlaylistAttempt()
        val worker = PlaylistAttempt()
        assertTrue(previous.claim(row.id))
        val updating = requireNotNull(worker.begin(row))
        assertFalse(previous.claim(row.id))
        assertEquals(row, worker.rollback(updating))
        assertFalse(stale.claim(row.id))
        assertTrue(previous.claim(row.id))
        assertEquals(null, worker.rollback(updating))
    }

    @Test fun cancellationBeforeTheAttemptWriteCommitsReleasesItsToken() {
        val original = subscription(100, 50, "uncommitted")
        val manual = PlaylistAttempt()
        val worker = PlaylistAttempt()
        requireNotNull(worker.begin(original))
        assertEquals(null, worker.rollback(original))
        assertTrue(manual.claim(original.id))
    }

    @Test fun cancellationAfterCompletionCannotReopenAnOlderImport() {
        val original = subscription(100, 50, "completed")
        val manual = PlaylistAttempt()
        val worker = PlaylistAttempt()
        val updating = requireNotNull(worker.begin(original))
        val completed = updating.copy(status = "OK", lastSuccessAtMs = nowMs)
        assertEquals(null, worker.rollback(completed))
        assertFalse(manual.claim(original.id))
    }

    @Test fun concurrentClaimsCannotDisplaceTheNewestAttempt() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val barrier = CyclicBarrier(4)
            val attempts = List(4) { PlaylistAttempt() }
            val claims = attempts.map { attempt ->
                pool.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    repeat(128) { attempt.claim("shared-$it") }
                }
            }
            claims.forEach { it.get(10, TimeUnit.SECONDS) }
            repeat(128) { index ->
                assertFalse(attempts.dropLast(1).any { it.claim("shared-$index") })
                assertTrue(attempts.last().claim("shared-$index"))
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun stoppedWorkerRestoresTheAttemptUnderANonCancelledContext() = runTest {
        val original = subscription(100, 50, "cancel")
        val manual = PlaylistAttempt()
        var row = original
        val loading = CompletableDeferred<Unit>()
        val target = object : PlaylistRefreshTarget {
            override suspend fun subscriptions() = listOf(row)
            override suspend fun recordSubscriptionAttempt(subscriptionId: String, attempt: PlaylistAttempt) {
                row = requireNotNull(attempt.begin(row))
            }
            override suspend fun rollbackSubscriptionAttempt(subscriptionId: String, attempt: PlaylistAttempt) {
                currentCoroutineContext().ensureActive()
                row = requireNotNull(attempt.rollback(row))
            }
            override suspend fun refreshUrl(subscriptionId: String): String {
                loading.complete(Unit)
                awaitCancellation()
            }
            override suspend fun import(
                playlist: String,
                origin: String,
                attempt: PlaylistAttempt,
                userInitiated: Boolean,
            ): CatalogImportResult = error("stopped")
            override suspend fun recordSubscriptionFailure(subscriptionId: String, status: String, attempt: PlaylistAttempt) =
                error("cancellation is not a failure")
        }
        val job = launch { PlaylistRefreshRunner.refresh(target, force = false, nowMs = { nowMs }) }
        loading.await()
        assertEquals("UPDATING", row.status)
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(original, row)
        assertTrue(manual.claim(row.id))
        assertTrue(PlaylistRefreshPolicy.shouldRefresh(row, nowMs))
    }

    @Test fun `manual force refresh uses REPLACE policy while non-force uses KEEP`() {
        assertEquals(ExistingWorkPolicy.REPLACE, PlaylistRefreshScheduler.manualWorkPolicy(force = true))
        assertEquals(ExistingWorkPolicy.KEEP, PlaylistRefreshScheduler.manualWorkPolicy(force = false))
    }

    @Test fun `refresh is due only when both attempt and success are stale`() {
        assertTrue(PlaylistRefreshPolicy.shouldRefresh(subscription(attempt = 0, success = 0), nowMs))
        assertFalse(PlaylistRefreshPolicy.shouldRefresh(subscription(attempt = nowMs - 1, success = 0), nowMs))
        assertFalse(PlaylistRefreshPolicy.shouldRefresh(subscription(attempt = 0, success = nowMs - 1), nowMs))
        assertFalse(PlaylistRefreshPolicy.shouldRefresh(subscription(attempt = nowMs - 1, success = null), nowMs))
        assertTrue(PlaylistRefreshPolicy.shouldRefresh(subscription(attempt = nowMs - PlaylistRefreshPolicy.REFRESH_INTERVAL_MS, success = 0), nowMs))
    }

    @Test fun `catchup runs when any subscription is due`() {
        assertTrue(PlaylistRefreshPolicy.shouldCatchUp(listOf(subscription(0, 0), subscription(nowMs, nowMs)), nowMs))
        assertFalse(PlaylistRefreshPolicy.shouldCatchUp(listOf(subscription(nowMs, nowMs)), nowMs))
    }

    @Test fun `status mapping is fixed and never includes exception text`() {
        assertEquals(PlaylistRefreshStatus.NETWORK_TIMEOUT, PlaylistRefreshStatus.from(SocketTimeoutException("secret")))
        assertEquals("HTTP_503", PlaylistRefreshStatus.from(PlaylistLoadException.HttpStatus(503)))
        assertEquals(PlaylistRefreshStatus.PLAYLIST_TOO_LARGE, PlaylistRefreshStatus.from(PlaylistLoadException.TooLarge))
    }

    @Test fun `runner aggregates succeeded failed and skipped counts across custom subscriptions`() = runTest {
        val subs = listOf(
            subscription(0, 0, id = "ok"),
            subscription(0, 0, id = "offline"),
            subscription(0, 0, id = "rejected"),
        )
        val recordedFailures = mutableMapOf<String, String>()
        val target = object : PlaylistRefreshTarget {
            override suspend fun subscriptions() = subs
            override suspend fun recordSubscriptionAttempt(subscriptionId: String, attempt: PlaylistAttempt) = Unit
            override suspend fun rollbackSubscriptionAttempt(subscriptionId: String, attempt: PlaylistAttempt) = Unit
            override suspend fun refreshUrl(subscriptionId: String) = "https://example.invalid/$subscriptionId.m3u"
            override suspend fun import(
                playlist: String,
                origin: String,
                attempt: PlaylistAttempt,
                userInitiated: Boolean,
            ): CatalogImportResult = when {
                origin.endsWith("ok.m3u") -> CatalogImportResult.Imported(
                    summary = ImportSummary(acceptedChannels = 10, rejectedLines = 0, issueCodes = emptySet()),
                    channelCount = 10,
                    sourceCount = 12,
                )
                else -> CatalogImportResult.Rejected(
                    summary = ImportSummary(acceptedChannels = 0, rejectedLines = 0, issueCodes = setOf(ImportIssue.EMPTY_PLAYLIST)),
                )
            }
            override suspend fun recordSubscriptionFailure(subscriptionId: String, status: String, attempt: PlaylistAttempt) {
                recordedFailures[subscriptionId] = status
            }
        }

        val partial = PlaylistRefreshRunner.refresh(
            target = target,
            force = true,
            playbackActive = false,
            loader = { url ->
                if (url.endsWith("offline.m3u")) throw IOException("offline")
                "#EXTM3U"
            },
            nowMs = { nowMs },
        )
        assertEquals(PlaylistRefreshSummary(total = 3, succeeded = 1, failed = 2, skipped = 0), partial)
        assertEquals(PlaylistRefreshStatus.NETWORK_IO, recordedFailures["offline"])
        assertEquals(PlaylistRefreshStatus.IMPORT_REJECTED, recordedFailures["rejected"])

        // All offline -> total failure
        val allOffline = PlaylistRefreshRunner.refresh(
            target = target,
            force = true,
            playbackActive = false,
            loader = { throw IOException("offline") },
            nowMs = { nowMs },
        )
        assertEquals(PlaylistRefreshSummary(total = 3, succeeded = 0, failed = 3, skipped = 0), allOffline)

        // Non-force during playbackActive returns empty summary without touching subscriptions
        val deferred = PlaylistRefreshRunner.refresh(
            target = target,
            force = false,
            playbackActive = true,
            loader = { error("must not run while playing") },
            nowMs = { nowMs },
        )
        assertEquals(PlaylistRefreshSummary(), deferred)
    }

    private fun subscription(attempt: Long, success: Long?, id: String = "test") = PlaylistSubscriptionEntity(
        id = id,
        encryptedUrl = "encrypted",
        lastAttemptAtMs = attempt,
        lastSuccessAtMs = success,
        status = "OK",
        channelCount = 1,
    )
}
