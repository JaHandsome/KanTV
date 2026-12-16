package com.kantv.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AutomaticUpdateAttemptTest {
    private val manifest = LanReleaseManifest(
        applicationId = "com.kantv.app",
        versionCode = 60L,
        versionName = "0.2.44",
        apkPath = "kantv-0.2.44.apk",
        size = 1024L,
        sha256 = "a".repeat(64),
        signingCertSha256 = "b".repeat(64),
        publishedAt = "2026-12-16T10:00:00Z",
    )

    @Test fun playbackDeferralAfterDownloadAllowsNextForegroundAttempt() {
        val attempt = AutomaticUpdateAttempt()
        assertTrue(attempt.reserve(returningFromPermission = false))
        assertTrue(attempt.begin())
        assertFalse(attempt.reserve(returningFromPermission = false))
        // The download has completed, but playback defers submitting the verified package.
        attempt.finish()
        attempt.retryWhenForeground()

        assertTrue(attempt.reserve(returningFromPermission = false))
        assertTrue(attempt.begin())
        assertFalse(attempt.begin())
    }

    @Test fun completedAttemptStaysReservedUnlessItWasDeferred() {
        val attempt = AutomaticUpdateAttempt()
        assertTrue(attempt.reserve(returningFromPermission = false))
        assertTrue(attempt.begin())
        attempt.finish()
        assertFalse(attempt.reserve(returningFromPermission = false))
        assertTrue(attempt.reserve(returningFromPermission = true))
        assertTrue(attempt.begin())
    }

    @Test fun reserveIfDueAllowsPeriodicManifestCheckAfterSixHours() {
        val attempt = AutomaticUpdateAttempt()
        assertTrue(attempt.reserveIfDue(false, nowMs = 1_000L, lastCheckAtMs = 0L))
        assertTrue(attempt.begin())
        attempt.finish()
        assertFalse(
            attempt.reserveIfDue(
                false,
                nowMs = 1_000L + AutomaticUpdateAttempt.MANIFEST_CHECK_INTERVAL_MS - 1L,
                lastCheckAtMs = 1_000L,
            ),
        )
        assertTrue(
            attempt.reserveIfDue(
                false,
                nowMs = 1_000L + AutomaticUpdateAttempt.MANIFEST_CHECK_INTERVAL_MS,
                lastCheckAtMs = 1_000L,
            ),
        )
    }

    @Test fun playbackActiveAllowsLightweightManifestCheckWhileDeferringDownloadAndInstall() {
        var manifestChecks = 0
        var downloads = 0
        val outcome = LanUpdateManager.executeAutomaticFlow(
            checkManifest = {
                manifestChecks++
                LanUpdateCheckResult.Available(manifest, "发现新版本 0.2.44，按确认安装")
            },
            isPlaybackActive = { true },
            downloadAndVerify = {
                downloads++
                LanUpdateManager.PreparedArtifact.Ready(it, File("unused.apk"))
            },
        )
        assertEquals(1, manifestChecks)
        assertEquals(0, downloads)
        assertTrue(outcome is LanUpdateManager.AutomaticFlowOutcome.DeferredForPlayback)
        assertEquals(manifest, (outcome as LanUpdateManager.AutomaticFlowOutcome.DeferredForPlayback).manifest)
    }

    @Test fun playbackInactiveDownloadsAndPreparesInstall() {
        var downloads = 0
        val apk = File("ready.apk")
        val outcome = LanUpdateManager.executeAutomaticFlow(
            checkManifest = { LanUpdateCheckResult.Available(manifest, "发现新版本 0.2.44，按确认安装") },
            isPlaybackActive = { false },
            downloadAndVerify = {
                downloads++
                LanUpdateManager.PreparedArtifact.Ready(it, apk)
            },
        )
        assertEquals(1, downloads)
        assertEquals(LanUpdateManager.AutomaticFlowOutcome.ReadyToInstall(manifest, apk), outcome)
    }

    @Test fun playbackStartingDuringDownloadDefersInstallWithoutError() {
        var playing = false
        val outcome = LanUpdateManager.executeAutomaticFlow(
            checkManifest = { LanUpdateCheckResult.Available(manifest, "发现新版本 0.2.44，按确认安装") },
            isPlaybackActive = { playing },
            downloadAndVerify = {
                playing = true
                LanUpdateManager.PreparedArtifact.Ready(it, File("ready.apk"))
            },
        )
        assertTrue(outcome is LanUpdateManager.AutomaticFlowOutcome.DeferredForPlayback)
    }
}
