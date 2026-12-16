package com.kantv.app.ui

import com.kantv.app.epg.EpgChannelRef
import com.kantv.app.epg.EpgChannelSchedule
import com.kantv.app.epg.EpgProgramme
import com.kantv.app.playback.PlaybackErrorKind
import com.kantv.app.playback.PlaybackRouteClassifier
import com.kantv.app.playback.PlaybackStatusCopy
import com.kantv.app.playback.PlaybackUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackUxPolicyTest {

    // ---- Cold-start first-key swallow fix ----

    @Test fun coldStartThawNeverSwallowsKeyInFullscreenOrWhenCatalogUnchanged() {
        assertFalse(
            PlaybackUxPolicy.shouldConsumeStartupThawKey(
                isBrowseListScreen = false,
                hasPendingCatalogUpdate = true,
                isNavigationKey = true,
            ),
        )
        assertFalse(
            PlaybackUxPolicy.shouldConsumeStartupThawKey(
                isBrowseListScreen = true,
                hasPendingCatalogUpdate = false,
                isNavigationKey = true,
            ),
        )
        assertFalse(
            PlaybackUxPolicy.shouldConsumeStartupThawKey(
                isBrowseListScreen = true,
                hasPendingCatalogUpdate = true,
                isNavigationKey = false,
            ),
        )
        assertTrue(
            PlaybackUxPolicy.shouldConsumeStartupThawKey(
                isBrowseListScreen = true,
                hasPendingCatalogUpdate = true,
                isNavigationKey = true,
            ),
        )
    }

    // ---- PlaybackActivityFlag lifecycle onStart resume ----

    @Test fun reacquireNativeFlagOnlyForActiveNonTerminalNativePlayback() {
        assertTrue(PlaybackUxPolicy.shouldReacquireNativePlaybackOnResume(PlaybackUiState.Ready("c1"), true))
        assertTrue(PlaybackUxPolicy.shouldReacquireNativePlaybackOnResume(PlaybackUiState.Loading("c1"), true))
        assertTrue(PlaybackUxPolicy.shouldReacquireNativePlaybackOnResume(PlaybackUiState.Buffering("c1"), true))
        assertTrue(PlaybackUxPolicy.shouldReacquireNativePlaybackOnResume(PlaybackUiState.Recovering("c1", 1), true))

        assertFalse(PlaybackUxPolicy.shouldReacquireNativePlaybackOnResume(PlaybackUiState.Idle, true))
        assertFalse(
            PlaybackUxPolicy.shouldReacquireNativePlaybackOnResume(
                PlaybackUiState.Failed("c1", PlaybackErrorKind.TEMPORARY_NETWORK, 30_000L),
                true,
            ),
        )
        assertFalse(PlaybackUxPolicy.shouldReacquireNativePlaybackOnResume(PlaybackUiState.Ready("c1"), false))
    }

    // ---- Selecting already-playing channel dismisses instead of restarting ----

    @Test fun selectingAlreadyPlayingChannelWithoutSourceOverrideDismisses() {
        assertTrue(
            PlaybackUxPolicy.shouldDismissInsteadOfRestart(
                requestedChannelId = "c1",
                sourceIndex = null,
                activeChannelId = "c1",
                playbackState = PlaybackUiState.Ready("c1"),
                webPlayerClosed = false,
                hasActiveSession = true,
            ),
        )
        assertTrue(
            PlaybackUxPolicy.shouldDismissInsteadOfRestart(
                requestedChannelId = "c1",
                sourceIndex = null,
                activeChannelId = "c1",
                playbackState = PlaybackUiState.Loading("c1"),
                webPlayerClosed = false,
                hasActiveSession = true,
            ),
        )
        // Explicit source switch, failed/idle state, closed web player, or different channel must start/restart.
        assertFalse(
            PlaybackUxPolicy.shouldDismissInsteadOfRestart(
                requestedChannelId = "c1",
                sourceIndex = 1,
                activeChannelId = "c1",
                playbackState = PlaybackUiState.Ready("c1"),
                webPlayerClosed = false,
                hasActiveSession = true,
            ),
        )
        assertFalse(
            PlaybackUxPolicy.shouldDismissInsteadOfRestart(
                requestedChannelId = "c1",
                sourceIndex = null,
                activeChannelId = "c1",
                playbackState = PlaybackUiState.Failed("c1", PlaybackErrorKind.OFFLINE),
                webPlayerClosed = false,
                hasActiveSession = true,
            ),
        )
        assertFalse(
            PlaybackUxPolicy.shouldDismissInsteadOfRestart(
                requestedChannelId = "c1",
                sourceIndex = null,
                activeChannelId = "c1",
                playbackState = PlaybackUiState.Ready("c1"),
                webPlayerClosed = true,
                hasActiveSession = true,
            ),
        )
        assertFalse(
            PlaybackUxPolicy.shouldDismissInsteadOfRestart(
                requestedChannelId = "c2",
                sourceIndex = null,
                activeChannelId = "c1",
                playbackState = PlaybackUiState.Ready("c1"),
                webPlayerClosed = false,
                hasActiveSession = true,
            ),
        )
    }

    @Test fun pairedHubNeverAutoImportsDefaultNasM3u() {
        assertFalse(PlaybackUxPolicy.shouldAutoImportDefaultNasM3u(hubConfigured = true))
        assertTrue(PlaybackUxPolicy.shouldAutoImportDefaultNasM3u(hubConfigured = false))
    }

    // ---- Failure Hub sync -> retry once -> terminal fallback ----

    @Test fun failureSyncsHubOnceBeforeFallingBackOrWaiting() {
        val terminal = PlaybackUiState.Failed("c2", PlaybackErrorKind.AUTHORIZATION, autoRetryInMs = null)
        val transient = PlaybackUiState.Failed("c2", PlaybackErrorKind.TEMPORARY_NETWORK, autoRetryInMs = 30_000L)

        assertEquals(
            PlaybackUxPolicy.FailureAction.SYNC_HUB_FIRST,
            PlaybackUxPolicy.decideFailureAction(terminal, hubConfigured = true, alreadyTriedHubSyncRetry = false),
        )
        assertEquals(
            PlaybackUxPolicy.FailureAction.SYNC_HUB_FIRST,
            PlaybackUxPolicy.decideFailureAction(transient, hubConfigured = true, alreadyTriedHubSyncRetry = false),
        )
        assertEquals(
            PlaybackUxPolicy.FailureAction.TERMINAL_FALLBACK,
            PlaybackUxPolicy.decideFailureAction(terminal, hubConfigured = true, alreadyTriedHubSyncRetry = true),
        )
        assertEquals(
            PlaybackUxPolicy.FailureAction.WAIT_FOR_AUTO_RETRY,
            PlaybackUxPolicy.decideFailureAction(transient, hubConfigured = true, alreadyTriedHubSyncRetry = true),
        )
        assertEquals(
            PlaybackUxPolicy.FailureAction.TERMINAL_FALLBACK,
            PlaybackUxPolicy.decideFailureAction(terminal, hubConfigured = false, alreadyTriedHubSyncRetry = false),
        )

        assertEquals(
            PlaybackUxPolicy.PostFailureHubSyncAction.RETRY_ONCE,
            PlaybackUxPolicy.decidePostFailureHubSyncAction(appliedNewerPayload = true, autoRetryInMs = null),
        )
        assertEquals(
            PlaybackUxPolicy.PostFailureHubSyncAction.RETRY_ONCE,
            PlaybackUxPolicy.decidePostFailureHubSyncAction(appliedNewerPayload = true, autoRetryInMs = 30_000L),
        )
        assertEquals(
            PlaybackUxPolicy.PostFailureHubSyncAction.TERMINAL_FALLBACK,
            PlaybackUxPolicy.decidePostFailureHubSyncAction(appliedNewerPayload = false, autoRetryInMs = null),
        )
        assertEquals(
            PlaybackUxPolicy.PostFailureHubSyncAction.WAIT_FOR_AUTO_RETRY,
            PlaybackUxPolicy.decidePostFailureHubSyncAction(appliedNewerPayload = false, autoRetryInMs = 30_000L),
        )
    }

    @Test fun terminalFallbackPrefersPreviousChannelThenBrowseThenSettings() {
        assertEquals(
            PlaybackUxPolicy.TerminalFallback.PreviousChannel("c1"),
            PlaybackUxPolicy.decideTerminalFallback("c2", "c1", setOf("c1", "c2")),
        )
        // Never fall back to the same failed channel.
        assertEquals(
            PlaybackUxPolicy.TerminalFallback.OpenBrowse,
            PlaybackUxPolicy.decideTerminalFallback("c1", "c1", setOf("c1", "c2")),
        )
        assertEquals(
            PlaybackUxPolicy.TerminalFallback.OpenBrowse,
            PlaybackUxPolicy.decideTerminalFallback("c1", "missing", setOf("c1", "c2")),
        )
        assertEquals(
            PlaybackUxPolicy.TerminalFallback.OpenSettings,
            PlaybackUxPolicy.decideTerminalFallback("c1", null, emptySet()),
        )
    }

    @Test fun resumePostStopRecoversInterruptedFallbackOrFailureStatusCleanly() {
        // Interrupted during onBlocked fallback delay (currentPlaybackState == Idle)
        assertEquals(
            PlaybackUxPolicy.ResumePostStopAction.RUN_PENDING_TERMINAL_FALLBACK,
            PlaybackUxPolicy.decideResumePostStopAction(
                isFullscreen = true,
                hasPendingTerminalFallback = true,
                state = PlaybackUiState.Idle,
            ),
        )
        // Interrupted while failure Hub sync was in flight on terminal Failed
        assertEquals(
            PlaybackUxPolicy.ResumePostStopAction.RUN_TERMINAL_FALLBACK_FOR_FAILED,
            PlaybackUxPolicy.decideResumePostStopAction(
                isFullscreen = true,
                hasPendingTerminalFallback = false,
                state = PlaybackUiState.Failed("c2", PlaybackErrorKind.AUTHORIZATION, autoRetryInMs = null),
            ),
        )
        // Interrupted while failure Hub sync was in flight on cooldown Failed -> re-render cooldown status
        assertEquals(
            PlaybackUxPolicy.ResumePostStopAction.RENDER_CURRENT_STATE,
            PlaybackUxPolicy.decideResumePostStopAction(
                isFullscreen = true,
                hasPendingTerminalFallback = false,
                state = PlaybackUiState.Failed("c2", PlaybackErrorKind.TEMPORARY_NETWORK, autoRetryInMs = 30_000L),
            ),
        )
        // Loading / Buffering / Recovering re-render calm spinner after onStop hid statusView
        assertEquals(
            PlaybackUxPolicy.ResumePostStopAction.RENDER_CURRENT_STATE,
            PlaybackUxPolicy.decideResumePostStopAction(
                isFullscreen = true,
                hasPendingTerminalFallback = false,
                state = PlaybackUiState.Loading("c1"),
            ),
        )
        assertEquals(
            PlaybackUxPolicy.ResumePostStopAction.RENDER_CURRENT_STATE,
            PlaybackUxPolicy.decideResumePostStopAction(
                isFullscreen = true,
                hasPendingTerminalFallback = false,
                state = PlaybackUiState.Recovering("c1", 1),
            ),
        )
        // Ready / Idle without pending fallback or non-fullscreen overlays do nothing
        assertEquals(
            PlaybackUxPolicy.ResumePostStopAction.NONE,
            PlaybackUxPolicy.decideResumePostStopAction(
                isFullscreen = true,
                hasPendingTerminalFallback = false,
                state = PlaybackUiState.Ready("c1"),
            ),
        )
        assertEquals(
            PlaybackUxPolicy.ResumePostStopAction.NONE,
            PlaybackUxPolicy.decideResumePostStopAction(
                isFullscreen = false,
                hasPendingTerminalFallback = true,
                state = PlaybackUiState.Failed("c2", PlaybackErrorKind.AUTHORIZATION, autoRetryInMs = null),
            ),
        )
    }

    // ---- Unified Native status copy (PlaybackStatusCopy) ----

    @Test fun nativeLoadingHidesSecondsUnderTenAndRecoveringHidesRetryCap() {
        val early = PlaybackUxPolicy.nativeStatusDisplay(
            state = PlaybackUiState.Loading("c1"),
            channelName = "CCTV-1",
            elapsedSeconds = 3L,
            hadRecovery = false,
        ) as PlaybackUxPolicy.NativeStatusDisplay.Spinner
        assertEquals("正在打开 CCTV-1", early.line.headline)
        assertFalse(early.line.detail.contains("秒"))
        assertFalse(early.line.detail.contains("首次打开"))

        val slow = PlaybackUxPolicy.nativeStatusDisplay(
            state = PlaybackUiState.Loading("c1"),
            channelName = "CCTV-1",
            elapsedSeconds = PlaybackStatusCopy.FIRST_HINT_SECONDS,
            hadRecovery = false,
        ) as PlaybackUxPolicy.NativeStatusDisplay.Spinner
        assertTrue(slow.line.detail.contains("10 秒"))

        val recovering = PlaybackUxPolicy.nativeStatusDisplay(
            state = PlaybackUiState.Recovering("c1", attempt = 1),
            channelName = "CCTV-1",
            elapsedSeconds = 5L,
            hadRecovery = true,
        ) as PlaybackUxPolicy.NativeStatusDisplay.Spinner
        assertFalse("must not expose 1/2 retry cap", recovering.line.detail.contains("/2"))
        assertTrue(recovering.line.detail.contains("第 1 次尝试"))

        val recovered = PlaybackUxPolicy.nativeStatusDisplay(
            state = PlaybackUiState.Ready("c1"),
            channelName = "CCTV-1",
            elapsedSeconds = 0L,
            hadRecovery = true,
        )
        assertTrue(recovered is PlaybackUxPolicy.NativeStatusDisplay.Recovered)
        assertEquals(PlaybackStatusCopy.recovered(), (recovered as PlaybackUxPolicy.NativeStatusDisplay.Recovered).line)

        val cleanReady = PlaybackUxPolicy.nativeStatusDisplay(
            state = PlaybackUiState.Ready("c1"),
            channelName = "CCTV-1",
            elapsedSeconds = 0L,
            hadRecovery = false,
        )
        assertEquals(PlaybackUxPolicy.NativeStatusDisplay.Hidden, cleanReady)

        assertEquals(
            "这个频道暂时无法播放",
            PlaybackUxPolicy.sanitizeBlockedMessage(PlaybackRouteClassifier.EMPTY_ROUTE_MESSAGE),
        )
    }

    // ---- Rapid-zap debouncer + 2.5s fullscreen channel/EPG OSD ----

    @Test fun zapDebouncerAccumulatesRapidPressesAndWrapsCleanly() {
        assertEquals(250L, PlaybackUxPolicy.ZAP_DEBOUNCE_MS)
        assertEquals(2_500L, PlaybackUxPolicy.CHANNEL_OSD_DURATION_MS)
        val ids = listOf("a", "b", "c", "d")
        val debouncer = ChannelZapDebouncer()

        assertEquals("c", debouncer.step(ids, activeChannelId = "b", offset = 1) { it })
        assertEquals("d", debouncer.step(ids, activeChannelId = "b", offset = 1) { it })
        assertEquals("a", debouncer.step(ids, activeChannelId = "b", offset = 1) { it })
        assertEquals("d", debouncer.step(ids, activeChannelId = "b", offset = -1) { it })
        assertEquals("d", debouncer.consumePending(ids) { it })
        assertNull(debouncer.consumePending(ids) { it })
    }

    @Test fun channelOsdShowsFavoriteAndLiveOrUpcomingProgrammeAndHidesMissingEpg() {
        val schedule = EpgChannelSchedule(
            EpgChannelRef("c1", null, "CCTV-1"),
            "c1",
            listOf(
                EpgProgramme("1", 100L, 200L, "新闻联播"),
                EpgProgramme("2", 300L, 400L, "焦点访谈"),
            ),
        )
        val live = PlaybackUxPolicy.channelOsdContent("CCTV-1", isFavorite = true, schedule = schedule, nowMs = 150L)
        assertEquals("★ CCTV-1", live.title)
        assertEquals("正在播：新闻联播", live.subtitle)

        val upcoming = PlaybackUxPolicy.channelOsdContent("CCTV-1", isFavorite = false, schedule = schedule, nowMs = 250L)
        assertEquals("CCTV-1", upcoming.title)
        assertEquals("接下来：焦点访谈", upcoming.subtitle)

        val noEpg = PlaybackUxPolicy.channelOsdContent("CCTV-1", isFavorite = false, schedule = null, nowMs = 150L)
        assertEquals("CCTV-1", noEpg.title)
        assertNull(noEpg.subtitle)
    }
}
