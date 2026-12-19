package com.kantv.app.playback

import com.kantv.app.catalog.FakeSharedPreferences
import com.kantv.app.selectCatalogSource
import com.kantv.app.ui.ManualSourceSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackStartupTest {
    private var now = 100_000L
    private var online = true
    private val engine = FakeEngine()
    private val scheduler = FakeScheduler()
    private val states = mutableListOf<PlaybackUiState>()
    private val failed = mutableListOf<PlaybackRequest>()
    private val store = LocalRouteHealthStore(FakeSharedPreferences()) { now }
    private val primary = PlaybackRequest(
        "news", "https://media.invalid/one", hubRoute = "hls-ts", hubUrlKey = "1".repeat(40),
    )
    private val backup = primary.copy(uri = "https://media.invalid/two", hubUrlKey = "2".repeat(40))
    private val routes = listOf(primary, backup)
    private val coordinator = PlaybackCoordinator(
        engineFactory = { engine },
        scheduler = scheduler,
        elapsedRealtimeMs = { now },
        onStateChanged = states::add,
        onFirstFrame = {},
        isNetworkAvailable = { online },
        onSourceAttemptFailed = { request, _ ->
            failed += request
            store.recordFailure(request)
        },
        onPlaybackStable = store::recordStable,
        isSourceCoolingDown = store::isCoolingDown,
    )

    @Test fun mediaProgressExtendsOnlyOnceFromCandidateStartAndSwitchResetsIt() {
        coordinator.select(routes + backup.copy(uri = "https://media.invalid/three"))
        val session = engine.lastSession
        val progress = PlaybackEvent.Technical(session, PlaybackTechnicalUpdate.PreparingPlayback)
        val initial = scheduler.tasks.single()
        now += 4_000
        engine.emit(PlaybackEvent.Ready(session))
        engine.emit(PlaybackEvent.Technical(session, PlaybackTechnicalUpdate.TracksDetected(emptyList())))
        engine.emit(progress.copy(sessionId = session + 10))
        assertEquals(initial, scheduler.tasks.single())
        engine.emit(progress)
        val extended = scheduler.tasks.single()
        assertEquals(9_000L, extended.delayMs)
        now += 1_500
        initial.action()
        repeat(5) {
            engine.emit(progress)
            engine.emit(PlaybackEvent.Loading(session))
            now += 1_500
        }
        assertEquals(extended, scheduler.tasks.single())
        scheduler.runNext()
        assertEquals(backup, coordinator.activeRequest())
        assertEquals(5_500L, scheduler.tasks.single().delayMs)
        engine.emit(progress)
        assertEquals(13_000L, scheduler.tasks.single().delayMs)
        engine.emit(PlaybackEvent.FirstFrame(session))
        val tasks = scheduler.tasks.toList()
        engine.emit(progress)
        assertEquals(tasks, scheduler.tasks.toList())
    }

    @Test fun recoveryResetsProgressWhileLineupAndPausePreserveIt() {
        coordinator.select(primary)
        val session = engine.lastSession
        val progress = PlaybackEvent.Technical(session, PlaybackTechnicalUpdate.PreparingPlayback)
        engine.emit(progress)
        assertEquals(15_000L, scheduler.tasks.single().delayMs)
        now += 1_000
        coordinator.updateCandidates(routes)
        assertEquals(12_000L, scheduler.tasks.single().delayMs)
        coordinator.pause()
        now += 45_000
        coordinator.resume()
        assertEquals(12_000L, scheduler.tasks.single().delayMs)
        engine.emit(PlaybackEvent.Error(session, PlaybackErrorKind.BEHIND_LIVE_WINDOW, 1002))
        assertEquals(5_500L, scheduler.tasks.single().delayMs)
        engine.emit(progress)
        assertEquals(13_000L, scheduler.tasks.single().delayMs)
    }

    @Test fun instabilityStartsTheBackupWithANewFastDeadline() {
        coordinator.select(routes + backup.copy(uri = "https://media.invalid/three"))
        val session = engine.lastSession
        val progress = PlaybackEvent.Technical(session, PlaybackTechnicalUpdate.PreparingPlayback)
        engine.emit(progress)
        assertEquals(13_000L, scheduler.tasks.single().delayMs)
        engine.emit(PlaybackEvent.FirstFrame(session))
        now += 7_000
        engine.emit(PlaybackEvent.Loading(session))
        now += 25_000
        engine.emit(PlaybackEvent.Ready(session))
        assertEquals(0, engine.reopenCount)
        assertEquals(listOf(primary, backup), engine.playedRequests)
        assertEquals(listOf(primary), failed)
        assertEquals(5_500L, scheduler.tasks.single().delayMs)
        engine.emit(progress)
        assertEquals(13_000L, scheduler.tasks.single().delayMs)
    }

    @Test fun freshLineupCannotBounceFromBackupBackToACoolingPrimary() {
        coordinator.select(routes)
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        engine.emit(PlaybackEvent.Loading(session))
        now += 12_000
        scheduler.runNextWithDelay(12_000)
        assertEquals(listOf(primary), failed)
        assertEquals(backup, coordinator.activeRequest())
        val rotated = primary.copy(uri = "https://media.invalid/rotated")
        assertTrue(store.isCoolingDown(rotated))
        coordinator.updateCandidates(listOf(backup, rotated))
        assertFalse(engine.backupAvailable)
        assertEquals(15_000L, scheduler.tasks.single().delayMs)
        engine.emit(PlaybackEvent.FirstFrame(session))
        engine.emit(PlaybackEvent.Loading(session))
        assertEquals(25_000L, scheduler.tasks.last().delayMs)
        now += 25_000
        scheduler.runNextWithDelay(25_000)
        assertEquals(PlaybackUiState.Recovering("news", 1), states.last())
        scheduler.runNextWithDelay(1_000)
        assertEquals(1, engine.reopenCount)
        assertFalse(engine.backupAvailable)
        assertEquals(15_000L, scheduler.tasks.single().delayMs)
        engine.emit(PlaybackEvent.Technical(session, PlaybackTechnicalUpdate.PreparingPlayback))
        assertEquals(15_000L, scheduler.tasks.single().delayMs)
        now += 15_000
        scheduler.runNext()
        assertEquals(PlaybackUiState.Recovering("news", 2), states.last())
        assertEquals(backup, coordinator.activeRequest())
        assertEquals(routes, engine.playedRequests)
        assertEquals(listOf(primary), failed)
        now += LocalRouteHealthPolicy.HUB_COOLDOWN_MS
        assertFalse(store.isCoolingDown(rotated))
        scheduler.runNext()
        assertTrue(engine.backupAvailable)
        assertEquals(5_500L, scheduler.tasks.single().delayMs)
        now += 5_500
        scheduler.runNext()
        assertEquals(rotated, coordinator.activeRequest())
    }

    @Test fun automaticErrorsSkipCoolingCandidatesButManualSwitchStillPicksTheNextLine() {
        store.recordFailure(primary)
        val third = backup.copy(uri = "https://media.invalid/three", hubUrlKey = "3".repeat(40))
        coordinator.select(backup)
        coordinator.updateCandidates(listOf(backup, primary, third))
        assertTrue(engine.backupAvailable)
        assertEquals(5_500L, scheduler.tasks.single().delayMs)
        engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.TEMPORARY_NETWORK, 2001))
        assertEquals(third, coordinator.activeRequest())
        coordinator.updateCandidates(listOf(third, primary))
        assertFalse(engine.backupAvailable)
        engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.TEMPORARY_NETWORK, 2001))
        assertEquals(PlaybackUiState.Recovering("news", 1), states.last())
        assertEquals(third, coordinator.activeRequest())
        assertTrue(coordinator.switchToNextSource())
        assertEquals(primary, coordinator.activeRequest())
        assertEquals(listOf(backup), failed)
    }

    @Test fun formatRetryGetsOneNewProgressAllowance() {
        coordinator.select(routes)
        val session = engine.lastSession
        val progress = PlaybackEvent.Technical(session, PlaybackTechnicalUpdate.PreparingPlayback)
        engine.emit(progress)
        val old = scheduler.tasks.single()
        now += 2_000
        engine.emit(PlaybackEvent.Technical(session, PlaybackTechnicalUpdate.RuntimeGeneration(2, reopened = true)))
        assertEquals(5_500L, scheduler.tasks.single().delayMs)
        now += 3_000
        engine.emit(progress)
        old.action()
        assertEquals(10_000L, scheduler.tasks.single().delayMs)
    }

    @Test fun flvNeverSeeksIntoALiveWindowEvenWithAnHlsLookingUri() {
        val flv = primary.copy(uri = "https://media.invalid/tv.m3u8", hubRoute = "flv", mimeType = "video/x-flv")
        assertFalse(flv.isHls())
        coordinator.select(listOf(flv, backup))
        engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.BEHIND_LIVE_WINDOW, 1002))
        assertEquals(0, engine.recoverToLiveCount)
        assertEquals(backup, coordinator.activeRequest())
    }

    @Test fun deadlineStartsWithoutLoadingAndRepeatedLoadingOrReadyCannotRenewIt() {
        coordinator.select(routes)
        val session = engine.lastSession
        assertTrue(engine.backupAvailable)
        val deadline = scheduler.tasks.single()
        assertEquals(5_500L, deadline.delayMs)
        repeat(5) {
            now += 1_000
            engine.emit(PlaybackEvent.Loading(session))
            engine.emit(PlaybackEvent.Ready(session))
        }
        assertEquals(deadline, scheduler.tasks.single())
        now += 500
        scheduler.runNext()
        assertEquals(routes, engine.playedRequests)
        assertEquals(listOf(primary), failed)
        assertEquals(routes.reversed(), store.order(routes))
        assertEquals(backup, coordinator.activeRequest())
        assertEquals(0, engine.alternativeAttempts)
        assertEquals(PlaybackUiState.Loading("news", OpeningStage.TRYING_ALTERNATIVE), states.last())
        assertFalse(engine.backupAvailable)
        val lastDeadline = scheduler.tasks.single()
        assertEquals(15_000L, lastDeadline.delayMs)
        now += 14_999
        engine.emit(PlaybackEvent.Loading(session))
        deadline.action()
        assertEquals(lastDeadline, scheduler.tasks.single())
        now++
        scheduler.runNext()
        assertEquals(PlaybackUiState.Recovering("news", 1), states.last())
        assertEquals(listOf(primary), failed)
        now += 1_000
        scheduler.runNext()
        assertEquals(1, engine.reopenCount)
        assertEquals(15_000L, scheduler.tasks.single().delayMs)
    }

    @Test fun refreshChangesTheLimitFromTheOriginalStartAndInvalidatesPreviousDeadlines() {
        coordinator.select(primary)
        val original = scheduler.tasks.single()
        now += 4_500
        assertTrue(coordinator.updateCandidates(routes))
        assertTrue(engine.backupAvailable)
        val fast = scheduler.tasks.last()
        assertEquals(1_000L, fast.delayMs)
        now += 500
        assertTrue(coordinator.updateCandidates(listOf(primary)))
        assertFalse(engine.backupAvailable)
        assertEquals(10_000L, scheduler.tasks.last().delayMs)
        fast.action()
        original.action()
        assertTrue(failed.isEmpty())
        now += 1_000
        assertTrue(coordinator.updateCandidates(routes))
        scheduler.runNextWithDelay(0L)
        assertEquals(backup, coordinator.activeRequest())
        assertEquals(listOf(primary), failed)
    }

    @Test fun liveWindowRecoverySeeksInPlaceThenFallsBackOnAnotherMissBeforePicture() {
        coordinator.select(routes)
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        val miss = PlaybackEvent.Error(session, PlaybackErrorKind.BEHIND_LIVE_WINDOW, 1002)
        now += 45_000
        engine.emit(miss)
        assertEquals(1, engine.recoverToLiveCount)
        assertEquals(0, engine.reopenCount)
        assertEquals(5_500L, scheduler.tasks.single().delayMs)
        assertEquals(listOf(primary), engine.playedRequests)
        assertTrue(failed.isEmpty())
        engine.emit(miss)
        assertEquals(routes, engine.playedRequests)
        assertEquals(listOf(primary), failed)
        assertEquals(1, engine.recoverToLiveCount)
    }

    @Test fun recoveredPicturesCancelTheWatchdogButDoNotResetTheBudgetEarly() {
        coordinator.select(routes)
        val session = engine.lastSession
        val miss = PlaybackEvent.Error(session, PlaybackErrorKind.BEHIND_LIVE_WINDOW, 1002)
        repeat(2) {
            engine.emit(miss)
            val watchdog = scheduler.tasks.single()
            engine.emit(PlaybackEvent.FirstFrame(session))
            watchdog.action()
            assertTrue(failed.isEmpty())
        }
        engine.emit(miss)
        assertEquals(2, engine.recoverToLiveCount)
        assertEquals(backup, coordinator.activeRequest())
        assertEquals(listOf(primary), failed)
    }

    @Test fun offlinePauseManualSwitchAndStaleCallbacksNeverMarkRoutes() {
        coordinator.select(routes)
        val oldSession = engine.lastSession
        val deadline = scheduler.tasks.single()
        now += 1_500
        coordinator.pause()
        now += 90_000
        engine.emit(PlaybackEvent.Error(oldSession, PlaybackErrorKind.DECODER, 1))
        deadline.action()
        coordinator.resume()
        assertEquals(4_000L, scheduler.tasks.single().delayMs)
        assertTrue(coordinator.switchToNextSource())
        coordinator.select(routes)
        engine.emit(PlaybackEvent.Error(oldSession, PlaybackErrorKind.DECODER, 1))
        engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.OFFLINE, 2001))
        coordinator.select(routes)
        online = false
        now += 5_500
        scheduler.runNextWithDelay(5_500)
        coordinator.selectManualSource(primary)
        engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.AUTHORIZATION, 403))
        assertTrue(failed.isEmpty())
        assertEquals(routes, store.order(routes))
    }

    @Test fun freezeDemotesTheRouteAndOnlyStableManualPlaybackClearsIt() {
        coordinator.select(routes)
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        now += 15_000
        scheduler.runNextWithDelay(6_000)
        assertEquals(backup, coordinator.activeRequest())
        assertEquals(listOf(primary), failed)
        assertEquals(routes.reversed(), store.order(routes))

        coordinator.selectCatalogSource(
            coordinator.beginSelection("news"), store.order(routes), ManualSourceSelection.from(primary),
        )
        assertEquals(primary, coordinator.activeRequest())
        assertFalse(engine.backupAvailable)
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        repeat(60) {
            now += 1_000
            engine.emit(PlaybackEvent.VideoProgress(engine.lastSession, now * 1_000))
        }
        assertEquals(routes.reversed(), store.order(routes))
        scheduler.runNextWithDelay(60_000)
        assertEquals(routes, store.order(routes))
    }
}
