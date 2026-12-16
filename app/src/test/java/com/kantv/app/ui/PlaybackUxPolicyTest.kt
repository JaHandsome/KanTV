package com.kantv.app.ui

import com.kantv.app.catalog.ChannelEntity
import com.kantv.app.epg.EpgChannelRef
import com.kantv.app.epg.EpgChannelSchedule
import com.kantv.app.epg.EpgProgramme
import com.kantv.app.playback.DrmRequest
import com.kantv.app.playback.PlaybackErrorKind
import com.kantv.app.playback.PlaybackRequest
import com.kantv.app.playback.PlaybackRouteClassifier
import com.kantv.app.playback.PlaybackStatusCopy
import com.kantv.app.playback.PlaybackUiState
import com.kantv.app.playback.RouteSourceKind
import com.kantv.app.playback.SupportedWebLivePage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
                hasManualSource = false,
                activeChannelId = "c1",
                playbackState = PlaybackUiState.Ready("c1"),
                webPlayerClosed = false,
                hasActiveSession = true,
            ),
        )
        assertTrue(
            PlaybackUxPolicy.shouldDismissInsteadOfRestart(
                requestedChannelId = "c1",
                hasManualSource = false,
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
                hasManualSource = true,
                activeChannelId = "c1",
                playbackState = PlaybackUiState.Ready("c1"),
                webPlayerClosed = false,
                hasActiveSession = true,
            ),
        )
        assertFalse(
            PlaybackUxPolicy.shouldDismissInsteadOfRestart(
                requestedChannelId = "c1",
                hasManualSource = false,
                activeChannelId = "c1",
                playbackState = PlaybackUiState.Failed("c1", PlaybackErrorKind.OFFLINE),
                webPlayerClosed = false,
                hasActiveSession = true,
            ),
        )
        assertFalse(
            PlaybackUxPolicy.shouldDismissInsteadOfRestart(
                requestedChannelId = "c1",
                hasManualSource = false,
                activeChannelId = "c1",
                playbackState = PlaybackUiState.Ready("c1"),
                webPlayerClosed = true,
                hasActiveSession = true,
            ),
        )
        assertFalse(
            PlaybackUxPolicy.shouldDismissInsteadOfRestart(
                requestedChannelId = "c2",
                hasManualSource = false,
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

    // ---- Finding 1: Preserve pending terminal fallback across temporary overlays ----

    @Test fun returningToFullscreenFromOverlayResumesPausedTerminalFallbackAndIgnoresStaleOnes() {
        val terminalFailed = PlaybackUiState.Failed("c2", PlaybackErrorKind.AUTHORIZATION, autoRetryInMs = null)
        val cooldownFailed = PlaybackUiState.Failed("c2", PlaybackErrorKind.TEMPORARY_NETWORK, autoRetryInMs = 30_000L)

        // Overlay opened during 1.2s terminal failure delay -> returning to fullscreen resumes fallback
        assertEquals(
            PlaybackUxPolicy.ResumePostStopAction.RUN_PENDING_TERMINAL_FALLBACK,
            PlaybackUxPolicy.decideFullscreenReturnAction(
                pendingFallbackChannelId = "c2",
                activeChannelId = "c2",
                state = terminalFailed,
            ),
        )
        // Overlay opened during 1.2s onBlocked delay (state == Idle) -> returning to fullscreen resumes fallback
        assertEquals(
            PlaybackUxPolicy.ResumePostStopAction.RUN_PENDING_TERMINAL_FALLBACK,
            PlaybackUxPolicy.decideFullscreenReturnAction(
                pendingFallbackChannelId = "c2",
                activeChannelId = "c2",
                state = PlaybackUiState.Idle,
            ),
        )
        // Overlay interrupted failureHubSyncJob on terminal Failed (no pending fallback yet) -> still triggers fallback
        assertEquals(
            PlaybackUxPolicy.ResumePostStopAction.RUN_TERMINAL_FALLBACK_FOR_FAILED,
            PlaybackUxPolicy.decideFullscreenReturnAction(
                pendingFallbackChannelId = null,
                activeChannelId = "c2",
                state = terminalFailed,
            ),
        )
        // Cooldown failure must render cooldown status rather than triggering stale pending fallback
        assertEquals(
            PlaybackUxPolicy.ResumePostStopAction.RENDER_CURRENT_STATE,
            PlaybackUxPolicy.decideFullscreenReturnAction(
                pendingFallbackChannelId = "c2",
                activeChannelId = "c2",
                state = cooldownFailed,
            ),
        )
        // Channel switched or playback recovered -> stale pending fallback is ignored
        assertFalse(
            PlaybackUxPolicy.shouldResumePendingTerminalFallback(
                pendingChannelId = "c2",
                activeChannelId = "c3",
                state = PlaybackUiState.Idle,
            ),
        )
        assertEquals(
            PlaybackUxPolicy.ResumePostStopAction.NONE,
            PlaybackUxPolicy.decideFullscreenReturnAction(
                pendingFallbackChannelId = "c2",
                activeChannelId = "c2",
                state = PlaybackUiState.Ready("c2"),
            ),
        )
    }

    // ---- Finding 2: Refuse self-fallback by channel ID or equivalent identity ----

    @Test fun fallbackResolutionRefusesSelfIdAndEquivalentChannelIdentity() {
        val officialCctv1 = ChannelEntity("official:cctv1", 0, "CCTV1", "CCTV-1 综合", "央视", null, "", "cctv-1")
        val hubCctv1 = ChannelEntity("hub:cctv1", 1, "CCTV1", "CCTV-1", "央视", null, "", "cctv-1")
        val cctv2 = ChannelEntity("hub:cctv2", 2, "CCTV2", "CCTV-2 财经", "央视", null, "", "cctv-2")
        val catalog = listOf(officialCctv1, hubCctv1, cctv2)

        // Distinct channel is allowed
        assertEquals(
            "hub:cctv2",
            PlaybackUxPolicy.resolveOfficialWebFallbackTarget("official:cctv1", officialCctv1, "hub:cctv2", catalog),
        )
        assertEquals(
            cctv2,
            PlaybackUxPolicy.resolveFallbackChannel("hub:cctv2", "official:cctv1", officialCctv1, catalog),
        )
        // Exact same ID is refused
        assertNull(
            PlaybackUxPolicy.resolveOfficialWebFallbackTarget("official:cctv1", officialCctv1, "official:cctv1", catalog),
        )
        assertNull(
            PlaybackUxPolicy.resolveFallbackChannel("official:cctv1", "official:cctv1", officialCctv1, catalog),
        )
        // Different row ID representing the same canonical channel identity is refused
        assertNull(
            PlaybackUxPolicy.resolveOfficialWebFallbackTarget("official:cctv1", officialCctv1, "hub:cctv1", catalog),
        )
        assertNull(
            PlaybackUxPolicy.resolveFallbackChannel("hub:cctv1", "official:cctv1", officialCctv1, catalog),
        )
        assertEquals(
            PlaybackUxPolicy.TerminalFallback.OpenBrowse,
            PlaybackUxPolicy.decideTerminalFallback("official:cctv1", officialCctv1, "hub:cctv1", catalog),
        )
        // Consumed (null) or missing previous channel returns null / OpenBrowse
        assertNull(
            PlaybackUxPolicy.resolveOfficialWebFallbackTarget("official:cctv1", officialCctv1, null, catalog),
        )
        assertNull(
            PlaybackUxPolicy.resolveOfficialWebFallbackTarget("official:cctv1", officialCctv1, "deleted", catalog),
        )
    }

    // ---- Finding 3: Compare attempted routes vs latest catalog on failure ----

    @Test fun failureSyncRetriesWhenCatalogAlreadyHasFresherRoutesEvenOnSkippedOrUnchanged() {
        val route1 = PlaybackRequest("c1", "https://cdn.example/live/1.m3u8?sig=old", hubRoute = "hls", hubUrlKey = "k1")
        val route2 = PlaybackRequest("c1", "https://cdn.example/live/2.m3u8", hubRoute = "hls", hubUrlKey = "k2")
        val route1Refreshed = route1.copy(uri = "https://cdn.example/live/1.m3u8?sig=new")
        val route3 = PlaybackRequest("c1", "https://cdn.example/live/3.m3u8", hubRoute = "hls", hubUrlKey = "k3")
        val route1NewHeader = route1.copy(requestHeaders = mapOf("Referer" to "https://fresh.example/"))
        val route1NewDrm = route1.copy(drm = DrmRequest("e2719d58-a985-b3c9-781a-b030af78d30e", "{\"keys\":[]}"))

        val attempted = PlaybackUxPolicy.routeSnapshots(listOf(route1, route2))

        // Identical lineup + not applied -> no redundant retry
        assertFalse(
            PlaybackUxPolicy.shouldRetryAfterFailureHubSync(
                appliedNewerPayload = false,
                attemptedRoutes = attempted,
                latestRoutes = PlaybackUxPolicy.routeSnapshots(listOf(route1, route2)),
            ),
        )
        // Subset of already-failed routes -> no redundant retry
        assertFalse(
            PlaybackUxPolicy.shouldRetryAfterFailureHubSync(
                appliedNewerPayload = false,
                attemptedRoutes = attempted,
                latestRoutes = PlaybackUxPolicy.routeSnapshots(listOf(route1)),
            ),
        )
        // Empty catalog -> never retry
        assertFalse(
            PlaybackUxPolicy.shouldRetryAfterFailureHubSync(
                appliedNewerPayload = true,
                attemptedRoutes = attempted,
                latestRoutes = emptyList(),
            ),
        )
        // Heartbeat already added route3 (syncOnPlaybackFailed returned Skipped/304) -> retry once!
        assertTrue(
            PlaybackUxPolicy.shouldRetryAfterFailureHubSync(
                appliedNewerPayload = false,
                attemptedRoutes = attempted,
                latestRoutes = PlaybackUxPolicy.routeSnapshots(listOf(route1, route3)),
            ),
        )
        // Heartbeat rotated signed token on route1 -> retry once!
        assertTrue(
            PlaybackUxPolicy.shouldRetryAfterFailureHubSync(
                appliedNewerPayload = false,
                attemptedRoutes = attempted,
                latestRoutes = PlaybackUxPolicy.routeSnapshots(listOf(route1Refreshed, route2)),
            ),
        )
        // Updated headers or DRM key -> retry once!
        assertTrue(
            PlaybackUxPolicy.shouldRetryAfterFailureHubSync(
                appliedNewerPayload = false,
                attemptedRoutes = attempted,
                latestRoutes = PlaybackUxPolicy.routeSnapshots(listOf(route1NewHeader, route2)),
            ),
        )
        assertTrue(
            PlaybackUxPolicy.shouldRetryAfterFailureHubSync(
                appliedNewerPayload = false,
                attemptedRoutes = attempted,
                latestRoutes = PlaybackUxPolicy.routeSnapshots(listOf(route1NewDrm, route2)),
            ),
        )
    }

    // ---- Finding 4: Bind manual source selection to stable route identity ----

    @Test fun manualSourceSelectionResolvesAcrossReorderTokenRotationAndDetectsRemoval() {
        val hubA = PlaybackRequest("c1", "https://secret.example/a?token=old", hubRoute = "hls-ts", hubUrlKey = "key-a")
        val hubB = PlaybackRequest("c1", "https://secret.example/b?token=1", hubRoute = "flv", hubUrlKey = "key-b")
        val custom = PlaybackRequest("c1", "https://custom.example/stream.m3u8", routeSourceKind = RouteSourceKind.M3U)
        val official = PlaybackRequest("c1", "https://www.yangshipin.cn/tv/home#kantv-cctv1")

        val pickedB = ManualSourceSelection.from(hubB)
        // Must never carry raw URLs or tokens in the identity object
        assertFalse(pickedB.toString().contains("secret.example"))
        assertFalse(pickedB.toString().contains("token="))

        // Reordered list where old index 1 now points to hubA: identity still resolves hubB!
        val reordered = listOf(custom, hubA, hubB)
        assertEquals(hubB, pickedB.resolveIn(reordered))

        // Signed URL token rotated for hubA: hubUrlKey + hubRoute resolves the fresh request!
        val pickedA = ManualSourceSelection.from(hubA)
        val rotatedA = hubA.copy(uri = "https://secret.example/a?token=fresh")
        assertEquals(rotatedA, pickedA.resolveIn(listOf(hubB, rotatedA)))

        // Official web route resolves even across equivalent canonical/raw forms
        val pickedOfficial = ManualSourceSelection.from(official)
        val canonicalOfficialUrl = requireNotNull(SupportedWebLivePage.from(official.uri)).url
        assertTrue(official.uri != canonicalOfficialUrl)
        val canonicalOfficial = PlaybackRequest("c1", canonicalOfficialUrl)
        assertEquals(canonicalOfficial, pickedOfficial.resolveIn(listOf(hubA, canonicalOfficial)))

        // Custom M3U source resolves by URI hash + kind
        val pickedCustom = ManualSourceSelection.from(custom)
        assertEquals(custom, pickedCustom.resolveIn(listOf(hubA, custom)))

        // Disappeared route returns null instead of silently selecting another candidate
        assertNull(pickedB.resolveIn(listOf(hubA, custom)))
    }

    // ---- Finding 5: Background catalog updates must not hijack Search/Settings when activeChannelId == null ----

    @Test fun backgroundCatalogUpdatesNeverKickUserOutOfSearchOrSettingsAfterInitialRestore() {
        // First emission with channels -> initial restore runs once
        assertEquals(
            PlaybackUxPolicy.CatalogUpdateAction.INITIAL_RESTORE,
            PlaybackUxPolicy.decideCatalogUpdateAction(
                bootstrapped = false,
                initialRestoreCompleted = false,
                hasChannels = true,
                importing = false,
                catalogPrepared = true,
                hasDevPlaylistUrl = false,
                screenIsFullscreen = true,
                screenIsGroups = false,
                screenIsChannels = false,
            ),
        )
        // First install: user has activeChannelId == null and opened Search -> Hub sync emits channels -> NONE!
        assertEquals(
            PlaybackUxPolicy.CatalogUpdateAction.NONE,
            PlaybackUxPolicy.decideCatalogUpdateAction(
                bootstrapped = true,
                initialRestoreCompleted = true,
                hasChannels = true,
                importing = false,
                catalogPrepared = true,
                hasDevPlaylistUrl = false,
                screenIsFullscreen = false,
                screenIsGroups = false,
                screenIsChannels = false,
            ),
        )
        // First install delayed startup: emission 1 empty -> NONE; emission 2 on FULLSCREEN -> INITIAL_RESTORE
        assertEquals(
            PlaybackUxPolicy.CatalogUpdateAction.NONE,
            PlaybackUxPolicy.decideCatalogUpdateAction(
                bootstrapped = false,
                initialRestoreCompleted = false,
                hasChannels = false,
                importing = false,
                catalogPrepared = false,
                hasDevPlaylistUrl = false,
                screenIsFullscreen = true,
                screenIsGroups = false,
                screenIsChannels = false,
            ),
        )
        assertEquals(
            PlaybackUxPolicy.CatalogUpdateAction.INITIAL_RESTORE,
            PlaybackUxPolicy.decideCatalogUpdateAction(
                bootstrapped = true,
                initialRestoreCompleted = false,
                hasChannels = true,
                importing = false,
                catalogPrepared = true,
                hasDevPlaylistUrl = false,
                screenIsFullscreen = true,
                screenIsGroups = false,
                screenIsChannels = false,
            ),
        )
        // If user already opened Search/Settings before delayed startup finished -> do NOT hijack!
        assertEquals(
            PlaybackUxPolicy.CatalogUpdateAction.NONE,
            PlaybackUxPolicy.decideCatalogUpdateAction(
                bootstrapped = true,
                initialRestoreCompleted = false,
                hasChannels = true,
                importing = false,
                catalogPrepared = true,
                hasDevPlaylistUrl = false,
                screenIsFullscreen = false,
                screenIsGroups = false,
                screenIsChannels = false,
            ),
        )
        // Groups and Channels screens update in place after initial restore
        assertEquals(
            PlaybackUxPolicy.CatalogUpdateAction.UPDATE_GROUPS,
            PlaybackUxPolicy.decideCatalogUpdateAction(
                bootstrapped = true,
                initialRestoreCompleted = true,
                hasChannels = true,
                importing = false,
                catalogPrepared = true,
                hasDevPlaylistUrl = false,
                screenIsFullscreen = false,
                screenIsGroups = true,
                screenIsChannels = false,
            ),
        )
        assertEquals(
            PlaybackUxPolicy.CatalogUpdateAction.UPDATE_CHANNELS,
            PlaybackUxPolicy.decideCatalogUpdateAction(
                bootstrapped = true,
                initialRestoreCompleted = true,
                hasChannels = true,
                importing = false,
                catalogPrepared = true,
                hasDevPlaylistUrl = false,
                screenIsFullscreen = false,
                screenIsGroups = false,
                screenIsChannels = true,
            ),
        )
    }
}
