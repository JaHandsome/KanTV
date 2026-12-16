package com.kantv.app.catalog

import androidx.work.ExistingWorkPolicy
import com.kantv.app.data.ImportIssue
import com.kantv.app.data.ImportSummary
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class PlaylistRefreshPolicyTest {
    private val nowMs = 2 * PlaylistRefreshPolicy.REFRESH_INTERVAL_MS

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
            override suspend fun recordSubscriptionAttempt(subscriptionId: String, attemptedAtMs: Long) = Unit
            override suspend fun refreshUrl(subscriptionId: String) = "https://example.invalid/$subscriptionId.m3u"
            override suspend fun import(
                playlist: String,
                origin: String,
                refreshedAtMs: Long,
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
            override suspend fun recordSubscriptionFailure(subscriptionId: String, status: String, attemptedAtMs: Long) {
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
