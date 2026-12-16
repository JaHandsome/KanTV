package com.kantv.app.update

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

    @get:Rule val temporary = TemporaryFolder()

    @Test fun failedPermissionRequestAllowsNextForegroundBeforeSixHours() {
        for (returning in listOf(true, false)) {
            val attempt = AutomaticUpdateAttempt()
            assertTrue(attempt.reserve(false))
            val pending = mutableListOf<Boolean>()
            val status = LanUpdateManager.automaticPermissionStatus(
                attempt,
                returning,
                setPending = { pending.add(it) },
                launch = { error("settings unavailable") },
            )
            assertTrue(status.contains("下次回到前台时自动重试"))
            assertEquals(if (returning) listOf(false) else listOf(true, false), pending)
            assertTrue(attempt.reserveIfDue(false, nowMs = 101, lastCheckAtMs = 100))
        }
    }

    @Test fun launchedPermissionRequestStaysReservedUntilReturn() {
        val attempt = AutomaticUpdateAttempt()
        assertTrue(attempt.reserve(false))
        var pending = false
        LanUpdateManager.automaticPermissionStatus(
            attempt,
            returningFromPermission = false,
            setPending = { pending = it },
            launch = { assertTrue(pending) },
        )
        assertTrue(pending)
        assertFalse(attempt.reserve(false))
        assertTrue(attempt.reserve(true))
    }

    @Test fun rejectedDownloadIsRemovedWithoutPruningOtherPackages() {
        val older = temporary.newFile("update-59-old.apk")
        val apk = temporary.newFile("update-60-bad.apk")
        val identity = ApkIdentity(manifest.applicationId, manifest.versionCode, setOf(manifest.signingCertSha256))
        val offer = manifest.copy(size = apk.length(), sha256 = LanUpdateArtifactPolicy.sha256(apk))
        for (archive in listOf(null, identity.copy(versionCode = 59), identity)) {
            apk.writeBytes(byteArrayOf())
            val target = if (archive == identity) "arm64-v8a" else null
            val result = LanUpdateManager.verifyCachedArtifact(offer, apk, target) { archive }
            assertTrue(result is LanUpdateManager.PreparedArtifact.Failure)
            assertFalse(apk.exists())
            assertTrue(older.isFile)
        }
    }

    @Test fun archiveInspectionFailureRemovesTheUnverifiedApk() {
        val apk = temporary.newFile("update-60-failed.apk")
        val failure = IllegalStateException("inspection failed")
        val thrown = runCatching {
            LanUpdateManager.verifyCachedArtifact(manifest, apk, null) { throw failure }
        }.exceptionOrNull()
        assertSame(failure, thrown)
        assertFalse(apk.exists())
    }

    @Test fun verifiedDownloadPrunesOnlyOlderCachedUpdates() {
        val apk = temporary.newFile("update-60-current.apk")
        apk.writeText("fixture")
        val offer = manifest.copy(size = apk.length(), sha256 = LanUpdateArtifactPolicy.sha256(apk))
        val older = temporary.newFile("update-59-old.apk")
        val keep = listOf(
            apk,
            temporary.newFile("update-61-new.apk"),
            temporary.newFile("update-59-old.apk.part"),
            temporary.newFile("other.apk"),
            temporary.newFolder("update-58-dir.apk"),
        )
        val result = LanUpdateManager.verifyCachedArtifact(offer, apk, null) {
            ApkIdentity(offer.applicationId, offer.versionCode, setOf(offer.signingCertSha256))
        }
        assertEquals(LanUpdateManager.PreparedArtifact.Ready(offer, apk), result)
        assertFalse(older.exists())
        assertTrue(keep.all { it.exists() })
    }

    @Test fun receiverCanFinishOrRequestConfirmationBeforeCommitReturns() = runBlocking {
        for (receiver in listOf("等待系统安装确认", "更新安装成功", "系统未完成安装，当前版本保持不变")) {
            val writes = mutableListOf<String>()
            val result = LanUpdateManager.submitInstall({ true }) {
                LanPackageInstaller.commitInstall(
                    recordReady = { writes.add("已就绪") },
                    commit = { writes.add(receiver) },
                )
            }
            assertSame(InstallSubmission.Submitted, result)
            assertEquals(listOf("已就绪", receiver), writes)
        }
    }

    @Test fun blockingInstallLeavesCallerFreeAndKeepsAutomaticAttemptBusyThroughResultDelivery() = runBlocking {
        val attempt = AutomaticUpdateAttempt()
        val caller = Thread.currentThread()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        var completed = false
        val job = launch {
            attempt.runIfIdle {
                val result = LanUpdateManager.submitInstall(
                    canSubmit = {
                        assertSame(caller, Thread.currentThread())
                        true
                    },
                    submit = {
                        assertEquals(
                            "kantv-lan-update",
                            Thread.currentThread().name.substringBefore(" @coroutine#"),
                        )
                        entered.complete(Unit)
                        assertTrue(release.await(5, TimeUnit.SECONDS))
                        InstallSubmission.Submitted
                    },
                )
                assertSame(caller, Thread.currentThread())
                assertEquals(InstallSubmission.Submitted, result)
                assertFalse(attempt.begin())
                completed = true
            }
        }
        try {
            withTimeout(5_000L) { entered.await() }
            assertFalse(completed)
            attempt.runIfIdle { error("overlapping automatic attempt") }
        } finally {
            release.countDown()
        }
        job.join()
        assertTrue(completed)
        assertTrue(attempt.begin())
    }

    @Test fun lostForegroundAndNewPlaybackBothBlockSubmissionOnReturnFromDownload() = runBlocking {
        val caller = Thread.currentThread()
        suspend fun trySubmit(foreground: Boolean, playing: Boolean): String? {
            var reason: String? = null
            val result = LanUpdateManager.submitInstall(
                canSubmit = {
                    assertSame(caller, Thread.currentThread())
                    reason = LanUpdateManager.automaticInstallDeferral(manifest, foreground, playing)
                    reason == null
                },
                submit = { error("deferred APK must not reach PackageInstaller") },
            )
            assertNull(result)
            return reason
        }
        assertEquals("发现新版本 0.2.44；应用回到前台后自动安装", trySubmit(false, false))
        assertEquals("新版本 0.2.44 已下载；停止播放后自动安装", trySubmit(true, true))
        assertNull(LanUpdateManager.automaticInstallDeferral(manifest, foreground = true, playbackActive = false))
    }

    @Test fun manualInstallSkipsClosedActivityAndReturnsFailuresToTheCaller() = runBlocking {
        val caller = Thread.currentThread()
        assertNull(LanUpdateManager.submitInstall({ false }) { error("activity closed") })
        val result = LanUpdateManager.submitInstall({ true }) {
            assertTrue(Thread.currentThread() !== caller)
            InstallSubmission.Failed
        }
        assertSame(caller, Thread.currentThread())
        assertEquals(InstallSubmission.Failed, result)
    }

    @Test fun exceptionalCompletionReleasesTheAutomaticAttempt() = runBlocking {
        val attempt = AutomaticUpdateAttempt()
        val failure = IllegalStateException("failure")
        val thrown = runCatching {
            attempt.runIfIdle { throw failure }
        }.exceptionOrNull()
        assertSame(failure, thrown)
        assertTrue(attempt.begin())
    }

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
