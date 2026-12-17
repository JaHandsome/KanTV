package com.kantv.app.playback

import com.kantv.app.CatalogSourceSelectionResult
import com.kantv.app.catalog.FakeSharedPreferences
import com.kantv.app.selectCatalogSource
import com.kantv.app.ui.ManualSourceSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackCoordinatorTest {
    @Test fun firstFrameAndFrozenVideoNeverPromoteButStableMovingPicturesDo() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        var now = 0L
        val store = LocalRouteHealthStore(FakeSharedPreferences()) { now }
        val requests = listOf(request("tv"), request("tv", "second"))
        val coordinator = PlaybackCoordinator(
            engineFactory = { engine }, scheduler = scheduler,
            elapsedRealtimeMs = { now }, onStateChanged = {}, onFirstFrame = {},
            onPlaybackStable = store::recordStable,
        )
        coordinator.selectManualSource(requests.last())
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        assertEquals(requests, store.order(requests))
        now = 60_000L
        scheduler.runNextWithDelay(60_000L)
        assertEquals(requests, store.order(requests))
        coordinator.selectManualSource(requests.last())
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        engine.emit(PlaybackEvent.VideoProgress(engine.lastSession, 1_000))
        now += 60_000L
        scheduler.runNextWithDelay(60_000L)
        assertEquals(requests, store.order(requests))
        coordinator.selectManualSource(requests.last())
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        repeat(60) {
            now += 1_000L
            engine.emit(PlaybackEvent.VideoProgress(engine.lastSession, now * 1_000))
        }
        scheduler.runNextWithDelay(60_000L)
        assertEquals(requests.reversed(), store.order(requests))
        coordinator.selectManualSource(requests.first())
        assertEquals(requests.first(), engine.playedRequests.last())
    }

    @Test fun attemptFailureIncludesAutomaticSwitchTerminalAndCooldownButNeverManualOrInPlaceRetry() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val attempts = mutableListOf<PlaybackRequest>()
        val feedback = mutableListOf<PlaybackRequest>()
        val first = request("tv")
        val last = request("tv", "second")
        val coordinator = PlaybackCoordinator(
            engineFactory = { engine }, scheduler = scheduler,
            elapsedRealtimeMs = { 0L }, onStateChanged = {}, onFirstFrame = {},
            onSourceAttemptFailed = { source, _ -> attempts += source },
            onNativeSourceFailed = { source, _ -> feedback += source },
        )
        coordinator.select(listOf(first, last))
        assertTrue(coordinator.switchToNextSource())
        assertTrue(attempts.isEmpty())
        coordinator.select(listOf(first, last))
        repeat(2) { engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.AUTHORIZATION, 403)) }
        assertEquals(listOf(first, last), attempts)
        assertEquals(listOf(first), feedback)
        coordinator.selectManualSource(first)
        repeat(2) {
            engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.TEMPORARY_NETWORK, 503))
            scheduler.runNext()
        }
        assertEquals(2, attempts.size)
        engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.TEMPORARY_NETWORK, 503))
        assertEquals(listOf(first, last, first), attempts)
        assertEquals(listOf(first), feedback)
    }

    @Test fun midPlaybackFailureIsSettledBeforeStartingTheNextSource() {
        val engine = FakeEngine()
        val first = request("one").copy(hubUrlKey = "a".repeat(40), hubRoute = "hls-ts")
        val second = request("one", "backup").copy(hubUrlKey = "b".repeat(40), hubRoute = "hls-ts")
        val events = mutableListOf<String>()
        val coordinator = PlaybackCoordinator(
            engineFactory = { engine }, scheduler = FakeScheduler(),
            elapsedRealtimeMs = { 0L }, onStateChanged = {}, onFirstFrame = { events += "frame" },
            onNativeSourceFailed = { source, kind ->
                assertEquals(first, source)
                assertEquals(PlaybackErrorKind.AUTHORIZATION, kind)
                assertEquals(listOf(first), engine.playedRequests)
                events += "failed"
            },
            onActiveSourceChanged = { source ->
                assertEquals(second, source)
                events += "switched"
            },
        )
        coordinator.select(listOf(first, second))
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.AUTHORIZATION, 403))
        assertEquals(listOf("frame", "failed", "switched"), events)
        assertEquals(listOf(first, second), engine.playedRequests)
    }

    @Test fun manualSwitchAndRetryWithoutLeavingTheSourceDoNotReportNativeFailure() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val failures = mutableListOf<PlaybackRequest>()
        val coordinator = PlaybackCoordinator(
            engineFactory = { engine }, scheduler = scheduler,
            elapsedRealtimeMs = { 0L }, onStateChanged = {}, onFirstFrame = {},
            onNativeSourceFailed = { source, _ -> failures += source },
        )
        coordinator.select(listOf(request("one"), request("one", "backup")))
        assertTrue(coordinator.switchToNextSource())
        engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.TEMPORARY_NETWORK, 503))
        scheduler.runNext()
        assertEquals(1, engine.reopenCount)
        assertTrue(failures.isEmpty())
    }

    @Test fun exhaustedRebufferBudgetSwitchesThenEntersNativeCooldown() {
        val engine = FakeEngine()
        val first = request("one")
        val second = request("one", "backup")
        val failed = mutableListOf<PlaybackRequest>()
        var now = 0L
        val states = mutableListOf<PlaybackUiState>()
        val coordinator = PlaybackCoordinator(
            engineFactory = { engine }, scheduler = FakeScheduler(),
            policy = RecoveryPolicy(maxAutomaticReopens = 0),
            elapsedRealtimeMs = { now }, onStateChanged = states::add, onFirstFrame = {},
            onNativeSourceFailed = { source, kind ->
                assertEquals(PlaybackErrorKind.TEMPORARY_NETWORK, kind)
                failed += source
            },
            onActiveSourceChanged = { assertEquals(listOf(first), failed) },
        )
        coordinator.select(listOf(first, second))
        repeat(2) {
            engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
            now += 20_000L
            engine.emit(PlaybackEvent.Loading(engine.lastSession))
            now += 26_000L
            engine.emit(PlaybackEvent.Ready(engine.lastSession))
        }
        assertEquals(listOf(first, second), engine.playedRequests)
        assertEquals(listOf(first), failed)
        assertEquals(PlaybackUiState.Failed("one", PlaybackErrorKind.TEMPORARY_NETWORK, 30_000L), states.last())
    }

    @Test fun manualSourceSelectionResolvesByIdentityAndReportsMissingRouteInsteadOfFallingBack() {
        val engine = FakeEngine()
        val coordinator = coordinator(engine, FakeScheduler(), mutableListOf())
        val first = PlaybackRequest("one", "https://example.invalid/1.m3u8?sig=a", hubRoute = "hls", hubUrlKey = "key-1")
        val second = PlaybackRequest("one", "https://example.invalid/2.m3u8?sig=b", hubRoute = "flv", hubUrlKey = "key-2")
        val requests = listOf(first, second)
        fun select(manual: ManualSourceSelection?, sources: List<PlaybackRequest> = requests) =
            coordinator.selectCatalogSource(coordinator.beginSelection("one"), sources, manual)

        // Null manual source selects the full catalog lineup
        val auto = select(null) as CatalogSourceSelectionResult.Selected
        assertEquals(requests, auto.session.route.requests)
        assertEquals(requests, auto.attemptedRequests)

        // Selecting second survives list reordering (index changed from 1 to 0)
        val pickedSecond = ManualSourceSelection.from(second)
        val reordered = select(pickedSecond, listOf(second, first)) as CatalogSourceSelectionResult.Selected
        assertEquals(listOf(second), reordered.session.route.requests)
        assertEquals(listOf(second), reordered.attemptedRequests)

        // Signed token rotation resolves by stable hubUrlKey
        val rotatedFirst = first.copy(uri = "https://example.invalid/1.m3u8?sig=fresh")
        val rotated = select(ManualSourceSelection.from(first), listOf(second, rotatedFirst)) as CatalogSourceSelectionResult.Selected
        assertEquals(listOf(rotatedFirst), rotated.session.route.requests)

        // Missing route returns ManualSourceUnavailable without starting another route
        val playedBeforeMissing = engine.playedRequests.size
        assertEquals(
            CatalogSourceSelectionResult.ManualSourceUnavailable,
            select(pickedSecond, listOf(first)),
        )
        assertEquals(playedBeforeMissing, engine.playedRequests.size)

        assertEquals(CatalogSourceSelectionResult.NoSources, select(null, emptyList()))
        assertEquals(playedBeforeMissing, engine.playedRequests.size)
    }

    @Test fun onlyCurrentUnstartedSelectionCanBeResumed() {
        val engine = FakeEngine()
        val coordinator = coordinator(engine, FakeScheduler(), mutableListOf())
        val first = coordinator.beginSelection("one")
        assertTrue(coordinator.isSelectionPending(first))
        val other = coordinator.beginSelection("two")
        assertFalse(coordinator.isSelectionPending(first))
        assertTrue(coordinator.isSelectionPending(other))
        val current = coordinator.beginSelection("one")
        assertFalse(coordinator.isSelectionPending(other))
        assertNull(coordinator.selectRequests(first, listOf(request("one"))))
        coordinator.pause()
        coordinator.resume()
        assertTrue(coordinator.isSelectionPending(current))
        assertTrue(engine.playedRequests.isEmpty())

        val started = coordinator.selectRequests(current, listOf(request("one")))
        assertEquals("one", started?.route?.channelId)
        assertFalse(coordinator.isSelectionPending(current))
        assertFalse(coordinator.isSelectionPending(requireNotNull(coordinator.currentSelectionToken())))
        assertNull(coordinator.selectRequests(current, listOf(request("one"))))
        assertEquals(1, engine.playedRequests.size)

        val stopped = coordinator.beginSelection("two")
        assertTrue(coordinator.isSelectionPending(stopped))
        coordinator.stop()
        assertFalse(coordinator.isSelectionPending(stopped))
        assertNull(coordinator.selectRequests(stopped, listOf(request("two"))))
        val released = coordinator.beginSelection("three")
        assertTrue(coordinator.isSelectionPending(released))
        coordinator.release()
        assertFalse(coordinator.isSelectionPending(released))
        assertNull(coordinator.selectRequests(released, listOf(request("three"))))
    }

    @Test fun supersededLoadsCannotStartFeedbackAndSwitchesAreReportedOnce() {
        val engine = FakeEngine()
        val switches = mutableListOf<PlaybackRequest>()
        val coordinator = PlaybackCoordinator(
            engineFactory = { engine }, scheduler = FakeScheduler(),
            elapsedRealtimeMs = { 0L }, onStateChanged = {}, onFirstFrame = {},
            onActiveSourceChanged = switches::add,
        )
        val old = coordinator.beginSelection("old")
        val current = coordinator.beginSelection("one")
        val primary = request("one")
        val backup = request("one", "backup")
        val session = coordinator.selectRequests(current, listOf(primary, backup))!!
        assertEquals(primary, session.route.requests.first())
        assertNull(coordinator.selectRequests(old, listOf(request("old"))))
        assertTrue(switches.isEmpty())
        assertTrue(coordinator.switchToNextSource())
        assertEquals(listOf(backup), switches)
    }

    @Test fun manualNativePickDoesNotInheritThePreviousBackup() {
        val engine = FakeEngine()
        val states = mutableListOf<PlaybackUiState>()
        val coordinator = coordinator(engine, FakeScheduler(), states)
        coordinator.select(listOf(request("one"), request("one", "backup")))
        coordinator.selectManualSource(request("one", "manual"))
        engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.AUTHORIZATION, 403))
        assertEquals(PlaybackUiState.Failed("one", PlaybackErrorKind.AUTHORIZATION), states.last())
    }

    @Test
    fun readyWithoutDisplayedFrameKeepsLoadingVisible() {
        val engine = FakeEngine()
        val states = mutableListOf<PlaybackUiState>()
        val coordinator = coordinator(engine, FakeScheduler(), states)
        coordinator.select(request("one"))
        engine.emit(PlaybackEvent.Ready(engine.lastSession))
        assertEquals(PlaybackUiState.Loading("one", OpeningStage.PREPARING), states.last())
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        assertEquals(PlaybackUiState.Ready("one"), states.last())
    }

    @Test
    fun fiftyRepeatedSelectionsDropAllOldSessionEvents() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val states = mutableListOf<PlaybackUiState>()
        val coordinator = coordinator(engine, scheduler, states)
        val sessions = mutableListOf<Long>()
        repeat(50) {
            coordinator.select(request("same"))
            sessions += engine.lastSession
        }
        sessions.dropLast(1).forEach { old ->
            engine.emit(PlaybackEvent.FirstFrame(old))
            engine.emit(PlaybackEvent.Loading(old))
        }
        assertEquals(50, engine.playedRequests.size)
        assertEquals(PlaybackUiState.Loading("same"), states.last())
        assertEquals(15_000L, scheduler.tasks.single().delayMs)
    }

    @Test
    fun endedLiveStreamUsesTheSameBoundedRecoveryPolicy() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val states = mutableListOf<PlaybackUiState>()
        val coordinator = coordinator(engine, scheduler, states)
        coordinator.select(PlaybackRequest("channel-a", "https://example.invalid/a.m3u8"))

        engine.emit(PlaybackEvent.Ended(engine.lastSession))

        assertTrue(states.last() is PlaybackUiState.Recovering)
        assertEquals(1, scheduler.tasks.size)
        scheduler.runNext()
        assertEquals(1, engine.reopenCount)
    }

    @Test
    fun staleErrorCannotReplaceNewChannelState() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val states = mutableListOf<PlaybackUiState>()
        val coordinator = coordinator(engine, scheduler, states)
        coordinator.select(request("one"))
        val oldSession = engine.lastSession
        coordinator.select(request("two"))

        engine.emit(PlaybackEvent.Error(oldSession, PlaybackErrorKind.TEMPORARY_NETWORK, 2001))

        assertEquals(PlaybackUiState.Loading("two"), states.last())
        assertEquals(15_000L, scheduler.tasks.single().delayMs)
    }

    @Test
    fun exhaustedFastRecoveryKeepsExternalRouteSession() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val states = mutableListOf<PlaybackUiState>()
        val coordinator = coordinator(engine, scheduler, states)
        coordinator.select(request("one"))
        val session = engine.lastSession

        repeat(2) {
            engine.emit(PlaybackEvent.Error(session, PlaybackErrorKind.TEMPORARY_NETWORK, 2001))
            scheduler.runNext()
        }
        engine.emit(PlaybackEvent.Error(session, PlaybackErrorKind.TEMPORARY_NETWORK, 2001))

        assertEquals(2, engine.reopenCount)
        assertEquals(PlaybackUiState.Failed("one", PlaybackErrorKind.TEMPORARY_NETWORK, 30_000L), states.last())
        assertEquals(30_000L, scheduler.tasks.single().delayMs)
        scheduler.runNext()
        assertEquals(2, engine.playedRequests.size)
        assertEquals(session, engine.lastSession)
    }

    @Test
    fun firstFrameSavesOnlyActiveChannel() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val saved = mutableListOf<String>()
        val coordinator = PlaybackCoordinator(
            engine, scheduler, elapsedRealtimeMs = { 0L },
            onStateChanged = {}, onFirstFrame = saved::add,
        )
        coordinator.select(request("one"))
        val oldSession = engine.lastSession
        coordinator.select(request("two"))
        engine.emit(PlaybackEvent.FirstFrame(oldSession))
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))

        assertEquals(listOf("two"), saved)
    }

    @Test
    fun authorizationFailureSwitchesSourceWithinStableRouteSession() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val states = mutableListOf<PlaybackUiState>()
        val coordinator = coordinator(engine, scheduler, states)
        coordinator.select(listOf(request("one", "primary"), request("one", "backup")))
        val primarySession = engine.lastSession

        engine.emit(PlaybackEvent.Error(primarySession, PlaybackErrorKind.AUTHORIZATION, 403))

        assertEquals(2, engine.playedRequests.size)
        assertTrue(engine.playedRequests.last().uri.endsWith("/backup"))
        assertEquals(primarySession, engine.lastSession)
        assertEquals(PlaybackUiState.Loading("one", OpeningStage.TRYING_ALTERNATIVE), states.last())
        assertEquals(15_000L, scheduler.tasks.single().delayMs)
    }

    @Test
    fun endedStreamSwitchesToNextSourceBeforeUsingRetryBudget() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler, mutableListOf())
        coordinator.select(listOf(request("one", "primary"), request("one", "backup")))

        engine.emit(PlaybackEvent.Ended(engine.lastSession))

        assertTrue(engine.playedRequests.last().uri.endsWith("/backup"))
        assertEquals(0, engine.reopenCount)
        assertEquals(15_000L, scheduler.tasks.single().delayMs)
    }

    @Test
    fun oldSourceDeadlineIsDroppedAfterFallback() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val states = mutableListOf<PlaybackUiState>()
        val coordinator = coordinator(engine, scheduler, states)
        coordinator.select(listOf(request("one", "primary"), request("one", "backup")))
        val primarySession = engine.lastSession
        engine.emit(PlaybackEvent.Loading(primarySession))
        val oldDeadline = scheduler.tasks.single { it.delayMs == 5_500L }.action
        engine.emit(PlaybackEvent.Error(primarySession, PlaybackErrorKind.DECODER, 1))
        oldDeadline()

        assertEquals(2, engine.playedRequests.size)
        assertEquals(PlaybackUiState.Loading("one", OpeningStage.TRYING_ALTERNATIVE), states.last())
    }

    @Test
    fun prolongedBufferingAfterFirstFrameSwitchesToNextSource() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler, mutableListOf())
        coordinator.select(listOf(request("one", "primary"), request("one", "backup")))
        val primarySession = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(primarySession))
        engine.emit(PlaybackEvent.Loading(primarySession))

        // 25s 对齐 RebufferHealthPolicy.SINGLE_REBUFFER_LIMIT_MS：先原地等，超过才换源。
        scheduler.runNextWithDelay(25_000)

        assertTrue(engine.playedRequests.last().uri.endsWith("/backup"))
        assertEquals(primarySession, engine.lastSession)
    }

    @Test
    fun bufferingAfterFirstFrameIsDifferentFromInitialLoading() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val states = mutableListOf<PlaybackUiState>()
        val coordinator = coordinator(engine, scheduler, states)
        coordinator.select(request("one"))
        val session = engine.lastSession

        engine.emit(PlaybackEvent.FirstFrame(session))
        engine.emit(PlaybackEvent.Loading(session))

        assertEquals(PlaybackUiState.Buffering("one"), states.last())
    }

    @Test
    fun readyBeforeBufferingDeadlineKeepsCurrentSource() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler, mutableListOf())
        coordinator.select(listOf(request("one", "primary"), request("one", "backup")))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        engine.emit(PlaybackEvent.Loading(session))
        engine.emit(PlaybackEvent.Ready(session))

        assertTrue(scheduler.tasks.none { it.delayMs == 25_000L })
        assertEquals(1, engine.playedRequests.size)
    }

    @Test
    fun manualSourceSwitchExposesOneBasedLineNumberAndDoesNothingPastLastSource() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler, mutableListOf())
        coordinator.select(listOf(request("one", "primary"), request("one", "backup")))

        assertEquals(1, coordinator.sourceIndex)
        assertEquals(2, coordinator.sourceCount)
        assertTrue(coordinator.switchToNextSource())
        assertEquals(2, coordinator.sourceIndex)
        assertTrue(!coordinator.switchToNextSource())
        assertEquals(2, engine.playedRequests.size)
    }

    @Test
    fun firstFrameDeadlineWithBackupSwitchesImmediately() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler, mutableListOf())
        coordinator.select(listOf(request("one", "primary"), request("one", "backup")))
        val primarySession = engine.lastSession
        engine.emit(PlaybackEvent.Loading(primarySession))

        scheduler.runNextWithDelay(5_500)

        assertTrue(engine.playedRequests.last().uri.endsWith("/backup"))
        assertEquals(primarySession, engine.lastSession)
    }

    @Test
    fun bufferingDeadlineCannotSwitchSourceWhilePaused() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler, mutableListOf())
        coordinator.select(listOf(request("one", "primary"), request("one", "backup")))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        engine.emit(PlaybackEvent.Loading(session))
        val delayedAction = scheduler.tasks.first { it.delayMs == 25_000L }.action

        coordinator.pause()
        delayedAction()

        assertEquals(1, engine.playedRequests.size)
    }

    @Test
    fun recoveryWaitingDuringPauseReopensWhenPlaybackResumes() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler, mutableListOf())
        coordinator.select(request("one"))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        engine.emit(PlaybackEvent.Error(session, PlaybackErrorKind.TEMPORARY_NETWORK, 2001))

        coordinator.pause()
        coordinator.resume()

        assertEquals(1, engine.reopenCount)
        assertEquals(1, engine.resumeCount)
    }

    @Test
    fun frozenVideoTriesAnotherKernelBeforeAnotherSource() {
        val engine = FakeEngine().apply { alternativeAvailable = true }
        val scheduler = FakeScheduler()
        var clock = 0L
        val coordinator = PlaybackCoordinator(
            engine, scheduler, elapsedRealtimeMs = { clock },
            onStateChanged = { _ -> }, onFirstFrame = {},
        )
        coordinator.select(listOf(request("one", "primary"), request("one", "backup")))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        // 画面持续不推进越过安全阀（15 秒）后才动手换内核。
        clock = 20_000L

        scheduler.runNextWithDelay(6_000)

        assertEquals(1, engine.alternativeAttempts)
        assertEquals(1, engine.playedRequests.size)
        assertTrue(engine.playedRequests.single().uri.endsWith("/primary"))
    }

    @Test
    fun freezeCheckAtSixSecondsSchedulesTheFifteenSecondAction() {
        val engine = FakeEngine().apply { alternativeAvailable = true }
        val scheduler = FakeScheduler()
        var clock = 0L
        val coordinator = PlaybackCoordinator(
            engine, scheduler, elapsedRealtimeMs = { clock },
            onStateChanged = {}, onFirstFrame = {},
        )
        coordinator.select(request("one"))
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        clock = 6_000L
        scheduler.runNextWithDelay(6_000)
        assertEquals(0, engine.alternativeAttempts)
        clock = 15_000L
        scheduler.runNextWithDelay(9_000)
        assertEquals(1, engine.alternativeAttempts)
    }

    @Test
    fun pausedOrSupersededFreezeActionCannotRecover() {
        val engine = FakeEngine().apply { alternativeAvailable = true }
        val scheduler = FakeScheduler()
        var clock = 0L
        val coordinator = PlaybackCoordinator(
            engine, scheduler, elapsedRealtimeMs = { clock },
            onStateChanged = {}, onFirstFrame = {},
        )
        coordinator.select(request("one"))
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        clock = 6_000L
        scheduler.runNextWithDelay(6_000)
        val oldAction = scheduler.tasks.first { it.delayMs == 9_000L }.action
        coordinator.pause()
        clock = 15_000L
        oldAction()
        coordinator.resume()
        engine.emit(PlaybackEvent.VideoProgress(engine.lastSession, 1_000L))
        oldAction()
        coordinator.select(request("two"))
        oldAction()
        assertEquals(0, engine.alternativeAttempts)
    }

    @Test
    fun continuingVideoProgressKeepsCurrentKernelAndSource() {
        val engine = FakeEngine().apply { alternativeAvailable = true }
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler, mutableListOf())
        coordinator.select(listOf(request("one", "primary"), request("one", "backup")))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        val oldDeadline = scheduler.tasks.first { it.delayMs == 6_000L }.action
        engine.emit(PlaybackEvent.VideoProgress(session, 1_000_000L))

        oldDeadline()

        assertEquals(0, engine.alternativeAttempts)
        assertEquals(1, engine.playedRequests.size)
    }

    @Test
    fun stablePlaybackTeachesEnginePreference() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler, mutableListOf())
        coordinator.select(request("one"))
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        // 「稳定」以画面为准：窗口内必须有真实画面推进，否则"播放器报就绪、画面冻着"的线
        // 会被误判为稳定并重置恢复预算（2026-09-17 实证的死循环）。
        engine.emit(PlaybackEvent.VideoProgress(engine.lastSession, 1_000L))

        scheduler.runNextWithDelay(60_000)

        assertEquals(1, engine.stableNotifications)
    }

    /**
     * 画面冻着（播放器仍报就绪）不得被判为"稳定"：否则会重置恢复预算，
     * 陷入"每几分钟试两次 → 判成功 → 再等一分钟"的死循环（2026-09-17 实证）。
     */
    @Test
    fun frozenPictureIsNeverTreatedAsStable() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        var clock = 0L
        val coordinator = PlaybackCoordinator(
            engine, scheduler, elapsedRealtimeMs = { clock },
            onStateChanged = { _ -> }, onFirstFrame = {},
        )
        coordinator.select(request("one"))
        clock = 1_000L
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        engine.emit(PlaybackEvent.VideoProgress(engine.lastSession, 1_000L))
        // 画面从此不再推进；把时钟推过 60 秒稳定窗口（也已远超 6 秒冻结阈值）。
        clock = 61_000L

        scheduler.tasks.last { it.delayMs == 60_000L }.action()

        assertEquals(0, engine.stableNotifications)
    }

    /** 画面冻结时会真的进入恢复阶梯（不再是"检测到了但没有动作"）。 */
    @Test
    fun frozenPictureEnterSRecoveryInsteadOfSilence() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        var clock = 0L
        val states = mutableListOf<PlaybackUiState>()
        val coordinator = PlaybackCoordinator(
            engine, scheduler, elapsedRealtimeMs = { clock },
            onStateChanged = states::add, onFirstFrame = {},
        )
        coordinator.select(request("one"))
        clock = 1_000L
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        engine.emit(PlaybackEvent.VideoProgress(engine.lastSession, 1_000L))
        clock = 20_000L  // 距上次推进 19 秒：已过 6 秒留痕阈值、也越过 15 秒动作安全阀

        scheduler.tasks.last { it.delayMs == 6_000L }.action()

        assertTrue(
            "画面冻结应触发恢复，而不是静默",
            states.any { it is PlaybackUiState.Recovering } || engine.reopenCount > 0,
        )
    }

    /**
     * 自愈期间刷新候选：正在播放的线路不动，但下一次切线用**新阵容**的顺序。
     * （枢纽中途修好/换线后，整场沿用开播阵容会一直停在坏线上。）
     */
    @Test
    fun candidateRefreshKeepsPlayingLineAndUsesFreshLineupForNextSwitch() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler, mutableListOf())
        coordinator.select(request("one", "a"))
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))

        val changed = coordinator.updateCandidates(
            listOf(request("one", "a"), request("one", "b")),
        )

        assertTrue(changed)
        assertTrue(coordinator.switchToNextSource())
        assertEquals("https://example.invalid/b", engine.playedRequests.last().uri)
    }

    @Test
    fun failureInvalidatesPendingStablePlaybackLearning() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = coordinator(engine, scheduler, mutableListOf())
        coordinator.select(request("one"))
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        val staleStableAction = scheduler.tasks.first { it.delayMs == 60_000L }.action

        engine.emit(PlaybackEvent.Error(session, PlaybackErrorKind.OFFLINE, 2001))
        staleStableAction()

        assertEquals(0, engine.stableNotifications)
    }

    @Test fun trackChoicesBelongToTheActiveChannelAndAreClearedOnReplacement() {
        val engine = FakeEngine()
        val states = mutableListOf<PlaybackUiState>()
        val snapshots = mutableListOf<PlaybackTrackSnapshot?>()
        lateinit var coordinator: PlaybackCoordinator
        coordinator = PlaybackCoordinator(
            engine, FakeScheduler(), elapsedRealtimeMs = { 0L },
            onStateChanged = states::add, onFirstFrame = {},
            onTracksChanged = { snapshots += coordinator.trackSnapshot },
        )
        coordinator.select(listOf(request("one"), request("one", "backup")))
        val session = engine.lastSession
        val tracks = listOf(PlaybackTrackInfo(PlaybackTrackKind.AUDIO, "aac", null, "zh", selectionId = "a"))
        val event = PlaybackEvent.Technical(session, PlaybackTechnicalUpdate.TracksDetected(tracks))
        engine.emit(event)
        assertEquals(PlaybackTrackSnapshot(session, "one", tracks), snapshots.single())
        assertEquals(PlaybackUiState.Loading("one", OpeningStage.PREPARING), states.last())
        assertTrue(coordinator.switchToNextSource())
        assertNull(coordinator.trackSnapshot)
        engine.emit(event)
        engine.emit(PlaybackEvent.Technical(session, PlaybackTechnicalUpdate.KernelSelected(
            PlaybackKernel.MEDIA3, KernelSelectionReason.MANUAL_REOPEN,
        )))
        assertNull(coordinator.trackSnapshot)
        coordinator.select(request("two"))
        engine.emit(event)
        assertEquals(2, snapshots.size)
        assertNull(coordinator.trackSnapshot)
        engine.emit(event.copy(sessionId = engine.lastSession))
        assertEquals(PlaybackTrackSnapshot(engine.lastSession, "two", tracks), snapshots.last())
        coordinator.stop()
        assertNull(coordinator.trackSnapshot)
    }

    @Test fun receivingMediaAdvancesOpeningButNeverClaimsAFrameWasDisplayed() {
        val engine = FakeEngine()
        val states = mutableListOf<PlaybackUiState>()
        val c = coordinator(engine, FakeScheduler(), states)
        c.select(request("one"))
        val old = engine.lastSession
        engine.emit(PlaybackEvent.Technical(old, PlaybackTechnicalUpdate.PreparingPlayback))
        assertEquals(PlaybackUiState.Loading("one", OpeningStage.PREPARING), states.last())
        engine.emit(PlaybackEvent.Loading(old))
        assertEquals(PlaybackUiState.Loading("one", OpeningStage.PREPARING), states.last())
        c.select(request("two"))
        engine.emit(PlaybackEvent.Technical(old, PlaybackTechnicalUpdate.PreparingPlayback))
        assertEquals(PlaybackUiState.Loading("two"), states.last())
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        engine.emit(PlaybackEvent.Technical(engine.lastSession, PlaybackTechnicalUpdate.PreparingPlayback))
        assertEquals(PlaybackUiState.Ready("two"), states.last())
    }

    private fun exhaust(engine: FakeEngine, scheduler: FakeScheduler) {
        repeat(2) {
            engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.TEMPORARY_NETWORK, 2001))
            scheduler.runNext()
        }
        engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.TEMPORARY_NETWORK, 2001))
    }

    @Test fun cooldownBacksOffAndCannotReviveAnOldChannel() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val c = coordinator(engine, scheduler, mutableListOf())
        c.select(request("one"))
        exhaust(engine, scheduler)
        scheduler.runNext()
        exhaust(engine, scheduler)
        assertEquals(60_000L, scheduler.tasks.single().delayMs)
        val old = scheduler.tasks.single().action
        c.select(request("two"))
        old()
        assertEquals(3, engine.playedRequests.size)
        assertEquals("two", engine.playedRequests.last().channelId)
    }

    @Test fun cooldownPausesAndResumesWithoutImmediateReopen() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val c = coordinator(engine, scheduler, mutableListOf())
        c.select(request("one"))
        exhaust(engine, scheduler)
        val old = scheduler.tasks.single().action
        c.pause()
        assertTrue(scheduler.tasks.isEmpty())
        c.resume()
        old()
        assertEquals(1, engine.playedRequests.size)
        assertEquals(30_000L, scheduler.tasks.single().delayMs)
        scheduler.runNext()
        assertEquals(2, engine.playedRequests.size)
    }

    @Test fun lateEventsCannotCancelCooldownAndStopCancelsIt() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val states = mutableListOf<PlaybackUiState>()
        val c = coordinator(engine, scheduler, states)
        c.select(request("one"))
        exhaust(engine, scheduler)
        val old = scheduler.tasks.single().action
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.TEMPORARY_NETWORK, 2001))
        assertTrue(states.last() is PlaybackUiState.Failed)
        assertEquals(30_000L, scheduler.tasks.single().delayMs)
        c.stop()
        old()
        assertEquals(1, engine.playedRequests.size)
        assertEquals(PlaybackUiState.Idle, states.last())
    }

    @Test fun unavailableAuthorizationDoesNotReconnectForever() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val states = mutableListOf<PlaybackUiState>()
        val c = coordinator(engine, scheduler, states)
        c.select(request("one"))
        engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.AUTHORIZATION, 403))
        c.pause()
        c.resume()
        assertTrue(scheduler.tasks.isEmpty())
        assertEquals(0, engine.reopenCount)
        assertEquals(PlaybackUiState.Failed("one", PlaybackErrorKind.AUTHORIZATION), states.last())
    }

    private fun coordinator(
        engine: FakeEngine,
        scheduler: FakeScheduler,
        states: MutableList<PlaybackUiState>,
    ) = PlaybackCoordinator(
        engine, scheduler, elapsedRealtimeMs = { 0L },
        onStateChanged = states::add, onFirstFrame = {},
    )

    private fun request(id: String, source: String = "live") =
        PlaybackRequest(id, "https://example.invalid/$source")
}

