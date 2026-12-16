package com.kantv.app

import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.view.setPadding
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.kantv.app.catalog.AppPreferences
import com.kantv.app.catalog.CatalogImportResult
import com.kantv.app.catalog.CatalogRepository
import com.kantv.app.catalog.CatalogStartup
import com.kantv.app.catalog.ChannelEntity
import com.kantv.app.catalog.FeedbackFailReason
import com.kantv.app.catalog.HubConfig
import com.kantv.app.catalog.HubPairingResult
import com.kantv.app.catalog.HubRefreshOutcome
import com.kantv.app.catalog.HubRefreshPolicy
import com.kantv.app.catalog.HubRouteRegistry
import com.kantv.app.catalog.HubTokenUpdate
import com.kantv.app.catalog.HubWiring
import com.kantv.app.catalog.PlaylistAttempt
import com.kantv.app.catalog.PlaylistLoader
import com.kantv.app.ui.ChannelBrowseNav
import com.kantv.app.ui.ChannelBrowsePanel
import com.kantv.app.ui.ChannelZapDebouncer
import com.kantv.app.ui.ManualSourceSelection
import com.kantv.app.ui.PlaybackControlsPanel
import com.kantv.app.ui.PlaybackMenuOverlay
import com.kantv.app.ui.PlaybackUxPolicy
import com.kantv.app.ui.ScreenUi
import com.kantv.app.ui.SettingsOverlayPanel
import com.kantv.app.ui.TvDirectionalKeyGate
import com.kantv.app.ui.channelListRefreshResultText
import com.kantv.app.ui.hubPairingResultText
import com.kantv.app.diagnostics.NativeDiagnosticsSampler
import com.kantv.app.diagnostics.HubFeedbackUploadWorker
import com.kantv.app.diagnostics.PlaybackFeedbackCollector
import com.kantv.app.playback.PlaybackActivityFlag
import com.kantv.app.playback.MainThreadRetryScheduler
import com.kantv.app.playback.Media3PlaybackEngine
import com.kantv.app.playback.hasPlaybackNetwork
import com.kantv.app.playback.AdaptivePlaybackEngine
import com.kantv.app.playback.PictureMode
import com.kantv.app.playback.PlaybackEngineFactory
import com.kantv.app.playback.PlaybackKernel
import com.kantv.app.playback.PlaybackCoordinator
import com.kantv.app.playback.PlaybackRequest
import com.kantv.app.playback.PlaybackStatusCopy
import com.kantv.app.playback.RouteSourceKind
import com.kantv.app.playback.RouteSelectionToken
import com.kantv.app.playback.RouteSession
import com.kantv.app.playback.PlaybackDiagnostics
import com.kantv.app.playback.PlaybackErrorKind
import com.kantv.app.playback.PlaybackTrackKind
import com.kantv.app.playback.PlaybackUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

internal sealed interface CatalogSourceSelectionResult {
    data class Selected(
        val session: RouteSession,
        val attemptedRequests: List<PlaybackRequest>,
    ) : CatalogSourceSelectionResult
    data object NoSources : CatalogSourceSelectionResult
    data object ManualSourceUnavailable : CatalogSourceSelectionResult
    data object StaleSelection : CatalogSourceSelectionResult
}

/** 选源菜单打开后目录可能已更新：按线路稳定身份解析，失效时由宿主刷新菜单而非静默切到其他线路。 */
internal fun PlaybackCoordinator.selectCatalogSource(
    selection: RouteSelectionToken,
    requests: List<PlaybackRequest>,
    manualSource: ManualSourceSelection?,
): CatalogSourceSelectionResult {
    if (!isSelectionPending(selection)) return CatalogSourceSelectionResult.StaleSelection
    if (manualSource == null) {
        if (requests.isEmpty()) return CatalogSourceSelectionResult.NoSources
        val session = selectRequests(selection, requests) ?: return CatalogSourceSelectionResult.StaleSelection
        return CatalogSourceSelectionResult.Selected(session, requests)
    }
    val matched = manualSource.resolveIn(requests) ?: return CatalogSourceSelectionResult.ManualSourceUnavailable
    val session = selectManualSource(selection, matched) ?: return CatalogSourceSelectionResult.StaleSelection
    return CatalogSourceSelectionResult.Selected(session, listOf(matched))
}

private fun failReasonFor(kind: PlaybackErrorKind): FeedbackFailReason = when (kind) {
    PlaybackErrorKind.UNSUPPORTED_FORMAT, PlaybackErrorKind.DECODER -> FeedbackFailReason.DECODE_ERROR
    PlaybackErrorKind.AUTHORIZATION -> FeedbackFailReason.HTTP_403
    PlaybackErrorKind.OFFLINE, PlaybackErrorKind.TEMPORARY_NETWORK -> FeedbackFailReason.NETWORK
    PlaybackErrorKind.BEHIND_LIVE_WINDOW -> FeedbackFailReason.TIMEOUT
    PlaybackErrorKind.UNKNOWN -> FeedbackFailReason.UNKNOWN
}

internal suspend fun Flow<List<ChannelEntity>>.collectChannelUpdates(
    refreshRecentsAndFavoritesCache: suspend () -> Unit,
    render: suspend (List<ChannelEntity>) -> Unit,
) = collectLatest { rows ->
    val ordered = withContext(Dispatchers.Default) { com.kantv.app.catalog.ChannelDirectory.ordered(rows) }
    refreshRecentsAndFavoritesCache()
    render(ordered)
}

// 只有已启动且仍活动的原生会话可以发起回流。空列表和退役地址不会生成会话。
internal fun PlaybackCoordinator.startedFeedbackRequest(session: RouteSession): PlaybackRequest? =
    activeRequest()?.takeIf { acceptsNativeDiagnostics(session.sessionId) }

private inline fun <T> runCatchingUnlessCancelled(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Result.failure(failure)
}

internal suspend fun <T> importResultIfAlive(
    alive: () -> Boolean,
    load: suspend () -> T,
): Result<T>? = runCatchingUnlessCancelled { withContext(Dispatchers.IO) { load() } }.takeIf { alive() }

internal fun PlaybackFeedbackCollector.recordNativeFailure(kind: PlaybackErrorKind) {
    onStallEnded()
    onWatchingStopped()
    onFailure(failReasonFor(kind))
}

