package com.kantv.app.ui

import com.kantv.app.catalog.ChannelEntity
import com.kantv.app.playback.DrmRequest
import com.kantv.app.playback.PlaybackErrorKind
import com.kantv.app.playback.PlaybackRequest
import com.kantv.app.playback.PlaybackStatusCopy
import com.kantv.app.playback.PlaybackUiState
import com.kantv.app.playback.RouteSourceKind
import com.kantv.app.ui.PlaybackUxPolicy.CatalogUpdateAction
import com.kantv.app.ui.PlaybackUxPolicy.FailureAction
import com.kantv.app.ui.PlaybackUxPolicy.PostFailureHubSyncAction
import com.kantv.app.ui.PlaybackUxPolicy.ResumePostStopAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackUxPolicyTest {
    private val terminal = PlaybackUiState.Failed("c2", PlaybackErrorKind.AUTHORIZATION, autoRetryInMs = null)
    private val cooldown = PlaybackUiState.Failed("c2", PlaybackErrorKind.TEMPORARY_NETWORK, autoRetryInMs = 30_000L)


    // ---- Cold-start first-key swallow fix ----

    @Test fun coldStartThawNeverSwallowsKeyInFullscreenOrWhenCatalogUnchanged() {
        fun consumes(browsing: Boolean = true, pending: Boolean = true, navigation: Boolean = true) =
            PlaybackUxPolicy.shouldConsumeStartupThawKey(browsing, pending, navigation)

        assertFalse(consumes(browsing = false))
        assertFalse(consumes(pending = false))
        assertFalse(consumes(navigation = false))
        assertTrue(consumes())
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
        fun dismiss(state: PlaybackUiState = PlaybackUiState.Ready("c1"), id: String = "c1", manual: Boolean = false) =
            PlaybackUxPolicy.shouldDismissInsteadOfRestart(
                requestedChannelId = id, hasManualSource = manual, activeChannelId = "c1",
                playbackState = state, hasActiveSession = true,
            )

        assertTrue(dismiss())
        assertTrue(dismiss(PlaybackUiState.Loading("c1")))
        assertFalse(dismiss(manual = true))
        assertFalse(dismiss(PlaybackUiState.Failed("c1", PlaybackErrorKind.OFFLINE)))
        assertFalse(dismiss(id = "c2"))
    }

    @Test fun pairedHubNeverAutoImportsDefaultNasM3u() {
        assertFalse(PlaybackUxPolicy.shouldAutoImportDefaultNasM3u(hubConfigured = true))
        assertTrue(PlaybackUxPolicy.shouldAutoImportDefaultNasM3u(hubConfigured = false))
    }

    // ---- Failure Hub sync -> retry once -> terminal fallback ----

    @Test fun failureSyncsHubOnceBeforeFallingBackOrWaiting() {
        fun action(state: PlaybackUiState.Failed, tried: Boolean = false, hub: Boolean = true) =
            PlaybackUxPolicy.decideFailureAction(state, hubConfigured = hub, alreadyTriedHubSyncRetry = tried)

        for (failure in listOf(terminal, cooldown)) {
            assertEquals(FailureAction.SYNC_HUB_FIRST, action(failure))
        }
        assertEquals(FailureAction.TERMINAL_FALLBACK, action(terminal, tried = true))
        assertEquals(FailureAction.WAIT_FOR_AUTO_RETRY, action(cooldown, tried = true))
        assertEquals(FailureAction.TERMINAL_FALLBACK, action(terminal, hub = false))

        fun afterSync(applied: Boolean, retryMs: Long?) =
            PlaybackUxPolicy.decidePostFailureHubSyncAction(appliedNewerPayload = applied, autoRetryInMs = retryMs)

        for (delay in listOf(null, 30_000L)) {
            assertEquals(PostFailureHubSyncAction.RETRY_ONCE, afterSync(true, delay))
        }
        assertEquals(PostFailureHubSyncAction.TERMINAL_FALLBACK, afterSync(false, null))
        assertEquals(PostFailureHubSyncAction.WAIT_FOR_AUTO_RETRY, afterSync(false, 30_000L))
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
        fun resume(state: PlaybackUiState, pending: Boolean = false, fullscreen: Boolean = true) =
            PlaybackUxPolicy.decideResumePostStopAction(fullscreen, pending, state)

        assertEquals(ResumePostStopAction.RUN_PENDING_TERMINAL_FALLBACK, resume(PlaybackUiState.Idle, pending = true))
        assertEquals(ResumePostStopAction.RUN_TERMINAL_FALLBACK_FOR_FAILED, resume(terminal))
        for (state in listOf(cooldown, PlaybackUiState.Loading("c1"), PlaybackUiState.Recovering("c1", 1))) {
            assertEquals(state.toString(), ResumePostStopAction.RENDER_CURRENT_STATE, resume(state))
        }
        assertEquals(ResumePostStopAction.NONE, resume(PlaybackUiState.Ready("c1")))
        assertEquals(ResumePostStopAction.NONE, resume(terminal, pending = true, fullscreen = false))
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
        assertEquals(
            PlaybackUxPolicy.NativeStatusDisplay.Spinner(PlaybackStatusCopy.Line("正在缓冲", "请稍候")),
            PlaybackUxPolicy.nativeStatusDisplay(PlaybackUiState.Buffering("c1"), "CCTV-1", 3L, false),
        )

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
    }

    // ---- Rapid-zap debouncer + 2.5s fullscreen channel OSD ----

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

    @Test fun channelOsdOnlyShowsASingleLineWithOptionalStar() {
        assertEquals("★ CCTV-1", PlaybackUxPolicy.channelOsdContent("CCTV-1", isFavorite = true))
        assertEquals("CCTV-1 综合", PlaybackUxPolicy.channelOsdContent("CCTV-1\n综合", isFavorite = false))
        assertEquals("当前频道", PlaybackUxPolicy.channelOsdContent(" ", isFavorite = false))
    }

    // ---- Finding 1: Preserve pending terminal fallback across temporary overlays ----

    @Test fun returningToFullscreenFromOverlayResumesPausedTerminalFallbackAndIgnoresStaleOnes() {
        fun resume(state: PlaybackUiState, pending: String? = "c2") =
            PlaybackUxPolicy.decideFullscreenReturnAction(pending, "c2", state)

        for (state in listOf(terminal, PlaybackUiState.Idle)) {
            assertEquals(state.toString(), ResumePostStopAction.RUN_PENDING_TERMINAL_FALLBACK, resume(state))
        }
        assertEquals(ResumePostStopAction.RUN_TERMINAL_FALLBACK_FOR_FAILED, resume(terminal, pending = null))
        assertEquals(ResumePostStopAction.RENDER_CURRENT_STATE, resume(cooldown))
        assertFalse(PlaybackUxPolicy.shouldResumePendingTerminalFallback(
            pendingChannelId = "c2", activeChannelId = "c3", state = PlaybackUiState.Idle,
        ))
        assertEquals(ResumePostStopAction.NONE, resume(PlaybackUiState.Ready("c2")))
    }

    // ---- Finding 2: Refuse self-fallback by channel ID or equivalent identity ----

    @Test fun fallbackResolutionRefusesSelfIdAndEquivalentChannelIdentity() {
        val localCctv1 = ChannelEntity("local:cctv1", 0, "CCTV1", "CCTV-1 综合", "央视", null, "", "cctv-1")
        val hubCctv1 = ChannelEntity("hub:cctv1", 1, "CCTV1", "CCTV-1", "央视", null, "", "cctv-1")
        val cctv2 = ChannelEntity("hub:cctv2", 2, "CCTV2", "CCTV-2 财经", "央视", null, "", "cctv-2")
        val catalog = listOf(localCctv1, hubCctv1, cctv2)

        // Distinct channel is allowed
        assertEquals(
            cctv2,
            PlaybackUxPolicy.resolveFallbackChannel("hub:cctv2", "local:cctv1", localCctv1, catalog),
        )
        // Exact same ID is refused
        assertNull(
            PlaybackUxPolicy.resolveFallbackChannel("local:cctv1", "local:cctv1", localCctv1, catalog),
        )
        // Different row ID representing the same canonical channel identity is refused
        assertNull(
            PlaybackUxPolicy.resolveFallbackChannel("hub:cctv1", "local:cctv1", localCctv1, catalog),
        )
        assertEquals(
            PlaybackUxPolicy.TerminalFallback.OpenBrowse,
            PlaybackUxPolicy.decideTerminalFallback("local:cctv1", localCctv1, "hub:cctv1", catalog),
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

        fun retry(vararg routes: PlaybackRequest) = PlaybackUxPolicy.shouldRetryAfterFailureHubSync(
            appliedNewerPayload = false,
            attemptedRoutes = attempted,
            latestRoutes = PlaybackUxPolicy.routeSnapshots(routes.toList()),
        )

        assertFalse(retry(route1, route2))
        assertFalse(retry(route1))
        assertFalse(PlaybackUxPolicy.shouldRetryAfterFailureHubSync(
            appliedNewerPayload = true, attemptedRoutes = attempted, latestRoutes = emptyList(),
        ))
        assertTrue(retry(route1, route3))
        for (changed in listOf(route1Refreshed, route1NewHeader, route1NewDrm)) {
            assertTrue(retry(changed, route2))
        }
    }

    // ---- Finding 4: Bind manual source selection to stable route identity ----

    @Test fun manualSourceSelectionResolvesAcrossReorderTokenRotationAndDetectsRemoval() {
        val hubA = PlaybackRequest("c1", "https://secret.example/a?token=old", hubRoute = "hls-ts", hubUrlKey = "key-a")
        val hubB = PlaybackRequest("c1", "https://secret.example/b?token=1", hubRoute = "flv", hubUrlKey = "key-b")
        val custom = PlaybackRequest("c1", "https://custom.example/stream.m3u8", routeSourceKind = RouteSourceKind.M3U)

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

        // Custom M3U source resolves by URI hash + kind
        val pickedCustom = ManualSourceSelection.from(custom)
        assertEquals(custom, pickedCustom.resolveIn(listOf(hubA, custom)))

        // Disappeared route returns null instead of silently selecting another candidate
        assertNull(pickedB.resolveIn(listOf(hubA, custom)))
    }

    @Test fun firstCatalogEmissionLeavesManagementAloneAndRefreshesAnAlreadyOpenStrip() {
        fun firstEmission(inStrip: Boolean) = PlaybackUxPolicy.decideCatalogUpdateAction(
            bootstrapped = false,
            initialRestoreCompleted = false,
            hasChannels = true,
            importing = false,
            catalogPrepared = true,
            hasDevPlaylistUrl = false,
            screenIsFullscreen = false,
            screenIsChannels = inStrip,
        )
        assertEquals(PlaybackUxPolicy.CatalogUpdateAction.NONE, firstEmission(false))
        assertEquals(PlaybackUxPolicy.CatalogUpdateAction.UPDATE_CHANNELS, firstEmission(true))
    }

    // ---- Finding 5: Background catalog updates must not hijack Settings when activeChannelId == null ----

    @Test fun backgroundCatalogUpdatesNeverKickUserOutOfSettingsAfterInitialRestore() {
        fun update(
            bootstrapped: Boolean = true,
            restored: Boolean = false,
            hasChannels: Boolean = true,
            prepared: Boolean = true,
            fullscreen: Boolean = true,
            inChannels: Boolean = false,
        ) = PlaybackUxPolicy.decideCatalogUpdateAction(
            bootstrapped = bootstrapped, initialRestoreCompleted = restored,
            hasChannels = hasChannels, importing = false, catalogPrepared = prepared,
            hasDevPlaylistUrl = false, screenIsFullscreen = fullscreen, screenIsChannels = inChannels,
        )

        assertEquals(CatalogUpdateAction.INITIAL_RESTORE, update(bootstrapped = false))
        assertEquals(CatalogUpdateAction.NONE, update(restored = true, fullscreen = false))
        // An empty first emission can precede a delayed restore. Settings must stay open.
        assertEquals(CatalogUpdateAction.NONE, update(bootstrapped = false, hasChannels = false, prepared = false))
        assertEquals(CatalogUpdateAction.INITIAL_RESTORE, update())
        assertEquals(CatalogUpdateAction.NONE, update(fullscreen = false))
        assertEquals(CatalogUpdateAction.SHOW_EMPTY_BROWSE, update(bootstrapped = false, hasChannels = false))
        assertEquals(CatalogUpdateAction.UPDATE_CHANNELS, update(restored = true, fullscreen = false, inChannels = true))
    }
}
