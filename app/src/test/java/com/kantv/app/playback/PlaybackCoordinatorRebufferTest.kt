package com.kantv.app.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Integration tests for the candidate-health path: the coordinator must leave an unstable candidate
 * on its own evidence instead of waiting for Media3 to raise BEHIND_LIVE_WINDOW (1002).
 */
class PlaybackCoordinatorRebufferTest {
    private val observedStates = mutableListOf<PlaybackUiState>()
    private val counted = mutableListOf<Long>()
    private val timeline = mutableListOf<Long>()

    private fun coordinator(
        engine: FakeEngine,
        scheduler: FakeScheduler,
        states: MutableList<PlaybackUiState> = observedStates,
        countedRebuffers: MutableList<Long> = counted,
    ) = PlaybackCoordinator(
        engineFactory = PlaybackEngineFactory { engine },
        scheduler = scheduler,
        elapsedRealtimeMs = { now() },
        onStateChanged = states::add,
        onFirstFrame = {},
        onRebufferCounted = countedRebuffers::add,
    )

    private fun now(): Long = timeline.sum()

    private fun advance(ms: Long) {
        timeline += ms
    }

    private fun request(id: String, source: String) = PlaybackRequest(id, "https://example.invalid/$source")

    @Test
    fun candidatesPlayInTheOrderTheCatalogueGaveThem() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler)

        coordinator.select(
            listOf(request("one", "first"), request("one", "second"), request("one", "third")),
        )

        // No candidate is reordered from this device's own playback history any more. History used to
        // reorder this list and it put a source that only showed a frozen test card first, which is why
        // the viewer met a dead source on every open. The first candidate played is the first one given.
        assertEquals("https://example.invalid/first", engine.playedRequests.single().uri)
    }

    @Test
    fun repeatedShortHiccupsNoLongerSwitchCandidate() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val stateAtSwitch = mutableListOf<PlaybackUiState>()
        val coordinator = coordinator(engine, scheduler, stateAtSwitch)
        coordinator.select(listOf(request("one", "primary"), request("one", "backup")))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        // Past the grace window, each interruption counts towards candidate health.
        advance(20_000)

        engine.emit(PlaybackEvent.Loading(session))
        advance(2_500)
        engine.emit(PlaybackEvent.Ready(session))

        engine.emit(PlaybackEvent.Loading(session))
        advance(2_000)
        engine.emit(PlaybackEvent.Ready(session))

        // 4.5 s of hiccups inside the window is tolerated: the viewer keeps watching the candidate
        // they were on instead of being moved to a different live edge. No Error(1002) was emitted.
        assertEquals(1, engine.playedRequests.size)
        assertEquals(session, engine.lastSession)
        assertEquals(listOf(2_500L, 2_000L), counted)
        assertFalse(stateAtSwitch.any { it is PlaybackUiState.Recovering })
        assertEquals(PlaybackUiState.Ready("one"), stateAtSwitch.last())
        val hash = LocalRouteHealthPolicy.sourceFingerprint(requireNotNull(coordinator.activeRequest()))
        assertEquals(64, hash.length)
        assertFalse(hash.contains("example.invalid"))
    }

    @Test
    fun aLongRebufferSwitchesImmediatelyEvenWhenReadyArrivesBeforeTheTimer() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val stateAtSwitch = mutableListOf<PlaybackUiState>()
        val coordinator = coordinator(engine, scheduler, stateAtSwitch)
        coordinator.select(listOf(request("one", "primary"), request("one", "backup")))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        advance(20_000)

        engine.emit(PlaybackEvent.Loading(session))
        advance(26_000)
        engine.emit(PlaybackEvent.Ready(session))

        assertEquals(2, engine.playedRequests.size)
        assertEquals(session, engine.lastSession)
        assertEquals(listOf(26_000L), counted)
        assertEquals(PlaybackUiState.Loading("one", OpeningStage.TRYING_ALTERNATIVE), stateAtSwitch.last())
        assertEquals(2, coordinator.sourceIndex)
        assertEquals(2, coordinator.sourceCount)
        assertEquals(15_000L, scheduler.tasks.single().delayMs)
        assertFalse(stateAtSwitch.any { it is PlaybackUiState.Recovering })
        assertEquals(0, engine.reopenCount)
        assertEquals(request("one", "backup"), coordinator.activeRequest())
    }

    @Test
    fun oneShortJitterAfterTheGraceWindowDoesNotSwitchCandidate() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler)
        coordinator.select(listOf(request("one", "primary"), request("one", "backup")))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        advance(20_000)

        engine.emit(PlaybackEvent.Loading(session))
        advance(1_100)
        engine.emit(PlaybackEvent.Ready(session))

        assertEquals(1, engine.playedRequests.size)
        assertFalse(observedStates.any { it is PlaybackUiState.Recovering })
        assertEquals(PlaybackUiState.Ready("one"), observedStates.last())
    }

    @Test
    fun rebufferingInsideTheFirstFrameGraceWindowDoesNotTriggerRecovery() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler)
        coordinator.select(listOf(request("one", "primary"), request("one", "backup")))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        advance(200)

        engine.emit(PlaybackEvent.Loading(session))
        advance(7_000)
        engine.emit(PlaybackEvent.Ready(session))

        assertEquals(1, engine.playedRequests.size)
        assertFalse(observedStates.any { it is PlaybackUiState.Recovering })
        assertEquals(PlaybackUiState.Ready("one"), observedStates.last())
    }

    @Test
    fun theLastCandidateFallsBackToTheRecoveryLadderInsteadOfSwitching() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler)
        coordinator.select(request("one", "only"))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        advance(20_000)

        engine.emit(PlaybackEvent.Loading(session))
        advance(26_000)
        engine.emit(PlaybackEvent.Ready(session))

        assertEquals(1, engine.playedRequests.size)
        // Nothing left to switch to, so the candidate is recorded as unhealthy and the existing
        // recovery ladder takes over (a reopen is scheduled asynchronously).
        assertEquals(PlaybackUiState.Recovering("one", 1), observedStates.last())
        assertTrue(engine.reopenCount + scheduler.tasks.size > 0)
    }

    @Test
    fun everyCountedRebufferReachesTheFeedbackPathWithItsOwnDuration() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val counted = mutableListOf<Long>()
        val coordinator = coordinator(engine, scheduler, countedRebuffers = counted)
        coordinator.select(listOf(request("one", "primary"), request("one", "backup")))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        // Past the first-frame grace window, so these are the very episodes the health policy
        // counts. Self-recovering ones are the point: they raise no recovery action and no stall.
        advance(20_000)

        engine.emit(PlaybackEvent.Loading(session))
        advance(2_000)
        engine.emit(PlaybackEvent.VideoProgress(session, 1_000_000))
        engine.emit(PlaybackEvent.Loading(session))
        advance(1_500)
        engine.emit(PlaybackEvent.VideoProgress(session, 3_000_000))
        engine.emit(PlaybackEvent.Loading(session))
        advance(300)
        engine.emit(PlaybackEvent.VideoProgress(session, 5_000_000))

        // Only the episodes the policy counted (>= its 600 ms floor) are handed over, with the
        // interval duration, so the feedback path can judge repetition without a second definition.
        assertEquals(listOf(2_000L, 1_500L), counted)
    }

    @Test
    fun aLateErrorFromAnotherSessionCannotPolluteTheCurrentCandidate() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler)
        coordinator.select(listOf(request("one", "primary"), request("one", "backup")))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        advance(20_000)

        engine.emit(PlaybackEvent.Error(session + 999L, PlaybackErrorKind.BEHIND_LIVE_WINDOW, 1002))

        assertEquals(1, engine.playedRequests.size)
        assertEquals(0, engine.recoverToLiveCount)
        assertEquals(PlaybackUiState.Ready("one"), observedStates.last())
    }

    @Test
    fun rapidChannelChangesCannotAccumulateRebufferingAcrossSessions() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler)

        // Six channel changes, each with a 2.5 s buffering episode. If the
        // policy leaked across sessions, the sliding window would declare instability and start
        // switching candidates by itself.
        val sessions = mutableSetOf<Long>()
        repeat(6) {
            coordinator.select(listOf(request("one", "primary"), request("one", "backup")))
            val session = engine.lastSession
            assertTrue(sessions.add(session))
            engine.emit(PlaybackEvent.FirstFrame(session))
            advance(6_000)
            engine.emit(PlaybackEvent.Loading(session))
            advance(2_500)
            engine.emit(PlaybackEvent.Ready(session))
        }

        assertEquals(List(6) { 2_500L }, counted)
        assertEquals(6, engine.playedRequests.size)
        assertTrue(engine.playedRequests.all { it.uri.endsWith("/primary") })
        assertFalse(observedStates.any { it is PlaybackUiState.Recovering })
        assertEquals(PlaybackUiState.Ready("one"), observedStates.last())
    }

    @Test
    fun aStoppedSessionIsClosedAndItsLateEventsAreIgnored() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler)
        coordinator.select(listOf(request("one", "primary"), request("one", "backup")))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        advance(20_000)
        val statesBeforeStop = observedStates.size

        coordinator.stop()
        assertEquals(PlaybackUiState.Idle, observedStates.last())
        assertEquals(null, coordinator.activeRequest())
        engine.emit(PlaybackEvent.FirstFrame(session))
        engine.emit(PlaybackEvent.Loading(session))
        advance(2_500)
        engine.emit(PlaybackEvent.Ready(session))
        engine.emit(PlaybackEvent.Error(session, PlaybackErrorKind.BEHIND_LIVE_WINDOW, 1002))

        assertEquals(statesBeforeStop + 1, observedStates.size)
        assertTrue(scheduler.tasks.isEmpty())
        assertEquals(0, engine.recoverToLiveCount)
        assertEquals(1, engine.playedRequests.size)
    }

    @Test
    fun aHundredAndTwoStillRecoversToLiveWhenTheCandidateWasOtherwiseStable() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler)
        coordinator.select(request("one", "only"))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        advance(30_000)

        engine.emit(PlaybackEvent.Error(session, PlaybackErrorKind.BEHIND_LIVE_WINDOW, 1002))

        // The final protection is untouched by the early-switch path: a stable candidate that goes
        // behind live is still recovered rather than abandoned.
        assertEquals(1, engine.recoverToLiveCount)
        assertEquals(0, engine.reopenCount)
        assertEquals(PlaybackUiState.Loading("one", OpeningStage.TRYING_ALTERNATIVE), observedStates.last())
        assertEquals(session, engine.lastSession)
    }

    @Test
    fun loadingInvalidatesAnAlreadyScheduledFreezeActionUntilNetworkStallDeadline() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler)
        val primary = request("one", "primary")
        val backup = request("one", "backup")
        coordinator.select(listOf(primary, backup))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        advance(6_000)
        scheduler.runNextWithDelay(6_000)
        engine.emit(PlaybackEvent.Loading(session))
        advance(9_000)
        scheduler.runNextWithDelay(9_000)
        advance(2_999)
        assertEquals(0, engine.alternativeAttempts)
        assertEquals(primary, coordinator.activeRequest())
        assertEquals(PlaybackUiState.Buffering("one"), observedStates.last())

        advance(1)
        scheduler.runNextWithDelay(12_000)
        assertEquals(0, engine.alternativeAttempts)
        assertEquals(0, engine.reopenCount)
        assertEquals(backup, coordinator.activeRequest())
    }

    @Test
    fun readyAfterLongRebufferStartsAFreshFifteenSecondFreezeWindow() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler)
        coordinator.select(request("one", "only"))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        engine.emit(PlaybackEvent.Loading(session))
        advance(16_000)
        scheduler.runNextWithDelay(6_000)
        assertEquals(0, engine.alternativeAttempts)
        engine.emit(PlaybackEvent.Ready(session))
        assertTrue(scheduler.tasks.none { it.delayMs == 25_000L })

        advance(6_000)
        scheduler.runNextWithDelay(6_000)
        assertEquals(0, engine.alternativeAttempts)
        advance(9_000)
        scheduler.runNextWithDelay(9_000)
        assertEquals(1, engine.alternativeAttempts)
        assertEquals(PlaybackErrorKind.DECODER, engine.lastAlternativeKind)
    }

    @Test
    fun repeatedLongRebuffersSettleFeedbackAndCooldownOnceBeforeStartingTheBackup() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val primary = request("one", "primary")
        val backup = request("one", "backup")
        val events = mutableListOf<String>()
        val coordinator = PlaybackCoordinator(
            engineFactory = { engine }, scheduler = scheduler, elapsedRealtimeMs = ::now,
            onStateChanged = observedStates::add, onFirstFrame = {},
            onRebufferCounted = { events += "buffer $it" },
            onNativeSourceFailed = { request, kind ->
                assertEquals(primary, request)
                assertEquals(PlaybackErrorKind.TEMPORARY_NETWORK, kind)
                events += "failure"
            },
            onSourceAttemptFailed = { request, _ ->
                assertEquals(primary, request)
                events += "cooldown"
            },
            onActiveSourceChanged = {
                assertEquals(backup, it)
                events += "switch"
            },
        )
        coordinator.select(listOf(primary, backup))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        repeat(3) {
            advance(7_000)
            assertEquals(primary, coordinator.activeRequest())
            engine.emit(PlaybackEvent.Loading(session))
            advance(4_000)
            engine.emit(PlaybackEvent.Ready(session))
        }
        assertEquals(listOf("buffer 4000", "buffer 4000", "buffer 4000", "failure", "cooldown", "switch"), events)
        assertEquals(backup, coordinator.activeRequest())
        assertEquals(0, engine.reopenCount)
        assertEquals(PlaybackUiState.Loading("one", OpeningStage.TRYING_ALTERNATIVE), observedStates.last())
    }

    @Test
    fun repeatedLoadingAndLineupChangesCannotRestartTheStallClock() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler)
        val primary = request("one", "primary")
        val backup = request("one", "backup")
        coordinator.select(primary)
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        engine.emit(PlaybackEvent.Loading(session))
        val original = scheduler.tasks.last()
        assertEquals(25_000L, original.delayMs)
        advance(5_000)
        engine.emit(PlaybackEvent.Loading(session))
        assertEquals(original, scheduler.tasks.last())
        coordinator.updateCandidates(listOf(primary, backup))
        val fast = scheduler.tasks.last()
        assertEquals(7_000L, fast.delayMs)
        advance(3_000)
        coordinator.updateCandidates(listOf(primary))
        assertEquals(17_000L, scheduler.tasks.last().delayMs)
        advance(4_000)
        fast.action()
        original.action()
        assertEquals(primary, coordinator.activeRequest())
        assertEquals(PlaybackUiState.Buffering("one"), observedStates.last())
        coordinator.updateCandidates(listOf(primary, backup))
        scheduler.runNextWithDelay(0)
        assertEquals(backup, coordinator.activeRequest())
        assertEquals(0, engine.reopenCount)
    }

    @Test
    fun pictureProgressWithoutReadyInvalidatesThePendingStallDeadline() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler)
        val primary = request("one", "primary")
        coordinator.select(listOf(primary, request("one", "backup")))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        engine.emit(PlaybackEvent.Loading(session))
        advance(2_000)
        engine.emit(PlaybackEvent.VideoProgress(session, 123))
        scheduler.runNextWithDelay(12_000)
        assertEquals(primary, coordinator.activeRequest())
        assertEquals(listOf(2_000L), counted)
        assertEquals(0, engine.alternativeAttempts)
    }

    @Test
    fun lastSourceStillWaitsTwentyFiveSecondsThenReopensInPlace() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler)
        val only = request("one", "only")
        coordinator.select(only)
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        engine.emit(PlaybackEvent.Loading(session))
        assertTrue(scheduler.tasks.none { it.delayMs == 12_000L })
        advance(25_000)
        scheduler.runNextWithDelay(25_000)
        assertEquals(1, engine.alternativeAttempts)
        assertEquals(PlaybackErrorKind.TEMPORARY_NETWORK, engine.lastAlternativeKind)
        assertEquals(PlaybackUiState.Recovering("one", 1), observedStates.last())
        scheduler.runNextWithDelay(1_000)
        assertEquals(1, engine.reopenCount)
        assertEquals(listOf(only), engine.playedRequests)
    }

    @Test
    fun bufferingWatchdogSwitchesToTheNextCandidate() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler)
        coordinator.select(listOf(request("one", "primary"), request("one", "backup")))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        advance(1_000)
        engine.emit(PlaybackEvent.Loading(session))

        assertEquals(PlaybackUiState.Buffering("one"), observedStates.last())
        engine.alternativeAvailable = true
        scheduler.runNextWithDelay(12_000L)
        assertEquals(0, engine.alternativeAttempts)
        assertEquals(request("one", "backup"), coordinator.activeRequest())
        assertEquals(PlaybackUiState.Loading("one", OpeningStage.TRYING_ALTERNATIVE), observedStates.last())

        assertEquals(2, engine.playedRequests.size)
    }
}