@androidx.annotation.OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {
    private data class PendingPlay(
        val selection: RouteSelectionToken,
        val channel: ChannelEntity,
        val manualSource: ManualSourceSelection?,
    )

    private var activityStarted = false
    private var lifecycleEpoch = 0L
    private var pendingPlayOnStart: PendingPlay? = null
    private val nativePlaybackOwner = "native_playback_" + System.identityHashCode(this)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var root: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var status: TextView
    private lateinit var statusContainer: FrameLayout
    private lateinit var statusView: PlaybackStatusView
    private lateinit var channelOsdCard: TextView
    private lateinit var repository: CatalogRepository
    private lateinit var preferences: AppPreferences
    private lateinit var coordinator: PlaybackCoordinator
    private val ui by lazy { ScreenUi(this) }
    private lateinit var browsePanel: ChannelBrowsePanel
    private lateinit var controlsPanel: PlaybackControlsPanel
    private lateinit var settingsPanel: SettingsOverlayPanel
    private val diagnostics = PlaybackDiagnostics(elapsedRealtimeMs = SystemClock::elapsedRealtime)
    // 原生播放诊断采样簇整体在 diagnostics/NativeDiagnosticsSampler（只采集/上报，不参与播放决策）；
    // 宿主事实（播放状态、屏幕/菜单、抓帧目标、提示渲染）经构造参数注入，这里只持有并委托。
    // Fixed for this Activity instance; a new test launch is required to change the control.
    private var debugDisablePixelCopy = false
    private val nativeDiagnostics by lazy {
        NativeDiagnosticsSampler(
            context = this,
            diagnostics = diagnostics,
            coordinator = { coordinator },
            hubRoutes = { hubRoutes },
            playbackUiState = { currentPlaybackState },
            isFullscreen = { screen == Screen.FULLSCREEN },
            isSourceMenuShowing = { screen == Screen.CONTROLS },
            firstChannelOpening = { firstChannelOpening },
            isFinishing = { isFinishing },
            pictureCopyTargets = { listOfNotNull(playerView.videoSurfaceView, window) },
            showStatus = ::showStatus,
            renderPlaybackUiState = ::renderPlaybackState,
            showFullscreen = ::showFullscreen,
            debugDisablePixelCopy = debugDisablePixelCopy,
        )
    }

    private data class PendingTerminalFallback(
        val channelId: String,
        val reasonMessage: String?,
    )

    private var channels: List<ChannelEntity> = emptyList()
    private var recentChannelIds: List<String> = emptyList()
    private var favoriteChannelIds: List<String> = emptyList()
    private var activeChannelId: String? = null
    private var activeChannel: ChannelEntity? = null
    private var playAttemptId = 0L
    private var currentAttemptRouteSnapshots: List<PlaybackUxPolicy.PlaybackRouteSnapshot> = emptyList()
    private var osdShownForPlayAttemptId = -1L
    private var hadRecoveryThisSession = false
    private var failureHubSyncAttemptedForSession = false
    private var syncingHubAfterFailure = false
    private var failureHubSyncJob: Job? = null
    private var terminalFallbackJob: Job? = null
    private var pendingTerminalFallback: PendingTerminalFallback? = null
    private var foregroundHubSyncJob: Job? = null
    private var hubChangeInProgress = false
    private var disconnectingHub = false
    private var viewingWrite: Job? = null
    private val openingHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var openingChannelId: String? = null
    private var openingStartedMs = 0L
    private val openingTick = object : Runnable {
        override fun run() {
            val state = currentPlaybackState
            if (state !is PlaybackUiState.Loading && state !is PlaybackUiState.Recovering) return
            if (screen == Screen.FULLSCREEN) renderNativeStatus(state)
            openingHandler.postDelayed(this, 1_000)
        }
    }
    private val osdHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val hideChannelOsdRunnable = Runnable { hideChannelOsd() }
    private val hideStatusRunnable = Runnable { if (::status.isInitialized) status.visibility = View.GONE }
    private val zapDebouncer = ChannelZapDebouncer()
    private val commitZapRunnable = Runnable { commitPendingZap() }
    private var updateCheckRunnable: Runnable? = null
    private var currentPlaybackState: PlaybackUiState = PlaybackUiState.Idle
    /**
     * 上一个正在看的频道（换台时记录）。播放宿主自动恢复全部失败时回退到它，
     * 避免把用户留在黑屏上——这是"不打断观看"的最低保障。
     */
    private var previousChannelIdForFallback: String? = null
    private var bootstrapped = false
    /** 仅在冷启动首次恢复频道/落点时执行一次，后续后台目录更新不得抢占设置/浏览焦点。 */
    private var initialRestoreCompleted = false
    /** 目录准备已完成（后台协程跑完 prepareCatalogStartup）；空列表提示以此为门。 */
    private val catalogStartup = CatalogStartup()
    /**
     * 启动期列表渲染冻结（无感启动，2026-09-20）：onCreate 起冻结，用户第一次按键时解冻。
     * 冻结期间频道数据照常更新（供播放候选），但列表屏幕不跟着重排；仅当冻结期间确实有目录更新
     * 且处于浏览列表页时，首键才触发解冻重绘。
     */
    private var listRenderFrozen = true
    private var listRenderDirty = false
    private var updateCheckScheduled = false
    private val openedChannels by lazy { getSharedPreferences("opened_channels", MODE_PRIVATE) }
    private var firstChannelOpening = false
    private var channelAvailabilityJob: Job? = null
    private var screen = Screen.FULLSCREEN
    private var importing = false
    private var defaultPlaylistMode: String? = null
    /** 枢纽订阅状态与线路视图（进程内共享，只读本地已持久化的服务端数据）。 */
    private lateinit var hubStore: com.kantv.app.catalog.HubSubscriptionStore
    private lateinit var hubRoutes: HubRouteRegistry
    private val feedbackCollector = PlaybackFeedbackCollector()
    /** 当前回流附着对应的线路摘要；换线时用于判断是否需要切分记录。 */
    private var activeFeedbackUrlKey: String? = null
    private var activeFeedbackEndpoint: String? = null
    /** 播放中刷新后备候选的节流闸门，见 [refreshPlaybackCandidates]。 */
    private val candidateRefreshThrottle = com.kantv.app.playback.CandidateRefreshThrottle()

    private var currentKernel: PlaybackKernel = PlaybackKernel.MEDIA3
    private val directionalKeyGate = TvDirectionalKeyGate()
    private var menu: PlaybackMenuOverlay? = null

    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(::importFromFile)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.DEBUG) {
            debugDisablePixelCopy = intent.getBooleanExtra("debug_disable_pixel_copy", false)
            runCatching {
                android.util.Log.d(
                    "KanTvGlControl",
                    "flags pixelCopyOff=${if (debugDisablePixelCopy) 1 else 0}" +
                        " hwuiWindowFlag=${if (window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED != 0) 1 else 0}",
                )
            }
        }
        buildRoot()
        hideSystemUi()
        browsePanel = ChannelBrowsePanel(this, root, ui, browseHost)
        controlsPanel = PlaybackControlsPanel(this, root, ui, scope, controlsHost)
        settingsPanel = SettingsOverlayPanel(this, root, ui, settingsHost)
        val localRouteHealth = HubWiring.localRouteHealth(this)
        repository = HubWiring.repository(this)
        hubStore = HubWiring.store(this)
        hubRoutes = HubWiring.routeRegistry(this)
        preferences = AppPreferences(this)
        if (BuildConfig.KANTV_DIAGNOSTICS) {
            com.kantv.app.diagnostics.DiagnosticUploadConfig.initializeBundledDefaults(this)
            nativeDiagnostics.prepare()
            com.kantv.app.diagnostics.DiagnosticUploadConfig.schedule(this)
        }
        scope.launch {
            repository.observeSubscriptions().collectLatest(settingsPanel::updateSubscriptions)
        }
        scope.launch { ensureDefaultNasSubscription() }
        coordinator = PlaybackCoordinator(
            engineFactory = PlaybackEngineFactory {
                AdaptivePlaybackEngine(
                    media3Factory = PlaybackEngineFactory {
                        Media3PlaybackEngine(this, playerView)
                    },
                    onKernelChanged = ::showPlaybackKernel,
                )
            },
            scheduler = MainThreadRetryScheduler(),
            diagnostics = diagnostics,
            elapsedRealtimeMs = SystemClock::elapsedRealtime,
            onDiagnostic = ::recordNativeDiagnosticFact,
            onStateChanged = ::handlePlaybackStateChanged,
            onTracksChanged = controlsPanel::refreshTrackChoices,
            // Detailed counters are sampled by nativeDiagnosticTick every 3 seconds. Candidate
            // state transitions still reach recordNativeDiagnosticFact immediately; sampling on
            // every Media3 technical callback would turn high-rate audio/video telemetry into
            // continuous disk churn in the ordinary package.
            onFirstFrame = { channelId ->
                openedChannels.edit { putBoolean(channelId, true) }
                feedbackCollector.onFirstFrame()
                rememberPlayedChannel(channelId)
                if (!updateCheckScheduled) {
                    updateCheckScheduled = true
                    // 出画约 2 秒后做一次轻量更新检查（不打断播放）。
                    updateCheckRunnable = Runnable {
                        if (!isFinishing && !isDestroyed) com.kantv.app.update.LanUpdateManager.checkForUpdate(this)
                    }.also { playerView.postDelayed(it, PlaybackUxPolicy.UPDATE_CHECK_DELAY_MS) }
                }
            },
            // 画面每推进一帧都会回调：回流据此统计推进事件数与冻结段（段长按"画面恢复推进"计）。
            onPictureProgress = { feedbackCollector.onPictureProgress() },
            // 每次被计入的缓冲区间结束都会回调：回流据此识别"反复短缓冲"（不产生恢复动作，
            // 因此 stalls 与冻结段都看不到），让这种观看不再被报成 ok。
            // 同一入口兼作候选刷新：自愈成功的短缓冲永远不进 Recovering，刷新若只挂在恢复
            // 状态上，开播那一刻的阵容就会锁死整场，换源（switchToNextSource）学不到枢纽
            // 后来上新的线路。事件先按会话身份过滤再进这里、暂停时回调直接 return，
            // 所以它只可能来自"未暂停的 Native 会话"；节流统一在刷新入口内处理。
            onRebufferCounted = { durationMs ->
                feedbackCollector.onRebufferCounted(durationMs)
                refreshPlaybackCandidates()
            },
            // 同一会话自动换源时结算上一条线路，切到非 Hub 来源后停止归因。
            onActiveSourceChanged = { request ->
                playerView.setKeepContentOnPlayerReset(false)
                if (request.hubUrlKey != activeFeedbackUrlKey) {
                    finishHubFeedback()
                    activeChannel?.let { beginHubFeedback(it, request) }
                }
            },
            onPlaybackStable = localRouteHealth::recordStable,
            isNetworkAvailable = { hasPlaybackNetwork() },
            onSourceAttemptFailed = { request, _ -> localRouteHealth.recordFailure(request) },
            onNativeSourceFailed = { request, kind ->
                if (request.hubUrlKey != null && request.hubUrlKey == activeFeedbackUrlKey) {
                    feedbackCollector.recordNativeFailure(kind)
                    finishHubFeedback()
                }
            },
        )

        coordinator.setPictureMode(PictureMode.FILL)
        // 首次恢复和前台同步都须等待旧目录清理和升级检查完成。
        scope.launch {
            catalogStartup.prepareUntilReady(::prepareCatalogStartup) {
                showStatus("正在准备频道…\n首次启动需要一点时间，会自动重试。")
            }
        }
        scope.launch {
            catalogStartup.awaitPreparation()
            repository.observeChannels().collectChannelUpdates(::refreshRecentsAndFavoritesCache) { newChannels ->
                if (isFinishing || isDestroyed) return@collectChannelUpdates
                channels = newChannels
                settingsPanel.refreshChannelListSummary()
                val action = PlaybackUxPolicy.decideCatalogUpdateAction(
                    bootstrapped = bootstrapped,
                    initialRestoreCompleted = initialRestoreCompleted,
                    hasChannels = channels.isNotEmpty(),
                    importing = importing,
                    catalogPrepared = catalogStartup.prepared,
                    hasDevPlaylistUrl = BuildConfig.DEV_PLAYLIST_URL.isNotBlank(),
                    screenIsFullscreen = screen == Screen.FULLSCREEN,
                    screenIsChannels = screen == Screen.CHANNELS,
                )
                bootstrapped = true
                when (action) {
                    PlaybackUxPolicy.CatalogUpdateAction.INITIAL_RESTORE -> {
                        initialRestoreCompleted = true
                        restoreLastChannel()
                    }
                    PlaybackUxPolicy.CatalogUpdateAction.IMPORT_DEV_PLAYLIST -> {
                        importFromUrl(BuildConfig.DEV_PLAYLIST_URL)
                    }
                    PlaybackUxPolicy.CatalogUpdateAction.SHOW_EMPTY_BROWSE -> showCurrentChannelList()
                    PlaybackUxPolicy.CatalogUpdateAction.UPDATE_CHANNELS -> {
                        if (browsePanel.isShowingEmptyWelcome) {
                            listRenderFrozen = false
                            listRenderDirty = false
                            browsePanel.updateChannelsInPlace()
                        } else if (listRenderFrozen) {
                            listRenderDirty = true
                        } else {
                            browsePanel.updateChannelsInPlace()
                        }
                    }
                    PlaybackUxPolicy.CatalogUpdateAction.NONE -> Unit
                }
            }
        }
    }

    override fun onDestroy() {
        cancelChannelWait()
        pendingPlayOnStart = null
        cancelPendingZap()
        cancelFailureOrchestration(clearPendingFallback = true)
        foregroundHubSyncJob?.cancel()
        foregroundHubSyncJob = null
        openingHandler.removeCallbacks(openingTick)
        osdHandler.removeCallbacks(hideChannelOsdRunnable)
        osdHandler.removeCallbacks(hideStatusRunnable)
        if (::playerView.isInitialized) {
            updateCheckRunnable?.let(playerView::removeCallbacks)
        }
        updateCheckRunnable = null
        if (::statusView.isInitialized) statusView.hide()
        if (::browsePanel.isInitialized) browsePanel.onHidden()
        if (::controlsPanel.isInitialized) controlsPanel.onHidden()
        stopNativeDiagnostics(com.kantv.app.diagnostics.DiagnosticEntryKind.STOP)
        if (BuildConfig.KANTV_DIAGNOSTICS) {
            nativeDiagnostics.close()
            nativeDiagnostics.shutdown()
        }
        PlaybackActivityFlag.release(nativePlaybackOwner)
        coordinator.release()
        scope.cancel()
        super.onDestroy()
    }

    override fun onStop() {
        cancelChannelWait()
        activityStarted = false
        lifecycleEpoch++
        directionalKeyGate.reset()
        controlsPanel.cancelPending()
        cancelPendingZap()
        cancelFailureOrchestration(clearPendingFallback = false)
        foregroundHubSyncJob?.cancel()
        foregroundHubSyncJob = null
        openingHandler.removeCallbacks(openingTick)
        osdHandler.removeCallbacks(hideChannelOsdRunnable)
        osdHandler.removeCallbacks(hideStatusRunnable)
        if (::statusView.isInitialized) statusView.hide()
        hideChannelOsd()
        if (BuildConfig.KANTV_DIAGNOSTICS) nativeDiagnostics.onAppBackgrounded()
        if (::coordinator.isInitialized) coordinator.pause()
        // 切后台/熄屏时释放播放占用标志，避免后台或下次前台恢复时被旧占用锁死。
        PlaybackActivityFlag.release(nativePlaybackOwner)
        // 熄屏/切后台：冻结累计到此为止（暂停时长绝不算成冻结）。
        feedbackCollector.onWatchingStopped()
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        activityStarted = true
        if (screen == Screen.CONTROLS) controlsPanel.loadRoutes()
        val epoch = ++lifecycleEpoch
        com.kantv.app.update.LanUpdateManager.scheduleForegroundAutoUpdate(this)
        if (BuildConfig.KANTV_DIAGNOSTICS) nativeDiagnostics.onAppForegrounded()

        val resumeToken = if (::coordinator.isInitialized) coordinator.currentSelectionToken() else null
        scope.launch {
            catalogStartup.awaitPreparation()
            if (!activityStarted || isFinishing || isDestroyed || epoch != lifecycleEpoch) return@launch
            scope.launch {
                com.kantv.app.catalog.PlaylistRefreshScheduler.ensureScheduled(this@MainActivity)
            }
            runCatchingUnlessCancelled {
                HubWiring.applyDeferredIfAny(
                    context = this@MainActivity,
                    repository = repository,
                    playbackActive = PlaybackActivityFlag::isActive,
                )
            }
            if (!activityStarted || isFinishing || isDestroyed || epoch != lifecycleEpoch) return@launch
            val pending = pendingPlayOnStart
            pendingPlayOnStart = null
            if (pending != null && coordinator.isSelectionPending(pending.selection)) {
                playWhenChannelAvailable(pending.channel.id, pending.manualSource)
            } else {
                val sameSession = ::coordinator.isInitialized &&
                    resumeToken != null &&
                    coordinator.currentSelectionToken().sameSelection(resumeToken)
                if (sameSession) {
                    if (PlaybackUxPolicy.shouldReacquireNativePlaybackOnResume(
                            state = currentPlaybackState,
                            hasActiveNativeRequest = coordinator.activeRequest() != null,
                        )
                    ) {
                        PlaybackActivityFlag.acquire(nativePlaybackOwner)
                    }
                    coordinator.resume()
                }
                val pendingFallback = pendingTerminalFallback
                val validPendingFallback = pendingFallback?.takeIf {
                    PlaybackUxPolicy.shouldResumePendingTerminalFallback(
                        pendingChannelId = it.channelId,
                        activeChannelId = activeChannelId,
                        state = currentPlaybackState,
                    )
                }
                if (pendingFallback != null && validPendingFallback == null) {
                    pendingTerminalFallback = null
                }
                when (
                    PlaybackUxPolicy.decideResumePostStopAction(
                        isFullscreen = screen == Screen.FULLSCREEN,
                        hasPendingTerminalFallback = validPendingFallback != null,
                        state = currentPlaybackState,
                    )
                ) {
                    PlaybackUxPolicy.ResumePostStopAction.RUN_PENDING_TERMINAL_FALLBACK -> {
                        pendingTerminalFallback = null
                        if (validPendingFallback != null) {
                            handleTerminalPlaybackFailure(validPendingFallback.channelId, validPendingFallback.reasonMessage)
                        }
                    }
                    PlaybackUxPolicy.ResumePostStopAction.RUN_TERMINAL_FALLBACK_FOR_FAILED -> {
                        val failed = currentPlaybackState as? PlaybackUiState.Failed
                        if (failed != null) handleTerminalPlaybackFailure(failed.channelId)
                    }
                    PlaybackUxPolicy.ResumePostStopAction.RENDER_CURRENT_STATE -> {
                        renderPlaybackState(currentPlaybackState)
                    }
                    PlaybackUxPolicy.ResumePostStopAction.NONE -> Unit
                }
            }
            // 回到前台继续累计"用户在看"的时长（无活跃附着时收集器内部直接忽略）。
            feedbackCollector.onWatchingStarted()
            openingHandler.removeCallbacks(openingTick)
            if (currentPlaybackState is PlaybackUiState.Loading || currentPlaybackState is PlaybackUiState.Recovering) {
                openingHandler.post(openingTick)
            }
            startForegroundHubHeartbeat()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val key = event.keyCode
        if (event.action == KeyEvent.ACTION_UP) directionalKeyGate.release(key)
        if (key == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) showMainMenu()
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) {
            if (key == KeyEvent.KEYCODE_BACK) return true
            return super.dispatchKeyEvent(event)
        }
        // 启动期列表冻结：用户第一次按键即解冻；绝不吞掉全屏首键或无待刷新目录变化时的按键。
        if (listRenderFrozen) {
            listRenderFrozen = false
            val hadPendingUpdate = listRenderDirty
            listRenderDirty = false
            val isBrowseList = screen == Screen.CHANNELS && !browsePanel.isShowingEmptyWelcome
            if (isBrowseList && hadPendingUpdate) {
                window.decorView.post {
                    if (screen == Screen.CHANNELS) browsePanel.updateChannelsInPlace()
                }
            }
            val isNavKey = event.keyCode in setOf(
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            )
            if (PlaybackUxPolicy.shouldConsumeStartupThawKey(isBrowseList, hadPendingUpdate, isNavKey)) {
                return true
            }
        }
        if ((key == KeyEvent.KEYCODE_BACK || ChannelBrowseNav.isConfirmKey(key)) && event.repeatCount > 0) return true
        if (directionalKeyGate.effectiveRepeat(key, event.repeatCount) == null) return true
        if (screen == Screen.FULLSCREEN) {
            when (ChannelBrowseNav.fullscreenAction(key)) {
                ChannelBrowseNav.Action.PREVIOUS -> scheduleRelativeChannelZap(-1)
                ChannelBrowseNav.Action.NEXT -> scheduleRelativeChannelZap(1)
                ChannelBrowseNav.Action.CHANNELS -> showCurrentChannelList()
                ChannelBrowseNav.Action.CONTROLS -> showControls()
                ChannelBrowseNav.Action.MENU -> showMainMenu()
                null -> return super.dispatchKeyEvent(event)
            }
            return true
        }
        if (key == KeyEvent.KEYCODE_BACK) return handleBack()
        if (screen == Screen.CHANNELS && browsePanel.handleKey(key)) return true
        if (screen == Screen.CONTROLS && controlsPanel.handleKey(key)) return true
        if (screen == Screen.MENU && menu?.handleKey(key) == true) return true
        return super.dispatchKeyEvent(event)
    }

    private fun showMainMenu() {
        clearOverlay()
        screen = Screen.MENU
        menu = PlaybackMenuOverlay(
            this, root, ui,
            manage = { settingsPanel.showSettings() },
            exit = ::finish,
            dismiss = ::showFullscreen,
        ).also { it.show() }
    }

    private fun handleBack(): Boolean {
        when (screen) {
            Screen.CHANNELS, Screen.CONTROLS, Screen.MENU -> showFullscreen()
            Screen.SETTINGS -> if (activeChannelId == null) {
                showCurrentChannelList()
            } else {
                showFullscreen()
            }
            Screen.SUBSCRIPTIONS, Screen.HUB -> settingsPanel.showSettings()
            Screen.UPDATE -> settingsPanel.showSettings()
            Screen.ADVANCED -> settingsPanel.showSettings()
            Screen.FULLSCREEN -> showMainMenu()
        }
        return true
    }

    private fun buildRoot() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); keepScreenOn = true }
        playerView = if (isEmulator()) {
            layoutInflater.inflate(R.layout.player_view_texture, root, false) as PlayerView
        } else {
            PlayerView(this)
        }.apply {
            useController = false
            setKeepContentOnPlayerReset(false)
            setShutterBackgroundColor(Color.BLACK)
            setBackgroundColor(Color.BLACK)
            isFocusable = false
            isFocusableInTouchMode = false
        }
        status = TextView(this).apply {
            setTextColor(ui.textColor)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(ui.dp(22), ui.dp(10), ui.dp(22), ui.dp(10))
            background = ui.capsule()
            visibility = View.GONE
            isFocusable = false
        }
        statusContainer = FrameLayout(this).apply {
            isFocusable = false
            isFocusableInTouchMode = false
        }
        statusView = PlaybackStatusView(this).also { it.attachTo(statusContainer) }
        root.addView(playerView, match())
        root.addView(statusContainer, match())
        channelOsdCard = ui.channelOsdCard(root)
        root.addView(
            status,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { setMargins(ui.dp(28), 0, ui.dp(28), ui.dp(28)) },
        )
        setContentView(root)
    }

    private fun showPlaybackKernel(kernel: PlaybackKernel) {
        currentKernel = kernel
        playerView.visibility = View.VISIBLE
    }

    /**
     * 播放状态变化的统一入口：
     * 1. 维护跨线程的「正在播放」标志；
     * 2. 驱动枢纽回流采集（首帧 / 停帧 / 失败）；
     * 3. 失败后触发一次进程内枢纽快速同步，有新订阅时自动重试一次，彻底失败时优雅回退。
     */
    private fun handlePlaybackStateChanged(state: PlaybackUiState) {
        // Only bridge a normal channel change. Stop, failure and recovery restore the shutter.
        if (state !is PlaybackUiState.Loading) playerView.setKeepContentOnPlayerReset(false)
        when (state) {
            is PlaybackUiState.Loading -> {
                pendingTerminalFallback = null
                syncingHubAfterFailure = false
                PlaybackActivityFlag.acquire(nativePlaybackOwner)
                feedbackCollector.onStallEnded()
                feedbackCollector.onWatchingStarted()
            }
            is PlaybackUiState.Recovering -> {
                pendingTerminalFallback = null
                hadRecoveryThisSession = true
                syncingHubAfterFailure = false
                PlaybackActivityFlag.acquire(nativePlaybackOwner)
                // 既有帧进度门 / 停帧检测驱动的恢复动作，等价于一次停帧。
                feedbackCollector.onStallStarted()
                feedbackCollector.onWatchingStarted()
                // 自愈期间刷新后备候选（B1）：不打断当前播放，让下一次切线/重载用上最新阵容。
                refreshPlaybackCandidates()
            }
            is PlaybackUiState.Failed -> {
                PlaybackActivityFlag.release(nativePlaybackOwner)
                feedbackCollector.recordNativeFailure(state.kind)
                finishHubFeedback()
                when (
                    PlaybackUxPolicy.decideFailureAction(
                        state = state,
                        hubConfigured = HubWiring.isHubConfigured(this),
                        alreadyTriedHubSyncRetry = failureHubSyncAttemptedForSession,
                    )
                ) {
                    PlaybackUxPolicy.FailureAction.SYNC_HUB_FIRST -> {
                        // syncOnPlaybackFailed -> refresh 内部会在同一 store.mutate 锁里消费 pendingPayload，
                        // 这里不再并发调用 applyDeferredHubSubscription，避免竞态吞掉单次自动重试。
                        failureHubSyncAttemptedForSession = true
                        syncingHubAfterFailure = true
                        renderPlaybackState(state)
                        triggerFailureHubSyncAndRetryOrFallback(state)
                        return
                    }
                    PlaybackUxPolicy.FailureAction.TERMINAL_FALLBACK -> {
                        applyDeferredHubSubscription()
                        syncingHubAfterFailure = false
                        renderPlaybackState(state)
                        handleTerminalPlaybackFailure(state.channelId)
                        return
                    }
                    PlaybackUxPolicy.FailureAction.WAIT_FOR_AUTO_RETRY -> {
                        applyDeferredHubSubscription()
                        syncingHubAfterFailure = false
                    }
                }
            }
            is PlaybackUiState.Idle -> {
                syncingHubAfterFailure = false
                PlaybackActivityFlag.release(nativePlaybackOwner)
                feedbackCollector.onWatchingStopped()
                finishHubFeedback()
                applyDeferredHubSubscription()
            }
            is PlaybackUiState.Ready -> {
                pendingTerminalFallback = null
                syncingHubAfterFailure = false
                PlaybackActivityFlag.acquire(nativePlaybackOwner)
                feedbackCollector.onStallEnded()
                feedbackCollector.onWatchingStarted()
            }
            is PlaybackUiState.Buffering -> {
                pendingTerminalFallback = null
                syncingHubAfterFailure = false
                PlaybackActivityFlag.acquire(nativePlaybackOwner)
                feedbackCollector.onStallEnded()
                feedbackCollector.onWatchingStarted()
            }
        }
        renderPlaybackState(state)
    }

    /** 补应用旧版残留或后台拉取到的待应用订阅（复用 HubWiring 唯一装配点）。 */
    private fun applyDeferredHubSubscription() {
        scope.launch {
            catalogStartup.awaitPreparation()
            runCatchingUnlessCancelled {
                HubWiring.applyDeferredIfAny(
                    context = this@MainActivity,
                    repository = repository,
                    playbackActive = PlaybackActivityFlag::isActive,
                )
            }
        }
    }

    private suspend fun syncForegroundHubIfDue(minIntervalMs: Long) {
        catalogStartup.awaitPreparation()
        runCatchingUnlessCancelled {
            HubWiring.syncIfDue(
                context = this,
                minIntervalMs = minIntervalMs,
                repository = repository,
                playbackActive = PlaybackActivityFlag::isActive,
            )
        }
    }

    /** 前台周期轻量同步：onStart 20s 防抖触发一次，之后每 5 分钟条件拉取（304 零重建）。 */
    private fun startForegroundHubHeartbeat() {
        foregroundHubSyncJob?.cancel()
        if (!HubWiring.isHubConfigured(this)) return
        foregroundHubSyncJob = scope.launch {
            syncForegroundHubIfDue(HubRefreshPolicy.FOREGROUND_RESUME_MIN_INTERVAL_MS)
            while (activityStarted && !isFinishing && !isDestroyed) {
                delay(HubRefreshPolicy.DEFAULT_FOREGROUND_INTERVAL_MS)
                if (!activityStarted || isFinishing || isDestroyed) break
                syncForegroundHubIfDue(HubRefreshPolicy.DEFAULT_FOREGROUND_INTERVAL_MS)
            }
        }
    }

    /** 打开频道条时按 60s 防抖触发一次轻量同步。 */
    private fun triggerBrowseHubSync() {
        if (!HubWiring.isHubConfigured(this)) return
        scope.launch { syncForegroundHubIfDue(HubRefreshPolicy.BROWSE_SYNC_MIN_INTERVAL_MS) }
    }

    private fun cancelFailureOrchestration(clearPendingFallback: Boolean) {
        failureHubSyncJob?.cancel()
        failureHubSyncJob = null
        terminalFallbackJob?.cancel()
        terminalFallbackJob = null
        syncingHubAfterFailure = false
        if (clearPendingFallback) pendingTerminalFallback = null
    }

    /** 播放失败后立刻向枢纽做一次条件同步；命中新订阅或目录已有更新线路则自动重试一次，否则按终态回退或等待冷却。 */
    private fun triggerFailureHubSyncAndRetryOrFallback(state: PlaybackUiState.Failed) {
        val attempt = playAttemptId
        val failedChannelId = state.channelId
        val attemptedRoutes = currentAttemptRouteSnapshots
        failureHubSyncJob?.cancel()
        failureHubSyncJob = scope.launch {
            try {
                val shouldRetryWithFresherRoutes = withContext(Dispatchers.IO) {
                    runCatchingUnlessCancelled {
                        val before = hubStore.state()
                        val outcome = HubWiring.syncOnPlaybackFailed(
                            context = this@MainActivity,
                            repository = repository,
                            playbackActive = PlaybackActivityFlag::isActive,
                        )
                        val after = hubStore.state()
                        val appliedNewerPayload = outcome is HubRefreshOutcome.Applied && (
                            after.appliedPayload != before.appliedPayload ||
                                (after.lastAppliedEtag != null && after.lastAppliedEtag != before.lastAppliedEtag) ||
                                after.lastAppliedSeq != before.lastAppliedSeq
                            )
                        val latestRequests = runCatchingUnlessCancelled { repository.playbackRequests(failedChannelId) }
                            .getOrDefault(emptyList())
                        PlaybackUxPolicy.shouldRetryAfterFailureHubSync(
                            appliedNewerPayload = appliedNewerPayload,
                            attemptedRoutes = attemptedRoutes,
                            latestRoutes = PlaybackUxPolicy.routeSnapshots(latestRequests),
                        )
                    }.getOrDefault(false)
                }
                syncingHubAfterFailure = false
                if (isFinishing || isDestroyed || !activityStarted || playAttemptId != attempt ||
                    activeChannelId != failedChannelId || currentPlaybackState !is PlaybackUiState.Failed
                ) {
                    return@launch
                }
                when (PlaybackUxPolicy.decidePostFailureHubSyncAction(shouldRetryWithFresherRoutes, state.autoRetryInMs)) {
                    PlaybackUxPolicy.PostFailureHubSyncAction.RETRY_ONCE -> {
                        val target = activeChannel?.takeIf { it.id == failedChannelId }
                            ?: channels.firstOrNull { it.id == failedChannelId }
                        if (target != null) {
                            play(
                                channel = target,
                                manualSource = null,
                                forceRestart = true,
                                recordPreviousForFallback = false,
                                preserveFailureRetryUsed = true,
                            )
                        } else {
                            handleTerminalPlaybackFailure(failedChannelId)
                        }
                    }
                    PlaybackUxPolicy.PostFailureHubSyncAction.TERMINAL_FALLBACK -> {
                        handleTerminalPlaybackFailure(failedChannelId)
                    }
                    PlaybackUxPolicy.PostFailureHubSyncAction.WAIT_FOR_AUTO_RETRY -> {
                        renderPlaybackState(state)
                    }
                }
            } finally {
                syncingHubAfterFailure = false
            }
        }
    }

    /** 终态失败：优先平滑回到上一个能看的频道，无上一频道则打开频道列表，绝不留在黑屏上。 */
    private fun handleTerminalPlaybackFailure(
        failedChannelId: String,
        reasonMessage: String? = null,
    ) {
        val attempt = playAttemptId
        terminalFallbackJob?.cancel()
        terminalFallbackJob = null
        val failedChannel = activeChannel?.takeIf { it.id == failedChannelId }
            ?: channels.firstOrNull { it.id == failedChannelId }
        val channelName = failedChannel?.name ?: "这个频道"
        val fallback = PlaybackUxPolicy.decideTerminalFallback(
            failedChannelId = failedChannelId,
            failedChannel = failedChannel,
            previousChannelId = previousChannelIdForFallback,
            channels = channels,
        )
        when (fallback) {
            is PlaybackUxPolicy.TerminalFallback.PreviousChannel -> {
                val previous = channels.firstOrNull { it.id == fallback.channelId }
                if (previous != null) {
                    pendingTerminalFallback = PendingTerminalFallback(failedChannelId, reasonMessage)
                    val line = PlaybackStatusCopy.fallingBack(previous.name)
                    if (screen == Screen.FULLSCREEN) showPlaybackLoadingCard(line)
                    terminalFallbackJob = scope.launch {
                        delay(PlaybackUxPolicy.TERMINAL_FALLBACK_DELAY_MS)
                        if (isFinishing || isDestroyed || !activityStarted || playAttemptId != attempt ||
                            screen != Screen.FULLSCREEN
                        ) return@launch
                        pendingTerminalFallback = null
                        previousChannelIdForFallback = null
                        play(previous, manualSource = null, forceRestart = true, recordPreviousForFallback = false)
                    }
                    return
                }
                pendingTerminalFallback = null
                previousChannelIdForFallback = null
                if (screen == Screen.FULLSCREEN) showCurrentChannelList()
            }
            PlaybackUxPolicy.TerminalFallback.OpenBrowse -> {
                previousChannelIdForFallback = null
                pendingTerminalFallback = PendingTerminalFallback(failedChannelId, reasonMessage)
                if (screen == Screen.FULLSCREEN) {
                    showPlaybackLoadingCard(
                        PlaybackStatusCopy.Line(
                            headline = reasonMessage ?: "$channelName 暂时无法播放",
                            detail = "正在打开频道列表…",
                        ),
                    )
                }
                terminalFallbackJob = scope.launch {
                    delay(PlaybackUxPolicy.TERMINAL_FALLBACK_DELAY_MS)
                    if (isFinishing || isDestroyed || !activityStarted || playAttemptId != attempt ||
                        screen != Screen.FULLSCREEN
                    ) return@launch
                    pendingTerminalFallback = null
                    showCurrentChannelList()
                }
            }
            PlaybackUxPolicy.TerminalFallback.OpenSettings -> {
                previousChannelIdForFallback = null
                if (screen == Screen.FULLSCREEN) {
                    pendingTerminalFallback = null
                    settingsPanel.showSettings(reasonMessage ?: "还没有可播放的频道，请刷新频道列表或在高级管理中添加")
                } else {
                    pendingTerminalFallback = PendingTerminalFallback(failedChannelId, reasonMessage)
                }
            }
        }
    }

    /**
     * 用最新阵容刷新后备候选（B1）：
     * 1. 先在 Dispatchers.IO 经 [HubWiring.syncForPlaybackRecovery] 做节流条件同步（不打断当前播放流与浏览焦点）；
     * 2. 若枢纽命中新阵容（或本地已有更新路线），推送给 [PlaybackCoordinator.updateCandidates] 供下次自愈切线使用。
     */
    private fun refreshPlaybackCandidates() {
        val channelId = activeChannelId?.takeIf { it.isNotEmpty() } ?: return
        if (!::coordinator.isInitialized) return
        val selection = coordinator.currentSelectionToken()?.takeIf { it.channelId == channelId } ?: return
        if (!candidateRefreshThrottle.shouldRefresh(SystemClock.elapsedRealtime())) return
        val generation = hubStore.generation
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatchingUnlessCancelled {
                    HubWiring.syncForPlaybackRecovery(
                        context = this@MainActivity,
                        repository = repository,
                    )
                }
            }
            if (isFinishing || isDestroyed || activeChannelId != channelId) return@launch
            val channel = activeChannel?.takeIf { it.id == channelId }
                ?: channels.firstOrNull { it.id == channelId }
                ?: return@launch
            val fresh = withContext(Dispatchers.IO) {
                runCatchingUnlessCancelled { repository.playbackRequests(channel.id) }.getOrNull()
            } ?: return@launch
            if (isFinishing || isDestroyed) return@launch
            if (generation == hubStore.generation && fresh.isNotEmpty() && coordinator.updateCandidates(selection, fresh)) {
                currentAttemptRouteSnapshots = (currentAttemptRouteSnapshots + PlaybackUxPolicy.routeSnapshots(fresh)).distinct()
            }
        }
    }

    /** 开始一条枢纽线路的回流采集；非枢纽线路不采集（无法归因，也不上报）。 */
    private fun beginHubFeedback(channel: ChannelEntity, request: PlaybackRequest) {
        val route = request.hubRoute ?: return
        val urlKey = request.hubUrlKey ?: return
        activeFeedbackUrlKey = urlKey
        activeFeedbackEndpoint = HubConfig.read(this).endpoint
        feedbackCollector.begin(
            com.kantv.app.diagnostics.FeedbackSessionKey(
                channelId = channel.tvgId ?: channel.id,
                urlKey = urlKey,
                route = route,
                engine = com.kantv.app.catalog.FeedbackEngine.MEDIA3,
            ),
        )
    }

    /** 结束采集并入队；失败立即上报、成功延迟聚合（不占前台）。 */
    private fun finishHubFeedback() {
        activeFeedbackUrlKey = null
        val endpoint = activeFeedbackEndpoint
        activeFeedbackEndpoint = null
        val result = feedbackCollector.finish() ?: return
        if (endpoint != null) HubFeedbackUploadWorker.reportResult(this, result, endpoint)
    }

    private fun rememberPlayedChannel(channelId: String) {
        // 断开期间旧 Hub 流可能刚出首帧，不能在清理完成后重新写回已移除的频道。
        if (disconnectingHub && coordinator.activeRequest()?.routeSourceKind == RouteSourceKind.HUB) return
        val played = activeChannel?.takeIf { it.id == channelId } ?: channels.firstOrNull { it.id == channelId }
        recentChannelIds = (listOf(channelId) + recentChannelIds.filterNot { it == channelId })
            .take(AppPreferences.MAX_RECENT_CHANNELS)
        val previous = viewingWrite
        viewingWrite = scope.launch {
            previous?.join()
            recentChannelIds = if (played != null) {
                PlaybackUxPolicy.persistSuccessfulChannelPlayback(preferences, played)
            } else {
                preferences.saveLastChannelId(channelId)
                preferences.recordRecentChannel(channelId)
            }
        }
    }

    private suspend fun restoreLastChannel(expectedScreen: Screen = Screen.FULLSCREEN) {
        refreshRecentsAndFavoritesCache()
        val channel = preferences.resolveLastChannel(channels)
        if (isFinishing || isDestroyed || screen != expectedScreen) return
        if (channel == null) {
            showCurrentChannelList()
            return
        }
        play(channel)
    }

    private suspend fun refreshRecentsAndFavoritesCache() {
        val (recents, favorites) = withContext(Dispatchers.IO) {
            preferences.recentChannelIds() to preferences.favoriteChannelIds()
        }
        recentChannelIds = recents
        favoriteChannelIds = favorites
    }

    private fun toggleFavoriteChannel(channel: ChannelEntity): Boolean {
        val nowFavorite = channel.id !in favoriteChannelIds
        favoriteChannelIds = if (nowFavorite) {
            favoriteChannelIds + channel.id
        } else {
            favoriteChannelIds.filterNot { it == channel.id }
        }
        scope.launch {
            favoriteChannelIds = preferences.setFavoriteChannel(channel.id, nowFavorite)
            if (screen == Screen.CHANNELS && !listRenderFrozen) browsePanel.updateChannelsInPlace()
        }
        return nowFavorite
    }

    /**
     * 一次性频道目录启动准备。无默认清单也是成功；只有真正失败才由调用方重试。
     * 用户标准：启动阶段不得因为数据没准备好就把用户挡在门外或要求手动导入。
     */
    private suspend fun prepareCatalogStartup(): Boolean = withContext(Dispatchers.IO) {
        try {
            val catalogStartedAt = SystemClock.elapsedRealtime()
            val bootstrapResult = com.kantv.app.catalog.CatalogBootstrapper(
                com.kantv.app.catalog.SharedPreferencesBootstrapStore(this@MainActivity),
                upgradeGuard = com.kantv.app.catalog.AppUpgradeGuard.create(this@MainActivity),
            ).prepare(
                revision = "identity-policy-3",
                hasChannels = repository::hasChannels,
                scrub = repository::scrubRetiredOfficialWebSources,
                removeViewingState = preferences::removeChannels,
                ensureBundled = {
                    val bundled = try {
                        assets.open("bundled-default/channels.m3u").bufferedReader(Charsets.UTF_8).use { it.readText() }
                    } catch (_: java.io.FileNotFoundException) { null }
                    if (bundled != null) {
                        check(repository.ensureBundledPlaylist(bundled) !is CatalogImportResult.Rejected)
                    }
                },
                onPreparing = { firstInstall ->
                    withContext(Dispatchers.Main) {
                        if (screen == Screen.FULLSCREEN && firstInstall) showStatus("首次准备频道…")
                    }
                },
                ensureDeduped = { repository.dedupeNameVariants() },
            )
            if (BuildConfig.DEBUG) runCatching {
                java.io.File(filesDir, "catalog-startup-state.json").writeText(org.json.JSONObject()
                    .put("catalogPreparationMs", SystemClock.elapsedRealtime() - catalogStartedAt)
                    .put("reusedLocal", bootstrapResult.reusedLocal)
                    .put("scrubbed", bootstrapResult.scrubbed)
                    .put("checkedBundled", bootstrapResult.checkedBundled)
                    .put("ranDedupe", bootstrapResult.ranDedupe).toString())
            }
            defaultPlaylistMode = repository.defaultPlaylistMode()
            true
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            false
        }
    }

    /** 后台选台返回前台时，以最新目录为准。 */
    private fun playWhenChannelAvailable(channelId: String, manualSource: ManualSourceSelection?) {
        cancelChannelWait()
        channelAvailabilityJob = scope.launch {
            PlaybackUxPolicy.waitForChannel(
                find = { channels.firstOrNull { it.id == channelId } },
                active = { activityStarted && !isFinishing && !isDestroyed },
                preparing = { showStatus("正在准备这个频道…") },
                unavailable = { showStatus("这个频道暂时不可用，正在回到频道列表…") },
                play = { play(it, manualSource) },
                returnToList = ::showCurrentChannelList,
            )
        }
    }

    private fun cancelChannelWait() {
        channelAvailabilityJob?.cancel()
        channelAvailabilityJob = null
    }

    private fun play(
        channel: ChannelEntity,
        manualSource: ManualSourceSelection? = null,
        forceRestart: Boolean = false,
        recordPreviousForFallback: Boolean = true,
        preserveFailureRetryUsed: Boolean = false,
    ) {
        cancelChannelWait()
        initialRestoreCompleted = true
        val hasActiveSession = ::coordinator.isInitialized &&
            coordinator.currentSelectionToken()?.channelId == channel.id
        if (!forceRestart && PlaybackUxPolicy.shouldDismissInsteadOfRestart(
                requestedChannelId = channel.id,
                hasManualSource = manualSource != null,
                activeChannelId = activeChannelId,
                playbackState = currentPlaybackState,
                hasActiveSession = hasActiveSession,
            )
        ) {
            cancelPendingZap()
            showFullscreen()
            return
        }
        cancelPendingZap()
        cancelFailureOrchestration(clearPendingFallback = true)
        playAttemptId++
        currentAttemptRouteSnapshots = emptyList()
        pendingPlayOnStart = null
        stopNativeDiagnostics(com.kantv.app.diagnostics.DiagnosticEntryKind.STOP)
        playerView.setKeepContentOnPlayerReset(currentPlaybackState is PlaybackUiState.Ready)
        val selection = coordinator.beginSelection(channel.id)
        // beginSelection 使用 notifyIdle=false 软停旧流；此处复位状态并显式释放播放占用标志，
        // 既避免 showFullscreen() 误渲染旧频道的 Ready 状态，也让挂起订阅在读取新线路前落地。
        currentPlaybackState = PlaybackUiState.Idle
        openingChannelId = channel.id
        openingStartedMs = SystemClock.elapsedRealtime()
        PlaybackActivityFlag.release(nativePlaybackOwner)
        finishHubFeedback()
        hadRecoveryThisSession = false
        syncingHubAfterFailure = false
        if (!preserveFailureRetryUsed) failureHubSyncAttemptedForSession = false
        // 记住"上一个正在看的频道"，供播放宿主自愈失败时自动回退（无感：不把用户丢在黑屏上）。
        val previousEntity = activeChannel?.takeIf { it.id == activeChannelId }
            ?: channels.firstOrNull { it.id == activeChannelId }
        if (recordPreviousForFallback) {
            if (activeChannelId != null && !PlaybackUxPolicy.isSameChannelEntity(previousEntity, activeChannelId, channel)) {
                previousChannelIdForFallback = activeChannelId
            }
        } else if (previousChannelIdForFallback != null) {
            val fallbackEntity = channels.firstOrNull { it.id == previousChannelIdForFallback }
            if (PlaybackUxPolicy.isSameChannelEntity(fallbackEntity, previousChannelIdForFallback, channel)) {
                previousChannelIdForFallback = null
            }
        }
        activeChannelId = channel.id
        activeChannel = channel
        firstChannelOpening = !openedChannels.getBoolean(channel.id, false)
        showFullscreen()
        showPlaybackLoadingCard(
            PlaybackStatusCopy.loading(
                channelName = channel.name,
                elapsedSeconds = 0L,
                recoveryAttempt = 0,
                recoveryBudget = 1,
            ),
        )
        scope.launch {
            val requests = withContext(Dispatchers.IO) {
                runCatchingUnlessCancelled {
                    HubWiring.applyDeferredIfAny(
                        context = this@MainActivity,
                        repository = repository,
                        playbackActive = PlaybackActivityFlag::isActive,
                    )
                }
                // Read the current row after applying pending updates. Even a Hub identity can
                // include merged M3U sources or a retired URL that must stay excluded.
                repository.playbackRequests(channel.id)
            }
            if (isFinishing || isDestroyed || !coordinator.isSelectionPending(selection)) return@launch
            if (!activityStarted) {
                pendingPlayOnStart = PendingPlay(selection, channel, manualSource)
                return@launch
            }
            when (val resolution = coordinator.selectCatalogSource(selection, requests, manualSource)) {
                CatalogSourceSelectionResult.StaleSelection -> return@launch
                CatalogSourceSelectionResult.NoSources -> {
                    coordinator.stop()
                    handleTerminalPlaybackFailure(channel.id, "这个频道暂时无法播放")
                }
                CatalogSourceSelectionResult.ManualSourceUnavailable -> {
                    coordinator.stop()
                    if (::statusView.isInitialized) statusView.hide()
                    Toast.makeText(this@MainActivity, "线路已更新", Toast.LENGTH_SHORT).show()
                    if (requests.size >= 2) showControls(channel) else showCurrentChannelList()
                    return@launch
                }
                is CatalogSourceSelectionResult.Selected -> {
                    currentAttemptRouteSnapshots = PlaybackUxPolicy.routeSnapshots(resolution.attemptedRequests)
                    val started = coordinator.startedFeedbackRequest(resolution.session) ?: return@launch
                    if (started.hubUrlKey != activeFeedbackUrlKey) beginHubFeedback(channel, started)
                    beginNativeDiagnostics()
                }
            }
        }
    }

    private fun beginNativeDiagnostics() {
        if (BuildConfig.KANTV_DIAGNOSTICS) nativeDiagnostics.begin()
    }

    private fun stopNativeDiagnostics(kind: com.kantv.app.diagnostics.DiagnosticEntryKind) {
        if (BuildConfig.KANTV_DIAGNOSTICS) nativeDiagnostics.stop(kind)
    }

    private fun recordNativeDiagnosticFact(fact: com.kantv.app.playback.PlaybackDiagnosticFact) {
        if (BuildConfig.KANTV_DIAGNOSTICS) nativeDiagnostics.recordFact(fact)
    }

    /** 全屏上下键 250ms 防抖换台：连续按键先即时更新底部频道条，停手后再发起一次连接。 */
    private fun scheduleRelativeChannelZap(offset: Int) {
        cancelChannelWait()
        val target = zapDebouncer.step(channels, activeChannelId, offset) { it.id } ?: return
        showChannelOsd(target, autoHide = false)
        osdHandler.removeCallbacks(commitZapRunnable)
        osdHandler.postDelayed(commitZapRunnable, PlaybackUxPolicy.ZAP_DEBOUNCE_MS)
    }

    private fun commitPendingZap() {
        val target = zapDebouncer.consumePending(channels) { it.id } ?: return hideChannelOsd()
        if (!activityStarted || isFinishing || isDestroyed || screen != Screen.FULLSCREEN) return
        if (target.id == activeChannelId &&
            currentPlaybackState !is PlaybackUiState.Idle &&
            currentPlaybackState !is PlaybackUiState.Failed
        ) {
            showChannelOsd(target, autoHide = true)
            return
        }
        play(target)
    }

    private fun cancelPendingZap() {
        osdHandler.removeCallbacks(commitZapRunnable)
        zapDebouncer.clear()
    }

    private fun showChannelOsd(channel: ChannelEntity, autoHide: Boolean) {
        if (!::channelOsdCard.isInitialized || screen != Screen.FULLSCREEN) return
        channelOsdCard.text = ui.channelLabel(channel.name, active = false, favorite = channel.id in favoriteChannelIds)
        channelOsdCard.visibility = View.VISIBLE
        channelOsdCard.bringToFront()
        osdHandler.removeCallbacks(hideChannelOsdRunnable)
        if (autoHide) {
            osdHandler.postDelayed(hideChannelOsdRunnable, PlaybackUxPolicy.CHANNEL_OSD_DURATION_MS)
        }
    }

    private fun hideChannelOsd() {
        osdHandler.removeCallbacks(hideChannelOsdRunnable)
        if (::channelOsdCard.isInitialized) channelOsdCard.visibility = View.GONE
    }

    private fun renderPlaybackState(state: PlaybackUiState) {
        val previousState = currentPlaybackState
        currentPlaybackState = state
        if (BuildConfig.KANTV_DIAGNOSTICS) nativeDiagnostics.onPlaybackUiStateChanged(state, previousState)
        openingHandler.removeCallbacks(openingTick)
        if (state !is PlaybackUiState.Loading && state !is PlaybackUiState.Recovering) {
            openingChannelId = null
        }
        if (screen != Screen.FULLSCREEN) {
            status.visibility = View.GONE
            if (::statusView.isInitialized) statusView.hide()
            return
        }
        if (state is PlaybackUiState.Loading || state is PlaybackUiState.Recovering) {
            val channelId = when (state) {
                is PlaybackUiState.Loading -> state.channelId
                is PlaybackUiState.Recovering -> state.channelId
                else -> null
            }
            if (openingChannelId != channelId) {
                openingChannelId = channelId
                openingStartedMs = SystemClock.elapsedRealtime()
            }
            renderNativeStatus(state)
            openingHandler.postDelayed(openingTick, 1_000)
            return
        }
        renderNativeStatus(state)
        if (state is PlaybackUiState.Ready &&
            state.channelId == activeChannelId &&
            zapDebouncer.pendingChannelId == null &&
            osdShownForPlayAttemptId != playAttemptId
        ) {
            osdShownForPlayAttemptId = playAttemptId
            val target = activeChannel?.takeIf { it.id == state.channelId }
                ?: channels.firstOrNull { it.id == state.channelId }
            target?.let { showChannelOsd(it, autoHide = true) }
        }
    }

    private fun renderNativeStatus(state: PlaybackUiState) {
        val channelId = when (state) {
            is PlaybackUiState.Loading -> state.channelId
            is PlaybackUiState.Buffering -> state.channelId
            is PlaybackUiState.Ready -> state.channelId
            is PlaybackUiState.Recovering -> state.channelId
            is PlaybackUiState.Failed -> state.channelId
            PlaybackUiState.Idle -> activeChannelId
        }
        val name = activeChannel?.takeIf { it.id == channelId }?.name
            ?: channels.firstOrNull { it.id == channelId }?.name
            ?: "当前频道"
        val elapsedSeconds = if (openingStartedMs > 0L) {
            ((SystemClock.elapsedRealtime() - openingStartedMs) / 1_000L).coerceAtLeast(0L)
        } else {
            0L
        }
        when (
            val display = PlaybackUxPolicy.nativeStatusDisplay(
                state = state,
                channelName = name,
                elapsedSeconds = elapsedSeconds,
                hadRecovery = hadRecoveryThisSession,
                syncingHubAfterFailure = syncingHubAfterFailure,
            )
        ) {
            PlaybackUxPolicy.NativeStatusDisplay.Hidden -> {
                status.visibility = View.GONE
                if (::statusView.isInitialized) statusView.hide()
            }
            is PlaybackUxPolicy.NativeStatusDisplay.Spinner -> {
                showPlaybackLoadingCard(display.line)
            }
            is PlaybackUxPolicy.NativeStatusDisplay.Recovered -> {
                hadRecoveryThisSession = false
                status.visibility = View.GONE
                if (::statusView.isInitialized) {
                    statusContainer.bringToFront()
                    statusView.showRecovered(display.line.headline, display.line.detail)
                }
            }
        }
    }

    private fun showPlaybackLoadingCard(line: PlaybackStatusCopy.Line) {
        status.visibility = View.GONE
        if (::statusView.isInitialized) {
            statusContainer.bringToFront()
            statusView.showLoading(line.headline, line.detail)
        }
    }

    private fun showCurrentChannelList() {
        initialRestoreCompleted = true
        clearOverlay()
        listRenderDirty = false
        screen = Screen.CHANNELS
        browsePanel.showChannels()
        triggerBrowseHubSync()
    }

    private fun currentChannel(): ChannelEntity? =
        ChannelBrowseNav.resolveCurrentChannel(
            channels = channels,
            activeChannelId = activeChannelId,
            playedId = activeChannel?.id,
            playedIdentity = activeChannel?.let {
                it.identityKey ?: com.kantv.app.catalog.ChannelIdentity.knownKey(it.tvgId, it.name)
            },
            idOf = { it.id },
            identityOf = { it.identityKey ?: com.kantv.app.catalog.ChannelIdentity.knownKey(it.tvgId, it.name) },
        )

    private val browseHost = object : ChannelBrowsePanel.Host {
        override fun channels() = this@MainActivity.channels
        override fun currentChannel() = this@MainActivity.currentChannel()
        override fun play(channel: ChannelEntity) = this@MainActivity.play(channel)
        override fun showSettings() = settingsPanel.showSettings()
        override fun showHubSettings() = settingsPanel.showHub()
        override fun showImportAddress() = settingsPanel.showAdvanced()
        override fun chooseFile() = choosePlaylistFile()
        override fun recentChannelIds() = this@MainActivity.recentChannelIds
        override fun favoriteChannelIds() = this@MainActivity.favoriteChannelIds
    }

    private fun showControls(channel: ChannelEntity? = currentChannel() ?: activeChannel) {
        if (channel == null) return showCurrentChannelList()
        clearOverlay()
        screen = Screen.CONTROLS
        controlsPanel.showControls(channel)
    }

    private val controlsHost = object : PlaybackControlsPanel.Host {
        override suspend fun playbackRequests(channelId: String) = repository.playbackRequests(channelId)
        override fun activeUri() = coordinator.activeRequest()?.uri
        override fun canApply() = activityStarted && !isFinishing && !isDestroyed && screen == Screen.CONTROLS
        override fun selectSource(channel: ChannelEntity, target: ManualSourceSelection) =
            play(channel, manualSource = target)
        override fun snapshot() = diagnostics.currentSnapshot()
        override fun isFavorite(channelId: String) = channelId in favoriteChannelIds
        override fun toggleFavorite(channel: ChannelEntity) = toggleFavoriteChannel(channel)
        override fun selectTrack(sessionId: Long, kind: PlaybackTrackKind, id: String?): Boolean {
            val applied = coordinator.selectTrack(sessionId, kind, id)
            if (applied && BuildConfig.KANTV_DIAGNOSTICS && kind == PlaybackTrackKind.AUDIO) {
                nativeDiagnostics.onAudioTrackSelected(sessionId)
            }
            return applied
        }
        override fun reportBadSource() = nativeDiagnostics.reportBadSource()
    }

    private fun changeHub(progress: String, onStatus: (String) -> Unit, action: suspend () -> Unit) {
        if (hubChangeInProgress) {
            onStatus("正在处理家庭服务，请稍候")
            return
        }
        hubChangeInProgress = true
        onStatus(progress)
        scope.launch {
            try {
                catalogStartup.awaitPreparation()
                if (!isFinishing && !isDestroyed) action()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!isFinishing && !isDestroyed) onStatus("家庭服务设置未完成，请检查设备存储后重试")
            } finally {
                hubChangeInProgress = false
            }
        }
    }

    private suspend fun refreshAfterHubChange(connection: HubPairingResult.Connected?) {
        val endpointChanged = connection?.endpointChanged ?: true
        foregroundHubSyncJob?.cancel()
        if (activityStarted) startForegroundHubHeartbeat()
        val latest = withContext(Dispatchers.IO) {
            com.kantv.app.catalog.ChannelDirectory.ordered(repository.observeChannels().first())
        }
        if (isFinishing || isDestroyed) return
        channels = latest
        val message = connection?.let { hubPairingResultText(it, latest.isNotEmpty()) } ?: "已断开家庭服务"
        val active = latest.firstOrNull { it.id == activeChannelId }
        val oldHubPlaying = endpointChanged && coordinator.activeRequest()?.routeSourceKind == RouteSourceKind.HUB
        if (activeChannelId != null && (active == null || oldHubPlaying)) {
            cancelFailureOrchestration(clearPendingFallback = true)
            pendingPlayOnStart = null
            previousChannelIdForFallback = null
            activeChannelId = null
            activeChannel = null
            stopNativeDiagnostics(com.kantv.app.diagnostics.DiagnosticEntryKind.STOP)
            coordinator.stop()
        } else if (active != null && endpointChanged) {
            // 保持正在播放的自建线路，同时移除已断开服务的后备候选。
            val selection = coordinator.currentSelectionToken()
            if (selection != null) {
                val requests = withContext(Dispatchers.IO) { repository.playbackRequests(active.id) }
                coordinator.updateCandidates(selection, requests)
            }
        }
        refreshRecentsAndFavoritesCache()
        if (isFinishing || isDestroyed) return
        settingsPanel.refreshChannelListSummary()
        when {
            screen == Screen.SETTINGS -> settingsPanel.showSettings()
            screen == Screen.HUB && (activeChannelId != null || (connection != null && latest.isEmpty())) ->
                settingsPanel.showHub(message)
            screen == Screen.HUB || (screen == Screen.FULLSCREEN && activeChannelId == null) ||
                (screen == Screen.CONTROLS && activeChannelId == null) -> {
                showCurrentChannelList()
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }
            screen == Screen.CHANNELS -> browsePanel.updateChannelsInPlace()
        }
    }

    private val settingsHost = object : SettingsOverlayPanel.Host {
        override val defaultPlaylistMode get() = this@MainActivity.defaultPlaylistMode
        override val channelCount get() = channels.size
        override val isHubConfigured get() = HubWiring.isHubConfigured(this@MainActivity)
        override val hubEndpoint get() = HubConfig.read(this@MainActivity).endpoint
        override val hubHasStoredToken get() = HubConfig.read(this@MainActivity).hasStoredToken
        override val hubConfigSource get() = HubConfig.read(this@MainActivity).source

        override fun connectHub(rawEndpoint: String, tokenUpdate: HubTokenUpdate, onStatus: (String) -> Unit) {
            changeHub("正在验证家庭服务…", onStatus) {
                val result = HubWiring.connectAndSync(this@MainActivity, rawEndpoint, tokenUpdate, repository)
                if (result is HubPairingResult.Connected) {
                    disconnectingHub = result.endpointChanged
                    try {
                        if (result.removedIds.isNotEmpty()) {
                            viewingWrite?.join()
                            preferences.removeChannels(result.removedIds)
                        }
                        refreshAfterHubChange(result)
                    } finally {
                        disconnectingHub = false
                    }
                } else {
                    if (!isFinishing && !isDestroyed) onStatus(hubPairingResultText(result))
                }
            }
        }

        override fun clearHubToken(onStatus: (String) -> Unit) {
            changeHub("正在清除反馈密钥…", onStatus) {
                HubWiring.clearFeedbackToken(this@MainActivity)
                if (!isFinishing && !isDestroyed && screen == Screen.HUB) settingsPanel.showHubAfterTokenClear()
            }
        }

        override fun disconnectHub(onStatus: (String) -> Unit) {
            changeHub("正在断开家庭服务…", onStatus) {
                disconnectingHub = true
                try {
                    viewingWrite?.join()
                    HubWiring.disconnect(this@MainActivity, repository)
                    refreshAfterHubChange(connection = null)
                } finally {
                    disconnectingHub = false
                }
            }
        }

        override val hubLastSuccessAtMs get() = if (::hubStore.isInitialized) hubStore.state().lastSuccessAtMs else 0L
        override val hubStatus get() = if (::hubStore.isInitialized) hubStore.state().status else com.kantv.app.catalog.HubSubscriptionStatus.NEVER_FETCHED

        override fun open(page: SettingsOverlayPanel.Page) {
            clearOverlay()
            screen = when (page) {
                SettingsOverlayPanel.Page.SETTINGS -> Screen.SETTINGS
                SettingsOverlayPanel.Page.SUBSCRIPTIONS -> Screen.SUBSCRIPTIONS
                SettingsOverlayPanel.Page.HUB -> Screen.HUB
                SettingsOverlayPanel.Page.UPDATE -> Screen.UPDATE
                SettingsOverlayPanel.Page.ADVANCED -> Screen.ADVANCED
            }
        }

        override fun showStatus(text: String) = this@MainActivity.showStatus(text)
        override fun importFromUrl(url: String) = this@MainActivity.importFromUrl(url)
        override fun chooseFile() = choosePlaylistFile()

        override fun installUpdate(onProgress: (String) -> Unit) {
            val origin = screen
            com.kantv.app.update.LanUpdateManager.downloadAndInstall(
                this@MainActivity,
                callback = { status -> showSettingsResult(status, origin) },
                onProgress = onProgress,
            )
        }

        override fun checkForUpdate(onChecked: () -> Unit) {
            com.kantv.app.update.LanUpdateManager.checkForUpdate(this@MainActivity) {
                if (!isFinishing && !isDestroyed) onChecked()
            }
        }

        override fun refreshChannelList(onStatus: (String) -> Unit) {
            scope.launch {
                catalogStartup.awaitPreparation()
                val hubConfigured = HubWiring.isHubConfigured(this@MainActivity)
                val hubOutcome = if (hubConfigured) {
                    withContext(Dispatchers.IO) {
                        runCatchingUnlessCancelled {
                            HubWiring.forceSync(
                                context = this@MainActivity,
                                repository = repository,
                                playbackActive = PlaybackActivityFlag::isActive,
                            )
                        }.getOrElse { HubRefreshOutcome.Failed(com.kantv.app.catalog.HubSubscriptionStatus.NETWORK_IO) }
                    }
                } else {
                    null
                }
                val customRefresh = withContext(Dispatchers.IO) {
                    val subCount = runCatchingUnlessCancelled { repository.subscriptions().size }.getOrDefault(0)
                    if (subCount == 0) {
                        com.kantv.app.catalog.PlaylistRefreshSummary()
                    } else {
                        runCatchingUnlessCancelled {
                            com.kantv.app.catalog.PlaylistRefreshRunner.refresh(
                                repository = repository,
                                force = true,
                                playbackActive = false,
                            )
                        }.getOrElse {
                            com.kantv.app.catalog.PlaylistRefreshSummary(total = subCount, failed = subCount)
                        }
                    }
                }
                com.kantv.app.catalog.PlaylistRefreshScheduler.ensureScheduled(this@MainActivity)
                val latestCount = withContext(Dispatchers.IO) {
                    runCatchingUnlessCancelled { repository.observeChannels().first().size }.getOrDefault(channels.size)
                }
                if (isFinishing || isDestroyed) return@launch
                onStatus(channelListRefreshResultText(hubOutcome, customRefresh, latestCount))
            }
        }
    }

    private fun showSettingsResult(message: String, origin: Screen = Screen.SETTINGS) {
        if (screen == origin && origin == Screen.UPDATE) {
            settingsPanel.showUpdate(message)
        } else if (screen == origin && origin == Screen.ADVANCED) {
            settingsPanel.showAdvanced(message)
        } else if (screen == origin && origin == Screen.SETTINGS) {
            settingsPanel.showSettings(message)
        } else {
            if (screen == Screen.FULLSCREEN) renderPlaybackState(currentPlaybackState)
            else status.visibility = View.GONE
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    private suspend fun <T> loadImport(load: suspend () -> T): Result<T>? {
        catalogStartup.awaitPreparation()
        return importResultIfAlive({ !isFinishing && !isDestroyed }, load)
    }

    /**
     * 已配置枢纽时频道由枢纽自动同步，不再额外自动导入 /live.m3u 造成重复订阅。
     */
    private suspend fun ensureDefaultNasSubscription() {
        if (!PlaybackUxPolicy.shouldAutoImportDefaultNasM3u(HubWiring.isHubConfigured(this))) return
    }

    private fun choosePlaylistFile() {
        filePicker.launch(arrayOf("audio/x-mpegurl", "application/x-mpegurl", "text/plain", "*/*"))
    }

    private fun importFromUrl(url: String) {
        if (importing) return
        val origin = screen
        importing = true
        showStatus("正在导入频道…")
        scope.launch {
            val result = loadImport {
                val attempt = PlaylistAttempt()
                val text = PlaylistLoader().fromUrl(url)
                repository.import(text, url, attempt)
            } ?: return@launch
            importing = false
            result.onSuccess { finishImport(it, origin) }.onFailure {
                showSettingsResult("导入失败，请检查地址和网络后重试", origin)
            }
        }
    }

    private fun importFromFile(uri: Uri) {
        if (importing) return
        val origin = screen
        importing = true
        showStatus("正在导入频道…")
        scope.launch {
            val result = loadImport {
                val text = readText(uri)
                repository.import(text, "content://local-playlist")
            } ?: return@launch
            importing = false
            result.onSuccess { finishImport(it, origin) }.onFailure { showSettingsResult("文件无法读取或格式不受支持", origin) }
        }
    }

    private fun finishImport(result: CatalogImportResult, origin: Screen) {
        when (result) {
            is CatalogImportResult.Imported -> {
                osdHandler.removeCallbacks(hideStatusRunnable)
                status.visibility = View.GONE
                scope.launch {
                    defaultPlaylistMode = withContext(Dispatchers.IO) { repository.defaultPlaylistMode() }
                    com.kantv.app.catalog.PlaylistRefreshScheduler.ensureScheduled(this@MainActivity)
                }
                val sourceNote = if (result.sourceCount > result.channelCount) {
                    "，包含 ${result.sourceCount} 条线路"
                } else {
                    ""
                }
                Toast.makeText(this, "已导入自定义列表，现有 ${result.channelCount} 个频道$sourceNote", Toast.LENGTH_LONG).show()
                // Only the settings/advanced import or an empty-catalogue startup may navigate.
                if (screen != origin || (origin !in setOf(Screen.SETTINGS, Screen.ADVANCED) && activeChannelId != null)) return
                val previousChannel = activeChannelId
                scope.launch {
                    val imported = repository.observeChannels().first { it.isNotEmpty() }
                    val ordered = withContext(Dispatchers.Default) {
                        com.kantv.app.catalog.ChannelDirectory.ordered(imported)
                    }
                    if (isFinishing || isDestroyed || screen != origin || activeChannelId != previousChannel) return@launch
                    channels = ordered
                    activeChannelId = null
                    initialRestoreCompleted = true
                    restoreLastChannel(expectedScreen = origin)
                }
            }
            is CatalogImportResult.Rejected -> showSettingsResult("没有找到可用频道，原频道列表已保留", origin)
            is CatalogImportResult.Preserved -> showSettingsResult("新列表内容疑似不完整，已保留原频道列表", origin)
        }
    }

    private fun readText(uri: Uri): String {
        val output = ByteArrayOutputStream()
        contentResolver.openInputStream(uri).use { input ->
            requireNotNull(input) { "FILE_OPEN_FAILED" }
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= 5 * 1024 * 1024) { "PLAYLIST_TOO_LARGE" }
                output.write(buffer, 0, count)
            }
        }
        return output.toString(Charsets.UTF_8.name())
    }

    private fun showFullscreen() {
        clearOverlay()
        screen = Screen.FULLSCREEN
        // 观看期间保持常亮：否则等待换台/起播时电视可能自动熄屏，观感上像是"卡住了"。
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        root.isFocusable = true
        root.isFocusableInTouchMode = true
        root.requestFocus()
        val pending = pendingTerminalFallback
        val validPending = pending?.takeIf {
            PlaybackUxPolicy.shouldResumePendingTerminalFallback(
                pendingChannelId = it.channelId,
                activeChannelId = activeChannelId,
                state = currentPlaybackState,
            )
        }
        if (pending != null && validPending == null) {
            pendingTerminalFallback = null
        }
        when (
            PlaybackUxPolicy.decideFullscreenReturnAction(
                pendingFallbackChannelId = validPending?.channelId,
                activeChannelId = activeChannelId,
                state = currentPlaybackState,
            )
        ) {
            PlaybackUxPolicy.ResumePostStopAction.RUN_PENDING_TERMINAL_FALLBACK -> {
                pendingTerminalFallback = null
                if (validPending != null) {
                    handleTerminalPlaybackFailure(validPending.channelId, validPending.reasonMessage)
                }
            }
            PlaybackUxPolicy.ResumePostStopAction.RUN_TERMINAL_FALLBACK_FOR_FAILED -> {
                val failed = currentPlaybackState as? PlaybackUiState.Failed
                if (failed != null) handleTerminalPlaybackFailure(failed.channelId)
            }
            PlaybackUxPolicy.ResumePostStopAction.RENDER_CURRENT_STATE,
            PlaybackUxPolicy.ResumePostStopAction.NONE -> {
                renderPlaybackState(currentPlaybackState)
            }
        }
    }

    private fun showStatus(text: String) {
        osdHandler.removeCallbacks(hideStatusRunnable)
        if (::statusView.isInitialized) statusView.hide()
        status.text = text
        status.visibility = View.VISIBLE
        status.bringToFront()
        if (!importing) osdHandler.postDelayed(hideStatusRunnable, STATUS_HINT_DURATION_MS)
    }

    private fun clearOverlay() {
        cancelChannelWait()
        cancelPendingZap()
        // 仅暂停终态回退计时，不清空 pendingTerminalFallback；回到 FULLSCREEN 后若仍处于终态失败则继续回退。
        cancelFailureOrchestration(clearPendingFallback = false)
        osdHandler.removeCallbacks(hideStatusRunnable)
        menu = null
        status.visibility = View.GONE
        if (::statusView.isInitialized) statusView.hide()
        hideChannelOsd()
        if (::browsePanel.isInitialized) browsePanel.onHidden()
        if (::controlsPanel.isInitialized) controlsPanel.onHidden()
        if (::settingsPanel.isInitialized) settingsPanel.onHidden()
        for (index in root.childCount - 1 downTo 0) {
            val child = root.getChildAt(index)
            if (child !== playerView && child !== status && child !== statusContainer && child !== channelOsdCard) {
                root.removeViewAt(index)
            }
        }
        status.bringToFront()
    }

    private fun RouteSelectionToken?.sameSelection(other: RouteSelectionToken?): Boolean =
        this != null && other != null &&
            selectionGeneration == other.selectionGeneration &&
            channelId == other.channelId

    private fun isEmulator(): Boolean =
        Build.FINGERPRINT.startsWith("generic") ||
            Build.FINGERPRINT.contains("emulator") ||
            Build.HARDWARE.contains("ranchu") ||
            Build.HARDWARE.contains("goldfish")

    private fun hideSystemUi() {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                )
        }
    }

    private fun match() = FrameLayout.LayoutParams(matchSize, matchSize)

    private enum class Screen {
        FULLSCREEN,
        CHANNELS,
        CONTROLS,
        MENU,
        SETTINGS,
        SUBSCRIPTIONS,
        HUB,
        UPDATE,
        ADVANCED,
    }

    private companion object {
        const val matchSize = ViewGroup.LayoutParams.MATCH_PARENT
        const val STATUS_HINT_DURATION_MS = 3_000L
    }
}
