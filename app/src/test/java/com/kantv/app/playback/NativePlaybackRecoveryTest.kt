package com.kantv.app.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePlaybackRecoveryTest {
    private val engine = FakeEngine()
    private val scheduler = FakeScheduler()
    private val states = mutableListOf<PlaybackUiState>()
    private val facts = mutableListOf<PlaybackDiagnosticFact>()
    private var now = 100_000L
    private val diagnostics = PlaybackDiagnostics { now }
    private val coordinator = PlaybackCoordinator(
        engineFactory = PlaybackEngineFactory { engine },
        scheduler = scheduler,
        diagnostics = diagnostics,
        elapsedRealtimeMs = { now },
        onStateChanged = states::add,
        onFirstFrame = {},
        onDiagnostic = facts::add,
    )
    private val primary = PlaybackRequest("one", "https://example.invalid/first")
    private val backup = primary.copy(uri = "https://example.invalid/second")

    private fun longRebuffer() {
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        now += 20_000
        engine.emit(PlaybackEvent.Loading(session))
        now += 26_000
        engine.emit(PlaybackEvent.Ready(session))
    }

    @Test
    fun unstableReadyCannotOverwriteRecovery() {
        coordinator.select(listOf(primary, backup))
        longRebuffer()
        assertEquals(PlaybackUiState.Recovering("one", 1), states.last())
        engine.emit(PlaybackEvent.Ready(engine.lastSession))
        assertEquals(PlaybackUiState.Recovering("one", 1), states.last())
    }

    @Test
    fun eachUnstableReopenIsReportedOnceInANewGeneration() {
        coordinator.select(listOf(primary, backup))
        longRebuffer()
        val reopens = facts.filter { it.reason == PlaybackDiagnosticReason.AUTO_REOPEN }
        assertEquals(1, reopens.size)
        assertTrue(reopens.single().sourceGeneration > facts.first().sourceGeneration)
        coordinator.pause()
        coordinator.resume()
        assertEquals(1, engine.reopenCount)
        assertEquals(1, facts.count { it.reason == PlaybackDiagnosticReason.AUTO_REOPEN })
    }

    @Test
    fun instabilityAfterReopenCanReachTheBackup() {
        coordinator.select(listOf(primary, backup))
        longRebuffer()
        scheduler.runNext()
        assertEquals(1, engine.reopenCount)
        longRebuffer() // The second stall crosses the 30 s active recovery budget.
        assertEquals(listOf(primary, backup), engine.playedRequests)
        assertEquals(2, facts.count { it.reason == PlaybackDiagnosticReason.REBUFFER_UNSTABLE })
    }

    @Test
    fun firstFrameStartsAFullFreezeWindowEvenWithLongDeviceUptime() {
        coordinator.select(primary)
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        verifyFreezeWindow()
    }

    @Test
    fun resumeExcludesThePauseFromTheFreezeWindow() {
        coordinator.select(primary)
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        engine.emit(PlaybackEvent.VideoProgress(engine.lastSession, 1))
        coordinator.pause()
        now += 90_000
        coordinator.resume()
        verifyFreezeWindow()
    }

    private fun verifyFreezeWindow() {
        now += 6_000
        scheduler.runNextWithDelay(6_000)
        assertEquals(0, engine.alternativeAttempts)
        now += 9_000
        scheduler.runNextWithDelay(9_000)
        assertEquals(1, engine.alternativeAttempts)
        assertTrue(facts.any { it.errorKind == PlaybackErrorKind.DECODER })
    }

    @Test
    fun refreshingSameUriReplacesAllBackupParametersWithoutInterruptingPlayback() {
        coordinator.select(listOf(primary, backup))
        val changes = listOf(
            backup.copy(requestHeaders = mapOf("X-Test" to "one")),
            backup.copy(drm = DrmRequest(ClearKeyPlaybackSupport.FALLBACK_UUID, "{}")),
            backup.copy(mimeType = "application/x-mpegURL"),
            backup.copy(hubRoute = "hls-ts"),
            backup.copy(hubUrlKey = "one"),
        )
        for (fresh in changes) {
            assertTrue(coordinator.updateCandidates(listOf(primary, fresh)))
            assertFalse(coordinator.updateCandidates(listOf(primary, fresh)))
            assertEquals(primary, coordinator.activeRequest())
            assertEquals(listOf(primary), engine.playedRequests)
        }
        assertTrue(coordinator.switchToNextSource())
        assertEquals(changes.last(), engine.playedRequests.last())
    }

    @Test
    fun rotatedHeadersOnPlayingUriAreAvailableForTheNextAttempt() {
        coordinator.select(primary)
        val rotated = primary.copy(requestHeaders = mapOf("X-Test" to "new"))
        assertTrue(coordinator.updateCandidates(listOf(rotated)))
        assertEquals(primary, coordinator.activeRequest())
        engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.AUTHORIZATION, 403))
        assertEquals(rotated, engine.playedRequests.last())
    }

    @Test
    fun manualSwitchClearsTerminalFailure() {
        coordinator.select(primary)
        engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.AUTHORIZATION, 403))
        assertTrue(states.last() is PlaybackUiState.Failed)
        assertTrue(coordinator.updateCandidates(listOf(primary, backup)))
        assertTrue(coordinator.switchToNextSource())
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        assertEquals(PlaybackUiState.Ready("one"), states.last())
    }

    @Test
    fun manualSwitchCancelsCooldownEvenAcrossPauseAndResume() {
        coordinator.select(primary)
        repeat(3) { attempt ->
            engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.TEMPORARY_NETWORK, 503))
            if (attempt < 2) scheduler.runNext()
        }
        val oldCooldown = scheduler.tasks.single().action
        assertTrue(coordinator.updateCandidates(listOf(primary, backup)))
        assertTrue(coordinator.switchToNextSource())
        coordinator.pause()
        coordinator.resume()
        oldCooldown()
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        assertEquals(PlaybackUiState.Ready("one"), states.last())
        assertEquals(backup, engine.playedRequests.last())
        assertEquals(1, engine.resumeCount)
    }

    @Test
    fun soundOnlyRequiresAnActualSinkAdvanceAfterTheFirstSample() {
        coordinator.select(primary)
        val session = engine.lastSession
        fun sample(position: Long) {
            engine.emit(PlaybackEvent.Technical(session,
                PlaybackTechnicalUpdate.AudioSinkPosition(position, ObservationAvailability.AVAILABLE)))
            coordinator.sampleGreyScreenEvidence()
        }
        engine.emit(PlaybackEvent.Ready(session))
        now += GreyScreenEvidenceTracker.SOUND_ONLY_AFTER_MS
        sample(0)
        sample(0)
        assertFalse(facts.any { it.greyScreenReason == GreyScreenEvidence.SOUND_ONLY })
        sample(50_000)
        assertEquals(GreyScreenEvidence.SOUND_ONLY, facts.last().greyScreenReason)
    }

}

internal fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }

internal fun <T> withoutAndroidConstructor(type: Class<T>): T {
    val allocator = Class.forName("sun.misc.Unsafe")
    val instance = allocator.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    return requireNotNull(type.cast(allocator.getMethod("allocateInstance", Class::class.java).invoke(instance, type)))
}