internal class FakeEngine : PlaybackEngine {
    private var listener: (PlaybackEvent) -> Unit = {}
    var lastSession = 0L
    var reopenCount = 0
    var resumeCount = 0
    var alternativeAvailable = false
    var alternativeAttempts = 0
    var lastAlternativeKind: PlaybackErrorKind? = null
    var stableNotifications = 0
    var recoverToLiveCount = 0
    var backupAvailable = false
    val playedRequests = mutableListOf<PlaybackRequest>()

    override fun setEventListener(listener: (PlaybackEvent) -> Unit) { this.listener = listener }
    override fun setHasBackupSource(available: Boolean) { backupAvailable = available }
    override fun play(sessionId: Long, request: PlaybackRequest) {
        lastSession = sessionId
        playedRequests += request
    }
    override fun reopen(sessionId: Long) { if (sessionId == lastSession) reopenCount++ }
    override fun recoverToLive(sessionId: Long) { if (sessionId == lastSession) recoverToLiveCount++ }
    override fun pause() = Unit
    override fun resume() { resumeCount++ }
    override fun stop() = Unit
    override fun release() = Unit
    override fun tryAlternative(sessionId: Long, kind: PlaybackErrorKind, errorCode: Int): Boolean {
        alternativeAttempts++
        lastAlternativeKind = kind
        return sessionId == lastSession && alternativeAvailable
    }
    override fun onPlaybackStable(sessionId: Long) {
        if (sessionId == lastSession) stableNotifications++
    }
    fun emit(event: PlaybackEvent) = listener(event)
}

internal class FakeScheduler : RetryScheduler {
    data class Task(val delayMs: Long, val action: () -> Unit)

    val tasks = ArrayDeque<Task>()
    override fun schedule(delayMs: Long, action: () -> Unit) { tasks.addLast(Task(delayMs, action)) }
    override fun cancelAll() { tasks.clear() }
    fun runNext() = tasks.removeFirst().action.invoke()
    fun runNextWithDelay(delayMs: Long) {
        val task = tasks.first { it.delayMs == delayMs }
        tasks.remove(task)
        task.action.invoke()
    }
}
