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
import com.kantv.app.epg.*
import com.kantv.app.catalog.AppPreferences
import com.kantv.app.catalog.CatalogImportResult
import com.kantv.app.catalog.CatalogRepository
import com.kantv.app.catalog.OfficialWebsiteCatalog
import com.kantv.app.catalog.ChannelEntity
import com.kantv.app.catalog.ChannelAliasStore
import com.kantv.app.catalog.FeedbackFailReason
import com.kantv.app.catalog.HubRouteRegistry
import com.kantv.app.catalog.HubSubscriptionClient
import com.kantv.app.catalog.HubSubscriptionCoordinator
import com.kantv.app.catalog.HubWiring
import com.kantv.app.catalog.PlaylistLoader
import com.kantv.app.ui.ChannelBrowseNav
import com.kantv.app.ui.ChannelBrowsePanel
import com.kantv.app.ui.ChannelSearchPanel
import com.kantv.app.ui.hubBadgeLabel
import com.kantv.app.ui.ChannelSourceLabels
import com.kantv.app.util.Hashing
import com.kantv.app.ui.PlaybackControlsPanel
import com.kantv.app.ui.PlaybackMenuAction
import com.kantv.app.ui.PlaybackMenuOverlay
import com.kantv.app.ui.ScreenUi
import com.kantv.app.ui.SettingsOverlayPanel
import com.kantv.app.ui.TvDirectionalKeyGate
import com.kantv.app.epg.EpgChannelRef
import com.kantv.app.diagnostics.NativeDiagnosticsSampler
import com.kantv.app.diagnostics.HubFeedbackQueues
import com.kantv.app.diagnostics.PlaybackFeedbackCollector
import com.kantv.app.playback.PlaybackActivityFlag
import com.kantv.app.playback.MainThreadRetryScheduler
import com.kantv.app.playback.Media3PlaybackEngine
import com.kantv.app.playback.AdaptivePlaybackEngine
import com.kantv.app.playback.OpeningStage
import com.kantv.app.playback.PictureMode
import com.kantv.app.playback.PlaybackEngineFactory
import com.kantv.app.playback.PlaybackKernel
import com.kantv.app.playback.PlaybackCoordinator
import com.kantv.app.playback.PlaybackRequest
import com.kantv.app.playback.PlaybackRoute
import com.kantv.app.playback.PlaybackRouteIntent
import com.kantv.app.playback.RouteSelectionToken
import com.kantv.app.playback.RouteSession
import com.kantv.app.playback.PlaybackDiagnostics
import com.kantv.app.playback.PlaybackDiagnosticSnapshot
import com.kantv.app.playback.PlaybackErrorKind
import com.kantv.app.playback.PlaybackTrackKind
import com.kantv.app.playback.PlaybackUiState
import com.kantv.app.playback.SupportedWebLivePage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** 选源菜单打开后目录可能已更新，失效的索引按当前完整列表重新选路。 */
internal fun PlaybackCoordinator.selectCatalogSource(
    selection: RouteSelectionToken,
    requests: List<PlaybackRequest>,
    sourceIndex: Int?,
): RouteSession? {
    val manual = sourceIndex?.let(requests::getOrNull)
    return if (manual != null) selectManualSource(selection, manual) else selectRequests(selection, requests)
}

private fun failReasonFor(kind: PlaybackErrorKind): FeedbackFailReason = when (kind) {
    PlaybackErrorKind.UNSUPPORTED_FORMAT, PlaybackErrorKind.DECODER -> FeedbackFailReason.DECODE_ERROR
    PlaybackErrorKind.AUTHORIZATION -> FeedbackFailReason.HTTP_403
    PlaybackErrorKind.OFFLINE, PlaybackErrorKind.TEMPORARY_NETWORK -> FeedbackFailReason.NETWORK
    PlaybackErrorKind.BEHIND_LIVE_WINDOW -> FeedbackFailReason.TIMEOUT
    PlaybackErrorKind.UNKNOWN -> FeedbackFailReason.UNKNOWN
}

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
        val sourceIndex: Int?,
    )

    private var activityStarted = false
    private var pendingPlayOnStart: PendingPlay? = null
    private val nativePlaybackOwner = "native_playback_" + System.identityHashCode(this)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var root: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var status: TextView
    private lateinit var repository: CatalogRepository
    private lateinit var preferences: AppPreferences
    private lateinit var coordinator: PlaybackCoordinator
    private val ui by lazy { ScreenUi(this) }
    private lateinit var browsePanel: ChannelBrowsePanel
    private lateinit var controlsPanel: PlaybackControlsPanel
    private lateinit var settingsPanel: SettingsOverlayPanel
    private lateinit var searchPanel: ChannelSearchPanel
    /** 搜索面板的来源页：返回键据此回到 GROUPS 或全屏。 */
    private var searchOrigin: Screen = Screen.FULLSCREEN
    private val diagnostics = PlaybackDiagnostics(elapsedRealtimeMs = SystemClock::elapsedRealtime)
    // 原生播放诊断采样簇整体在 diagnostics/NativeDiagnosticsSampler（只采集/上报，不参与播放决策）；
    // 宿主事实（播放状态、屏幕/菜单、抓帧目标、提示渲染）经构造参数注入，这里只持有并委托。
    // Fixed for this Activity instance; a new test launch is required to change the control.
    private var debugDisablePixelCopy = false
    private var debugDirectHls = false
    private val nativeDiagnostics by lazy {
        NativeDiagnosticsSampler(
            context = this,
            diagnostics = diagnostics,
            coordinator = { coordinator },
            hubRoutes = { hubRoutes },
            playbackUiState = { currentPlaybackState },
            isFullscreen = { screen == Screen.FULLSCREEN },
            isSourceMenuShowing = { sourceMenu?.isShowing == true },
            firstChannelOpening = { firstChannelOpening },
            isFinishing = { isFinishing },
            pictureCopyTargets = { listOfNotNull(playerView.videoSurfaceView, window) },
            showStatus = ::showStatus,
            renderPlaybackUiState = ::renderPlaybackState,
            showFullscreen = ::showFullscreen,
            debugDisablePixelCopy = debugDisablePixelCopy,
        )
    }

    private var channels: List<ChannelEntity> = emptyList()
    private var activeChannelId: String? = null
    private var activeChannel: ChannelEntity? = null
    private val openingHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var openingChannelId: String? = null
    private var openingStartedMs = 0L
    private val openingTick = object : Runnable {
        override fun run() {
            val loading = currentPlaybackState as? PlaybackUiState.Loading ?: return
            if (screen == Screen.FULLSCREEN) showOpeningStatus(loading)
            openingHandler.postDelayed(this, 1_000)
        }
    }
    private var currentPlaybackState: PlaybackUiState = PlaybackUiState.Idle
    /**
     * 上一个正在看的频道（换台时记录）。播放宿主自动恢复全部失败时回退到它，
     * 避免把用户留在黑屏上——这是"不打断观看"的最低保障。
     */
    private var previousChannelIdForFallback: String? = null
    private var bootstrapped = false
    /** 目录准备已完成（后台协程跑完 prepareCatalogStartup）；空列表提示以此为门。 */
    @Volatile
    private var catalogPrepared = false
    /**
     * 启动期列表渲染冻结（无感启动，2026-09-20）：onCreate 起冻结，用户第一次按键时解冻。
     * 冻结期间频道数据照常更新（供播放候选），但列表屏幕不跟着重排。
     */
    private var listRenderFrozen = true
    /** 官网页 Gecko 预热只在首帧后调度一次。 */
    private var prewarmScheduled = false
    private val openedChannels by lazy { getSharedPreferences("opened_channels", MODE_PRIVATE) }
    private val epgRepository by lazy { DefaultEpgRepository.shared(this) }
    private var firstChannelOpening = false
    private var webPlayerClosed = false
    private var screen = Screen.FULLSCREEN
    private var importing = false
    private var defaultPlaylistMode: String? = null
    /** 枢纽订阅状态、线路视图与别名表缓存（进程内共享，只读本地已持久化的服务端数据）。 */
    private lateinit var hubStore: com.kantv.app.catalog.HubSubscriptionStore
    private lateinit var hubRoutes: com.kantv.app.catalog.HubRouteRegistry
    private lateinit var hubAliasCache: com.kantv.app.catalog.ChannelAliasCache
    private val feedbackCollector = PlaybackFeedbackCollector()
    /** 当前回流附着对应的线路摘要；换线时用于判断是否需要切分记录。 */
    private var activeFeedbackUrlKey: String? = null
    /** 播放中刷新后备候选的节流闸门，见 [refreshPlaybackCandidates]。 */
    private val candidateRefreshThrottle = com.kantv.app.playback.CandidateRefreshThrottle()

    /** 官网整页播放观测到首帧时回流。 */
    private val webPlaybackFirstFrameListener = { sessionId: Long, generation: Long ->
        if (coordinator.acceptsOfficialWebResult(sessionId, generation)) {
            feedbackCollector.onFirstFrame()
        }
    }
    private var currentKernel: PlaybackKernel = PlaybackKernel.MEDIA3
    private val directionalKeyGate = TvDirectionalKeyGate()
    private var sourceMenu: PlaybackMenuOverlay? = null

    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(::importFromFile)
    }

    private val officialWebPlayer = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val routeSessionId = result.data?.getLongExtra(PlaybackRouteIntent.EXTRA_SESSION_ID, 0L) ?: 0L
        val routeGeneration = result.data?.getLongExtra(PlaybackRouteIntent.EXTRA_ROUTE_GENERATION, 0L) ?: 0L
        if (!coordinator.acceptsOfficialWebResult(routeSessionId, routeGeneration)) {
            return@registerForActivityResult
        }
        pendingPlayOnStart = null
        coordinator.stop()
        // 网页播放期间拉到的订阅在这里补应用：原来只有"回主页且原生播放进入 Idle/Failed"
        // 才补，用户一直用网页播放时服务端线路变更会一直不生效。
        applyDeferredHubSubscription()
        val offset = result.data?.getIntExtra("channelOffset", 0) ?: 0
        webPlayerClosed = true
        val chosenId = result.data?.getStringExtra("selectedChannelId")
        if (result.data?.getBooleanExtra(com.kantv.app.playback.PlaybackFallbackContract.RESULT_CHANNEL_FALLBACK, false) == true && chosenId != null) {
            // 播放宿主自愈全部失败 → 自动回到上一个能看的频道，不把用户留在黑屏上。
            // 只回退到"确实存在"的那个频道；找不到就回列表，避免盲选一个又失败造成来回切。
            val restored = channels.firstOrNull { it.id == chosenId }
            if (restored != null) {
                showStatus("这个频道暂时不可用\n已自动回到 ${restored.name}")
                play(restored)
            } else {
                showChannelGroups()
            }
            return@registerForActivityResult
        }
        if (chosenId != null) {
            val source = result.data?.getIntExtra("sourceIndex", -1)?.takeIf { index -> index >= 0 }
            playWhenChannelAvailable(chosenId, source, attempt = 0)
            return@registerForActivityResult
        }
        when (result.data?.getStringExtra("destination")) {
            "exit" -> finish()
            "settings" -> settingsPanel.showSettings()
            "guide" -> showGuide()
            else -> if (offset != 0) switchRelativeChannel(offset) else showChannelGroups()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.DEBUG) {
            debugDisablePixelCopy = intent.getBooleanExtra("debug_disable_pixel_copy", false)
            debugDirectHls = intent.getBooleanExtra("debug_direct_hls", false)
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
        controlsPanel = PlaybackControlsPanel(this, root, ui, controlsHost)
        settingsPanel = SettingsOverlayPanel(this, root, ui, settingsHost)
        searchPanel = ChannelSearchPanel(this, root, ui, searchHost)
        // 无感启动（2026-09-20）：本地频道目录在 Room 里，直接监听渲染即可；
        // 不再先显示"正在读取本地频道…"再等目录准备——两个流程并行，谁先好谁先上屏。

        // 枢纽：端点/token 走构建期注入；别名表与订阅状态只读本地缓存。
        repository = HubWiring.repository(this)
        hubStore = HubWiring.store(this)
        hubRoutes = HubRouteRegistry(hubStore)
        hubAliasCache = ChannelAliasStore.of(this)
        preferences = AppPreferences(this)
        // 无感启动（预热）：Gecko 预热要编译 WASM、抢 CPU/IO,若与首开通道同跑会拖慢首帧。
        // 延迟到首帧渲染后 500ms 再做(见 onFirstFrame);上次看的不是官网页则不预热。
        // 若上次看的是官网频道,稍后自动恢复/手动打开时直接接管热会话。
        // Tier 2 首帧回流：网页容器观测到画面推进时经进程级通知上报（PR4）。
        com.kantv.app.diagnostics.WebPlaybackNotifier.addListener(webPlaybackFirstFrameListener)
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
                com.kantv.app.playback.WebLivePlaybackEngine(AdaptivePlaybackEngine(
                    media3Factory = PlaybackEngineFactory {
                        Media3PlaybackEngine(this, playerView, debugDirectHls = debugDirectHls)
                    },
                    onKernelChanged = ::showPlaybackKernel,
                ))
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
                scope.launch { preferences.saveLastChannelId(channelId) }
                if (!prewarmScheduled) {
                    prewarmScheduled = true
                    // 预热让位首帧:出画 500ms 后再起后台 Gecko 预热。
                    playerView.postDelayed({ warmLastOfficialWebChannel() }, 500L)
                }
            },
            onOfficialWeb = ::launchOfficialWeb,
            hubFallbackRoute = { channelId ->
                // 契约 §3：本频道 routes 全部失败后，依次尝试服务端 fallback 与本地官网内嵌目录。
                hubRoutes.fallbackRouteForInternal(channelId).also { route ->
                    // 服务端下发的 fallback 若不在本地官网目录内，容器无法打开：本地留痕 + 上报 notice。
                    if (route == null && hubRoutes.unplayableServerFallbacks(channelId) > 0) {
                        com.kantv.app.catalog.HubProtocolNotices.record(
                            this,
                            com.kantv.app.catalog.HubNotice(
                                com.kantv.app.catalog.HubNotice.CODE_OTHER,
                                "server fallback url is not playable by the local web container",
                            ),
                        )
                    }
                }
            },
            onBlocked = { _, route ->
                PlaybackActivityFlag.release(nativePlaybackOwner)
                stopNativeDiagnostics(com.kantv.app.diagnostics.DiagnosticEntryKind.STOP)
                playerView.visibility = View.GONE
                val name = activeChannel?.name ?: route.channelId
                showStatus("$name\n${route.message}\n\n按确认键返回频道列表")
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
                if (request.hubUrlKey != activeFeedbackUrlKey) {
                    finishHubFeedback()
                    activeChannel?.let { beginHubFeedback(it, request) }
                }
            },
            onNativeSourceFailed = { request, kind ->
                if (request.hubUrlKey != null && request.hubUrlKey == activeFeedbackUrlKey) {
                    feedbackCollector.recordNativeFailure(kind)
                    finishHubFeedback()
                }
            },
        )

        coordinator.setPictureMode(PictureMode.FILL)
        // 目录准备（首次安装/版本升级时才真正做工作；平时是一次有界的本地读取）与
        // 频道列表渲染并行执行：列表能立刻出来，准备在后台静默完成。
        scope.launch {
            var catalogAttempt = 0
            while (true) {
                if (prepareCatalogStartup()) {
                    catalogPrepared = true
                    break
                }
                catalogAttempt++
                if (catalogAttempt == 1) {
                    showStatus("正在准备频道…\n首次启动需要一点时间，会自动重试。")
                }
                kotlinx.coroutines.delay(minOf(30_000L, 2_000L shl (catalogAttempt - 1).coerceAtMost(4)))
            }
        }
        scope.launch {
            repository.observeChannels().collectLatest { newChannels ->
                channels = com.kantv.app.catalog.ChannelDirectory.ordered(newChannels)
                if (!bootstrapped) {
                    bootstrapped = true
                    when {
                        channels.isNotEmpty() -> restoreLastChannel()
                        BuildConfig.DEV_PLAYLIST_URL.isNotBlank() -> importFromUrl(BuildConfig.DEV_PLAYLIST_URL)
                        // 首拍空列表不代表"没有频道"：目录可能还在后台准备。只有目录
                        // 准备完成后仍为空，才提示导入（避免首次安装闪现错误指引）。
                        catalogPrepared -> settingsPanel.showSettings("还没有频道，请先导入 M3U 播放源")
                        else -> Unit
                    }
                } else if (activeChannelId == null && channels.isNotEmpty() && !importing) {
                    restoreLastChannel()
                } else if (screen == Screen.GROUPS) {
                    // 启动期列表冻结（2026-09-20 无感启动）：订阅/目录后台更新时不让屏幕上的
                    // 列表跟着重排；数据照常进内存（播放候选是新的），渲染等用户按键后再刷。
                    if (!listRenderFrozen) showChannelGroups()
                } else if (screen == Screen.CHANNELS) {
                    if (!listRenderFrozen) showGroupChannels(browsePanel.currentGroupTitle)
                }
            }
        }
    }

    override fun onDestroy() {
        pendingPlayOnStart = null
        openingHandler.removeCallbacks(openingTick)
        if (::browsePanel.isInitialized) browsePanel.release()
        if (::searchPanel.isInitialized) searchPanel.release()
        com.kantv.app.diagnostics.WebPlaybackNotifier.removeListener(webPlaybackFirstFrameListener)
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

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // 内存吃紧时先释放预热会话（它本来就是"可有可无的加速"，绝不让看电视受影响）。
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            com.kantv.app.playback.WebPlaybackPreloader.release()
        }
    }

    override fun onStop() {
        activityStarted = false
        openingHandler.removeCallbacks(openingTick)
        if (BuildConfig.KANTV_DIAGNOSTICS) nativeDiagnostics.onAppBackgrounded()
        if (::coordinator.isInitialized) coordinator.pause()
        // 熄屏/切后台：冻结累计到此为止（暂停时长绝不算成冻结）。
        feedbackCollector.onWatchingStopped()
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        activityStarted = true
        com.kantv.app.update.LanUpdateManager.scheduleForegroundAutoUpdate(this)
        if (BuildConfig.KANTV_DIAGNOSTICS) nativeDiagnostics.onAppForegrounded()
        scope.launch { com.kantv.app.catalog.PlaylistRefreshScheduler.ensureScheduled(this@MainActivity) }
        val pending = pendingPlayOnStart
        pendingPlayOnStart = null
        if (pending != null && coordinator.isSelectionPending(pending.selection)) {
            play(pending.channel, pending.sourceIndex)
        } else if (::coordinator.isInitialized) {
            coordinator.resume()
        }
        // 回到前台继续累计"用户在看"的墙钟（无活跃附着时收集器内部直接忽略）。
        feedbackCollector.onWatchingStarted()
        openingHandler.removeCallbacks(openingTick)
        if (currentPlaybackState is PlaybackUiState.Loading) openingHandler.post(openingTick)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (sourceMenu?.isShowing == true) {
            return if (sourceMenu?.handleKey(event) == true) true else super.dispatchKeyEvent(event)
        }
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && bootstrapped) settingsPanel.showMenu()
            return true
        }
        // 硬件搜索键：必须先于启动期列表冻结判定，绝不吞掉用户的搜索键。
        if (event.keyCode == KeyEvent.KEYCODE_SEARCH) {
            // 已在搜索页：不重复重建、不清空当前输入。
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && bootstrapped && screen != Screen.SEARCH) {
                showSearch(Screen.FULLSCREEN)
            }
            return true
        }
        if (::searchPanel.isInitialized && searchPanel.isShowing) {
            if (searchPanel.handleKey(event)) return true
            return super.dispatchKeyEvent(event)
        }
        val guardedDirectional = event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT) &&
            screen in setOf(Screen.FULLSCREEN, Screen.GROUPS, Screen.CHANNELS)
        if (event.action == KeyEvent.ACTION_UP && guardedDirectional) {
            directionalKeyGate.release(event.keyCode)
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        // 启动期列表冻结：用户第一次按键即解冻，并立刻把列表刷新到最新数据。
        if (listRenderFrozen) {
            listRenderFrozen = false
            // 整表构建不压在按键路径上:解冻只记标记,列表刷新推迟到下一帧。
            // 浏览页的解冻键只解冻不移动，避免旧列表移动后重建又拉回锚点。
            // 菜单、设置等页面没有这次列表重建，继续处理原按键。
            val thawScreen = screen
            window.decorView.post {
                if (screen != thawScreen) return@post
                when (thawScreen) {
                    Screen.GROUPS -> showChannelGroups()
                    Screen.CHANNELS -> showGroupChannels(browsePanel.currentGroupTitle)
                    else -> Unit
                }
            }
            if (thawScreen !in setOf(Screen.MENU, Screen.SETTINGS, Screen.OFFICIAL_SITES, Screen.OFFICIAL_CHANNELS) && event.keyCode in setOf(
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
                )
            ) {
                return true
            }
        }
        if (event.keyCode == KeyEvent.KEYCODE_BACK) return handleBack()
        if (browseDecision(event.keyCode) == ChannelBrowseNav.Decision.MOVE_FOCUS) {
            if (browsePanel.moveVerticalFocus(if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1)) return true
        }

        // 频道列表里右键 = 直接看（无感：不再要求"再按一次确认"）；长按右键才展开信息面板。
        // 必须放在 guardedDirectional 之前：长按产生的 repeat 事件会被那道闸门吞掉。
        if (screen == Screen.CHANNELS && event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            val decision = browseDecision(event.keyCode, event.repeatCount)
            (currentFocus?.tag as? ChannelEntity)?.let { channel ->
                when (decision) {
                    ChannelBrowseNav.Decision.PLAY -> play(channel)
                    ChannelBrowseNav.Decision.SHOW_ACTIONS -> showChannelActions(channel)
                    else -> Unit
                }
            }
            return true
        }
        if (guardedDirectional && !directionalKeyGate.shouldHandleDown(event.keyCode, event.repeatCount)) return true
        when (browseDecision(event.keyCode, event.repeatCount)) {
            ChannelBrowseNav.Decision.OPEN_FOCUSED_GROUP -> {
                currentFocus?.takeIf { it.tag is ChannelBrowsePanel.GroupTarget }?.performClick()
                return true
            }
            ChannelBrowseNav.Decision.OPEN_SEARCH -> {
                currentFocus?.takeIf { it.tag is ChannelBrowsePanel.SearchTarget }?.performClick()
                return true
            }
            ChannelBrowseNav.Decision.CONSUME -> return true
            ChannelBrowseNav.Decision.RETREAT -> {
                showChannelGroups()
                return true
            }
            ChannelBrowseNav.Decision.DISMISS -> {
                resumeTelevision()
                return true
            }
            else -> Unit
        }
        if (screen == Screen.FULLSCREEN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER,
                KeyEvent.KEYCODE_DPAD_LEFT,
                -> {
                    showCurrentChannelList()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    switchRelativeChannel(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    switchRelativeChannel(1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    controlsPanel.showControls()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleBack(): Boolean {
        when (screen.browsePage()?.let { browsePanel.retreat(it) }) {
            ChannelBrowseNav.Retreat.BROWSE_GROUPS -> {
                showChannelGroups()
                return true
            }
            ChannelBrowseNav.Retreat.BROWSE_CHANNELS -> {
                showGroupChannels(browsePanel.currentGroupTitle)
                return true
            }
            ChannelBrowseNav.Retreat.RETURN_TO_SEARCH -> {
                showSearch(searchOrigin, browsePanel.guideSearchChannelId)
                return true
            }
            ChannelBrowseNav.Retreat.DISMISS -> {
                resumeTelevision()
                return true
            }
            ChannelBrowseNav.Retreat.LEAVE_SEARCH -> {
                leaveSearch()
                return true
            }
            null -> Unit
        }
        when (screen) {
            Screen.TRACKS -> controlsPanel.showControls()
            Screen.STREAM_INFO -> controlsPanel.showControls()
            Screen.CONTROLS -> resumeTelevision()
            Screen.SETTINGS -> if (activeChannelId == null) settingsPanel.showMenu() else resumeTelevision()
            Screen.SUBSCRIPTIONS -> settingsPanel.showSettings()
            Screen.OFFICIAL_SITES -> settingsPanel.showSettings()
            Screen.OFFICIAL_CHANNELS -> if (importing) showStatus("正在添加，请稍候…") else settingsPanel.showOfficialSites()
            Screen.MENU -> resumeTelevision()
            Screen.FULLSCREEN -> settingsPanel.showMenu()
            // GROUPS/CHANNELS/GUIDE 已在上方的回退链分支处理。
            else -> Unit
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
            setTextColor(WHITE)
            textSize = 24f
            gravity = Gravity.CENTER
            setPadding(ui.dp(28))
            background = ui.rounded(0xCC101216.toInt(), 18)
            visibility = View.GONE
        }
        root.addView(playerView, match())
        root.addView(
            status,
            FrameLayout.LayoutParams(ui.dp(560), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
        setContentView(root)
    }

    private fun showPlaybackKernel(kernel: PlaybackKernel) {
        currentKernel = kernel
        playerView.visibility = View.VISIBLE
    }

    /**
     * 播放状态变化的统一入口：
     * 1. 维护跨线程的「正在播放」标志（契约 §6：播放中不得应用新订阅）；
     * 2. 驱动枢纽回流采集（首帧 / 停帧 / 失败）；
     * 3. 播放停止后补应用播放期间拉取到的订阅。
     */
    private fun handlePlaybackStateChanged(state: PlaybackUiState) {
        when (state) {
            is PlaybackUiState.Loading -> {
                PlaybackActivityFlag.acquire(nativePlaybackOwner)
                feedbackCollector.onStallEnded()
                feedbackCollector.onWatchingStarted()
            }
            is PlaybackUiState.Recovering -> {
                PlaybackActivityFlag.acquire(nativePlaybackOwner)
                // 既有帧进度门 / 停帧检测驱动的恢复动作，等价于一次停帧。
                feedbackCollector.onStallStarted()
                feedbackCollector.onWatchingStarted()
                // 自愈期间刷新后备候选：不打断当前播放，让下一次切线/重载用上最新阵容
                // （枢纽中途修好或换线时，整场沿用开播阵容会一直停在坏线上）。
                // 自愈成功的短缓冲到不了这里，那条节奏由 onRebufferCounted 走同一入口。
                refreshPlaybackCandidates()
            }
            is PlaybackUiState.Failed -> {
                PlaybackActivityFlag.release(nativePlaybackOwner)
                feedbackCollector.recordNativeFailure(state.kind)
                finishHubFeedback()
                applyDeferredHubSubscription()
            }
            is PlaybackUiState.Idle -> {
                PlaybackActivityFlag.release(nativePlaybackOwner)
                feedbackCollector.onWatchingStopped()
                finishHubFeedback()
                applyDeferredHubSubscription()
            }
            else -> {
                PlaybackActivityFlag.acquire(nativePlaybackOwner)
                feedbackCollector.onStallEnded()
                feedbackCollector.onWatchingStarted()
            }
        }
        renderPlaybackState(state)
    }

    /** 播放期间拉取到的订阅在停止后补应用（不打断播放，也不丢弃结果）。 */
    private fun applyDeferredHubSubscription() {
        scope.launch {
            runCatching {
                HubSubscriptionCoordinator(
                    store = hubStore,
                    client = HubSubscriptionClient(
                        endpoint = com.kantv.app.catalog.HubConfig.read(this@MainActivity).endpoint,
                        identity = com.kantv.app.diagnostics.HubFeedbackIdentity.of(this@MainActivity),
                    ),
                    sink = repository,
                    aliasCache = hubAliasCache,
                    onProtocolNote = { notice ->
                        com.kantv.app.catalog.HubProtocolNotices.record(this@MainActivity, notice)
                    },
                    // P0-2 方案 C：服务端名单指纹变化 = url_key 语义切换（陈旧 key 已全表重算后投递）。
                    // 只留痕不动作：枢纽链路 url_key 全部来自服务端 payload，指纹在 signed_params 内，
                    // ETag 随之变化，下一次刷新必拉取新 payload 自愈。
                    onSignedParamsFingerprintChange = { previous, current ->
                        android.util.Log.i(
                            "KanTvHub",
                            "signed_params fingerprint changed: $previous -> $current; " +
                                "server url_key semantics switched, next refresh re-fetches payload",
                        )
                    },
                ).applyDeferredIfAny(playbackActive = PlaybackActivityFlag::isActive)
            }
        }
    }

    /**
     * 用最新阵容刷新后备候选。
     *
     * 只更新候选集合，不动正在播放的那条线路：契约要求播放中不得打断；
     * 而"枢纽修好/换线后能跟上"是本机体验问题，属于播放侧职责。
     *
     * 两个调用点共用这一个入口：恢复状态（既有）与每次计入的缓冲区间（自愈成功的短缓冲
     * 不进恢复状态，只有这个入口能看见）。读取要重新解密线路并重建候选列表，所以
     * 先过 [candidateRefreshThrottle] 再进协程，窗口内的缓冲事件不读库。
     */
    private fun refreshPlaybackCandidates() {
        val channelId = activeChannelId?.takeIf { it.isNotEmpty() } ?: return
        if (!::coordinator.isInitialized) return
        val selection = coordinator.currentSelectionToken()?.takeIf { it.channelId == channelId } ?: return
        if (!candidateRefreshThrottle.shouldRefresh(SystemClock.elapsedRealtime())) return
        scope.launch {
            val channel = channels.firstOrNull { it.id == channelId } ?: return@launch
            val fresh = runCatching { repository.playbackRequests(channel.id) }.getOrNull() ?: return@launch
            if (fresh.isNotEmpty()) coordinator.updateCandidates(selection, fresh)
        }
    }

    /** 开始一条枢纽线路的回流采集；非枢纽线路不采集（无法归因，也不上报）。 */
    private fun beginHubFeedback(channel: ChannelEntity, request: PlaybackRequest) {
        val route = request.hubRoute ?: return
        val urlKey = request.hubUrlKey ?: return
        activeFeedbackUrlKey = urlKey
        feedbackCollector.begin(
            com.kantv.app.diagnostics.FeedbackSessionKey(
                channelId = channel.tvgId ?: channel.id,
                urlKey = urlKey,
                route = route,
                engine = when {
                    route == "web-embed" -> com.kantv.app.catalog.FeedbackEngine.WEB_EMBED
                    else -> com.kantv.app.catalog.FeedbackEngine.MEDIA3
                },
            ),
        )
    }

    /** 结束采集并入队；失败立即上报、成功延迟聚合（不占前台）。 */
    private fun finishHubFeedback() {
        activeFeedbackUrlKey = null
        val result = feedbackCollector.finish() ?: return
        HubFeedbackQueues.get(this).results.enqueue(result)
        com.kantv.app.diagnostics.HubFeedbackUploadWorker.schedule(this)
    }

    private suspend fun restoreLastChannel() = restoreChannel(preferences.lastChannelId())

    private fun restoreChannel(last: String?) {
        val channel = channels.firstOrNull { it.id == last }
        if (channel == null) {
            showChannelGroups()
            return
        }
        play(channel)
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
                revision = com.kantv.app.catalog.OfficialCatalogRevision.current,
                hasChannels = { repository.hasChannels() },
                // ensureOfficialWebChannels() itself runs the identity-safe variant dedupe, so
                // old duplicates converge with every source and the earliest position preserved.
                ensureOfficial = { repository.ensureOfficialWebChannels(); Unit },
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
                        // 无感启动：已有本地频道时，后台目录更新不再弹"正在更新本机频道目录"；
                        // 只有真正的首次安装（本地无频道）才提示。
                        if (screen == Screen.FULLSCREEN && (firstInstall || channels.isEmpty())) {
                            showStatus(if (firstInstall)
                                "首次准备频道…\n完成后会保存在本机，以后直接读取。"
                                else "正在更新本机频道目录…\n仅目录变化时需要处理，请稍候。")
                        }
                    }
                },
            )
            // A reused catalogue may still contain old duplicates. Official installation
            // already ran the same merge in its transaction.
            if (!bootstrapResult.updatedOfficial) repository.dedupeNameVariants()
            if (BuildConfig.DEBUG) runCatching {
                java.io.File(filesDir, "catalog-startup-state.json").writeText(org.json.JSONObject()
                    .put("catalogPreparationMs", SystemClock.elapsedRealtime() - catalogStartedAt)
                    .put("reusedLocal", bootstrapResult.reusedLocal)
                    .put("updatedOfficial", bootstrapResult.updatedOfficial)
                    .put("checkedBundled", bootstrapResult.checkedBundled).toString())
            }
            defaultPlaylistMode = repository.defaultPlaylistMode()
            true
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            false
        }
    }

    /**
     * 播放宿主返回的频道若当前列表里还没有（导入/刷新竞态、或频道刚被重命名合并），
     * 原先会静默什么都不做，用户停在黑屏上。这里改为短时自动重试，仍找不到才给一次提示。
     */
    private fun playWhenChannelAvailable(channelId: String, sourceIndex: Int?, attempt: Int) {
        val channel = channels.firstOrNull { it.id == channelId }
        if (channel != null) {
            play(channel, sourceIndex)
            return
        }
        val retryDelaysMs = longArrayOf(400L, 1_200L, 2_500L)
        if (attempt >= retryDelaysMs.size) {
            showStatus("这个频道暂时不可用，正在回到频道列表…")
            scope.launch {
                kotlinx.coroutines.delay(2_500L)
                if (!isFinishing) showChannelGroups()
            }
            return
        }
        if (attempt == 0) showStatus("正在准备这个频道…")
        scope.launch {
            kotlinx.coroutines.delay(retryDelaysMs[attempt])
            if (!isFinishing) playWhenChannelAvailable(channelId, sourceIndex, attempt + 1)
        }
    }

    private fun play(channel: ChannelEntity, sourceIndex: Int? = null) {
        pendingPlayOnStart = null
        stopNativeDiagnostics(com.kantv.app.diagnostics.DiagnosticEntryKind.STOP)
        val selection = coordinator.beginSelection(channel.id)
        finishHubFeedback()
        // 记住"上一个正在看的频道"，供播放宿主自愈失败时自动回退（无感：不把用户丢在黑屏上）。
        // 前台恢复时会为同一频道重新读库，保留第一次选择时记下的回退频道。
        if (activeChannelId != channel.id) previousChannelIdForFallback = activeChannelId
        activeChannelId = channel.id
        activeChannel = channel
        firstChannelOpening = !openedChannels.getBoolean(channel.id, false)
        webPlayerClosed = false
        showFullscreen()
        showStatus(if (firstChannelOpening) "${channel.name}\n首次打开，正在读取频道并选择播放方式…" else "${channel.name}\n正在连接频道…")
        scope.launch {
            val requests = withContext(Dispatchers.IO) { repository.playbackRequests(channel.id) }
            if (isFinishing || isDestroyed || !coordinator.isSelectionPending(selection)) return@launch
            if (!activityStarted) {
                pendingPlayOnStart = PendingPlay(selection, channel, sourceIndex)
                return@launch
            }
            val routeSession = coordinator.selectCatalogSource(selection, requests, sourceIndex) ?: return@launch
            val selected = sourceIndex?.let(requests::getOrNull) ?: requests.firstOrNull()
            val started = (routeSession.route as? PlaybackRoute.Native)?.requests?.firstOrNull() ?: selected
            if (started != null && started.hubUrlKey != activeFeedbackUrlKey) {
                beginHubFeedback(channel, started)
            }
            if (routeSession.route is PlaybackRoute.Native) {
                beginNativeDiagnostics()
            }
        }
    }

    private fun launchOfficialWeb(session: RouteSession, route: PlaybackRoute.OfficialWeb) {
        android.util.Log.i("KanTvRoute", "launchOfficialWeb provider=${route.page.provider}")
        PlaybackActivityFlag.release(nativePlaybackOwner)
        finishHubFeedback()
        stopNativeDiagnostics(com.kantv.app.diagnostics.DiagnosticEntryKind.STOP)
        playerView.visibility = View.GONE
        if (screen != Screen.FULLSCREEN) {
            webPlayerClosed = true
            coordinator.stop()
            return
        }
        // 2026-09-15：WebView 宿主已删除，官网页只剩 GeckoView 一条路；
        val target = GeckoMirrorLiveActivity::class.java
        officialWebPlayer.launch(android.content.Intent(this, target)
            .putExtra("pageUrl", route.page.url)
            .putExtra("channelId", route.channelId)
            .putExtra("channelTvgId", route.page.tvgId)
            .putExtra(PlaybackRouteIntent.EXTRA_SESSION_ID, session.sessionId)
            .putExtra(PlaybackRouteIntent.EXTRA_ROUTE_GENERATION, session.routeGeneration)
            .putExtra(com.kantv.app.playback.PlaybackFallbackContract.EXTRA_PREVIOUS_CHANNEL_ID, previousChannelIdForFallback)
            // 从未登录过这个官网时，进入"登录阶段"呈现：不做 CSS 铺满，让整页可见，
            // 用户才扫得到二维码。登录成功后这条就不再传，恢复既定呈现策略。
            .putExtra(
                com.kantv.app.playback.GeckoPresentationMode.EXTRA_LOGIN_PENDING,
                com.kantv.app.playback.OfficialWebLoginPolicy.needsFirstYicaiLogin(
                    route.page.provider,
                    getSharedPreferences(
                        com.kantv.app.playback.OfficialWebLoginPolicy.PREFS,
                        MODE_PRIVATE,
                    ).getLong(com.kantv.app.playback.OfficialWebLoginPolicy.KEY_VERIFIED_AT, 0L),
                ),
            ))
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

    private fun switchRelativeChannel(offset: Int) {
        if (channels.isEmpty()) return
        val currentIndex = channels.indexOfFirst { it.id == activeChannelId }.takeIf { it >= 0 } ?: 0
        val targetIndex = (currentIndex + offset).mod(channels.size)
        play(channels[targetIndex])
    }

    private fun renderPlaybackState(state: PlaybackUiState) {
        val previousState = currentPlaybackState
        currentPlaybackState = state
        if (BuildConfig.KANTV_DIAGNOSTICS) nativeDiagnostics.onPlaybackUiStateChanged(state, previousState)
        openingHandler.removeCallbacks(openingTick)
        if (state !is PlaybackUiState.Loading && state !is PlaybackUiState.Recovering) openingChannelId = null
        if (screen != Screen.FULLSCREEN) {
            status.visibility = View.GONE
            return
        }
        when (state) {
            PlaybackUiState.Idle -> showStatus("请选择频道")
            is PlaybackUiState.Loading -> {
                if (openingChannelId != state.channelId) {
                    openingChannelId = state.channelId
                    openingStartedMs = SystemClock.elapsedRealtime()
                }
                if (screen == Screen.FULLSCREEN) showOpeningStatus(state)
                openingHandler.postDelayed(openingTick, 1_000)
            }
            is PlaybackUiState.Buffering -> showStatus("正在缓冲，请稍候…\n可按上下键换台，菜单键打开主菜单。")
            is PlaybackUiState.Ready -> status.visibility = View.GONE
            is PlaybackUiState.Recovering -> showStatus("信号波动，正在自动恢复 ${state.attempt}/2…")
            is PlaybackUiState.Failed -> showStatus(
                if (state.autoRetryInMs != null) "${if (state.kind == PlaybackErrorKind.OFFLINE) "网络已断开" else "频道信号暂不可用"}，约 ${state.autoRetryInMs / 1000} 秒后自动再试\n也可按确认键选择其他频道"
                else failureMessage(state.kind),
            )
        }
    }

    private fun showOpeningStatus(state: PlaybackUiState.Loading) {
        val seconds = ((SystemClock.elapsedRealtime() - openingStartedMs) / 1000).coerceAtLeast(0)
        val name = channels.firstOrNull { it.id == state.channelId }?.name ?: "当前频道"
        val stage = when (state.stage) {
            OpeningStage.CONNECTING -> "正在连接频道…"
            OpeningStage.PREPARING -> "正在准备画面…"
            OpeningStage.TRYING_ALTERNATIVE -> "正在尝试其他播放方式…"
        }
        val hint = when {
            seconds >= 25 -> "信号准备较慢，播放器会自动尝试恢复。\n也可按上下键换台。"
            seconds >= 8 -> "这个频道打开较慢，请再等一会儿。\n无需重复按键。"
            else -> "画面出来后会自动播放，请稍候。"
        }
        val firstHint = if (firstChannelOpening) "首次打开，正在自动选择播放配置。\n" else ""
        showStatus("$name\n$firstHint$stage\n已等候 $seconds 秒\n$hint")
    }

    private fun failureMessage(kind: PlaybackErrorKind): String = when (kind) {
        PlaybackErrorKind.OFFLINE -> "网络暂不可用，请检查网络连接"
        PlaybackErrorKind.AUTHORIZATION -> "频道暂时无法授权播放"
        PlaybackErrorKind.UNSUPPORTED_FORMAT -> "此频道格式暂不支持"
        PlaybackErrorKind.DECODER -> "画面无法持续播放，已尝试切换播放方式"
        else -> "频道暂时无法播放 · 确认键可选择其他频道"
    }

    private fun showCurrentChannelList() {
        val current = currentChannel()
        val landing = ChannelBrowseNav.landing(
            current?.let { ChannelBrowseNav.CurrentChannel(com.kantv.app.catalog.ChannelDirectory.category(it)) },
        )
        when (landing) {
            ChannelBrowseNav.Landing.BrowseGroups -> showChannelGroups()
            is ChannelBrowseNav.Landing.BrowseChannels -> showGroupChannels(landing.group)
        }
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

    private fun Screen.browsePage(): ChannelBrowseNav.Page? = when (this) {
        Screen.GROUPS -> ChannelBrowseNav.Page.GROUPS
        Screen.CHANNELS -> ChannelBrowseNav.Page.CHANNELS
        Screen.GUIDE -> ChannelBrowseNav.Page.GUIDE
        Screen.SEARCH -> ChannelBrowseNav.Page.SEARCH
        else -> null
    }

    /** 浏览页键位判定委托给纯状态机；非浏览页或非方向/返回键返回 null（不拦截）。 */
    private fun browseDecision(keyCode: Int, repeatCount: Int = 0): ChannelBrowseNav.Decision? {
        val page = screen.browsePage() ?: return null
        val key = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> ChannelBrowseNav.Key.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> ChannelBrowseNav.Key.DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> ChannelBrowseNav.Key.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> ChannelBrowseNav.Key.RIGHT
            KeyEvent.KEYCODE_BACK -> ChannelBrowseNav.Key.BACK
            else -> return null
        }
        return ChannelBrowseNav.decideKey(
            page = page,
            key = key,
            repeatCount = repeatCount,
            focusIsChannel = currentFocus?.tag is ChannelEntity,
            focusIsGroup = currentFocus?.tag is ChannelBrowsePanel.GroupTarget,
            focusIsSearch = currentFocus?.tag is ChannelBrowsePanel.SearchTarget,
        )
    }

    /** 浏览渲染层的宿主回调：渲染只经此通信，播放/换源/导航动作仍在宿主侧。 */
    private val browseHost = object : ChannelBrowsePanel.Host {
        override fun channels(): List<ChannelEntity> = this@MainActivity.channels
        override fun currentChannel(): ChannelEntity? = this@MainActivity.currentChannel()
        override fun play(channel: ChannelEntity, sourceIndex: Int?) =
            this@MainActivity.play(channel, sourceIndex)
        override fun showChannelSources(channel: ChannelEntity) =
            this@MainActivity.showChannelSources(channel)
        override fun showGroupChannels(groupTitle: String?) =
            this@MainActivity.showGroupChannels(groupTitle)
        override fun showSettings() = settingsPanel.showSettings()
        override fun notifyProgrammeUnavailable(message: String) {
            Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
        }
        override suspend fun loadEpg(refs: List<EpgChannelRef>) = epgRepository.load(refs)
        override fun dismissBrowse() = resumeTelevision()
        override fun showSearch() = this@MainActivity.showSearch(Screen.GROUPS)
    }

    /** 搜索面板宿主：播放、换源、节目单与别名/画质来源全部复用既有实现。 */
    private val searchHost = object : ChannelSearchPanel.Host {
        override fun channels(): List<ChannelEntity> = this@MainActivity.channels
        override fun currentChannel(): ChannelEntity? = this@MainActivity.currentChannel()
        override fun play(channel: ChannelEntity, sourceIndex: Int?) =
            this@MainActivity.play(channel, sourceIndex)
        override fun showChannelActions(channel: ChannelEntity) =
            this@MainActivity.showChannelActions(channel)
        override fun dismissSearch() = leaveSearch()
        override suspend fun loadEpg(refs: List<EpgChannelRef>) = epgRepository.load(refs)
        override fun qualityBadge(channelId: String): String? =
            hubRoutes.hubBadgeLabel(channelId)
        override fun aliasTable() = hubAliasCache.current()
        override fun serverChannelId(channelId: String): String? =
            hubRoutes.serverChannelIdForInternal(channelId)
    }

    private fun showSearch(origin: Screen, restoreChannelId: String? = null) {
        clearOverlay()
        searchOrigin = origin
        screen = Screen.SEARCH
        searchPanel.show(restoreChannelId)
    }

    /** 返回键：从搜索回到来源页（GROUPS 进则回 GROUPS，菜单/全屏进则回全屏）。 */
    private fun leaveSearch() {
        val origin = searchOrigin
        searchPanel.hide()
        if (origin == Screen.GROUPS) {
            clearOverlay()
            screen = Screen.GROUPS
            browsePanel.showGroups(resetGroupMemory = false)
        } else {
            resumeTelevision()
        }
    }

    private fun showChannelGroups() {
        pendingPlayOnStart = null
        val fromBrowseDepth = screen in setOf(Screen.CHANNELS, Screen.GUIDE)
        clearOverlay()
        screen = Screen.GROUPS
        browsePanel.showGroups(resetGroupMemory = !fromBrowseDepth)
    }

    private fun showGroupChannels(groupTitle: String?) {
        clearOverlay()
        screen = Screen.CHANNELS
        browsePanel.showChannels(groupTitle)
    }

    private fun showChannelSources(channel: ChannelEntity) {
        val menuGeneration = sourceMenu?.generation
        val origin = screen
        scope.launch {
            val requests = withContext(Dispatchers.IO) { repository.playbackRequests(channel.id) }
            // CONTROLS：观看中从播放控制面板进入换源。
            if (menuGeneration != sourceMenu?.generation) return@launch
            if (isFinishing || !activityStarted || origin != screen ||
                screen !in setOf(Screen.CHANNELS, Screen.GUIDE, Screen.CONTROLS, Screen.SEARCH) ||
                requests.isEmpty()
            ) return@launch
            val activeUri = coordinator.activeRequest()?.takeIf { it.channelId == channel.id }?.uri
            val labels = ChannelSourceLabels.labelsForRequests(requests, activeUri)
            val overlay = sourceMenu ?: PlaybackMenuOverlay(this@MainActivity, root).also { sourceMenu = it }
            overlay.show(
                "${channel.name} · 选择播放来源",
                "确认立即切换 · 当前使用的来源已标 ✓",
                labels.mapIndexed { index, label -> PlaybackMenuAction(label) { play(channel, index) } },
            )
        }
    }

    private fun showChannelActions(channel: ChannelEntity) {
        val overlay = sourceMenu ?: PlaybackMenuOverlay(this, root).also { sourceMenu = it }
        overlay.show(
            channel.name,
            "确定看这个频道吗？也可以查看节目单或选择播放来源。",
            listOf(
                PlaybackMenuAction("看这个频道") { play(channel) },
                PlaybackMenuAction("查看节目单") { showChannelGuide(channel) },
                PlaybackMenuAction("选择播放来源", opensSubmenu = true) { showChannelSources(channel) },
            ),
        )
    }

    private val controlsHost = object : PlaybackControlsPanel.Host {
        override fun open(page: PlaybackControlsPanel.Page) {
            clearOverlay()
            screen = when (page) {
                PlaybackControlsPanel.Page.CONTROLS -> Screen.CONTROLS
                PlaybackControlsPanel.Page.TRACKS -> Screen.TRACKS
                PlaybackControlsPanel.Page.STREAM_INFO -> Screen.STREAM_INFO
            }
        }

        override fun snapshot(): PlaybackDiagnosticSnapshot? = diagnostics.currentSnapshot()
        override fun activeChannelName() = channels.firstOrNull { it.id == activeChannelId }?.name
        override fun currentChannel() = this@MainActivity.currentChannel()
        override fun showChannelSources(channel: ChannelEntity) = this@MainActivity.showChannelSources(channel)
        override fun selectTrack(sessionId: Long, kind: PlaybackTrackKind, id: String?) =
            coordinator.selectTrack(sessionId, kind, id)
        override fun onAudioTrackSelected(sessionId: Long) = nativeDiagnostics.onAudioTrackSelected(sessionId)
        override fun reportBadSource() = nativeDiagnostics.reportBadSource()
        override fun showFullscreen() = this@MainActivity.showFullscreen()
    }

    private val settingsHost = object : SettingsOverlayPanel.Host {
        override val hasActiveChannel get() = activeChannelId != null
        override val importing get() = this@MainActivity.importing
        override val defaultPlaylistMode get() = this@MainActivity.defaultPlaylistMode

        override fun open(page: SettingsOverlayPanel.Page) {
            clearOverlay()
            screen = when (page) {
                SettingsOverlayPanel.Page.MENU -> Screen.MENU
                SettingsOverlayPanel.Page.SETTINGS -> Screen.SETTINGS
                SettingsOverlayPanel.Page.OFFICIAL_SITES -> Screen.OFFICIAL_SITES
                SettingsOverlayPanel.Page.OFFICIAL_CHANNELS -> Screen.OFFICIAL_CHANNELS
                SettingsOverlayPanel.Page.SUBSCRIPTIONS -> Screen.SUBSCRIPTIONS
            }
        }

        override fun resumeTelevision() = this@MainActivity.resumeTelevision()
        override fun showCurrentChannelList() = this@MainActivity.showCurrentChannelList()
        override fun showSearch() = this@MainActivity.showSearch(Screen.MENU)
        override fun showStatus(text: String) = this@MainActivity.showStatus(text)
        override fun importFromUrl(url: String) = this@MainActivity.importFromUrl(url)
        override fun chooseFile() {
            filePicker.launch(arrayOf("audio/x-mpegurl", "application/x-mpegurl", "text/plain", "*/*"))
        }

        override fun addOfficialChannels(pages: List<SupportedWebLivePage>) = this@MainActivity.addOfficialChannels(pages)
        override fun installUpdate(onProgress: (String) -> Unit) {
            com.kantv.app.update.LanUpdateManager.downloadAndInstall(
                this@MainActivity,
                callback = { status -> showSettingsResult(status) },
                onProgress = onProgress,
            )
        }

        override fun requestRefresh() {
            com.kantv.app.catalog.PlaylistRefreshScheduler.requestRefresh(this@MainActivity, force = true)
        }
    }

    private fun showGuide() = showChannelGroups()

    private fun showChannelGuide(channel: ChannelEntity) {
        val fromSearch = screen == Screen.SEARCH
        clearOverlay()
        screen = Screen.GUIDE
        browsePanel.showGuide(channel, fromSearch) { handleBack() }
    }

    private fun showSettingsResult(message: String, origin: Screen = Screen.SETTINGS) {
        if (screen == origin && (origin == Screen.SETTINGS || origin == Screen.OFFICIAL_CHANNELS)) {
            settingsPanel.showSettings(message)
        } else {
            if (screen == Screen.FULLSCREEN) renderPlaybackState(currentPlaybackState)
            else status.visibility = View.GONE
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun addOfficialChannels(pages: List<SupportedWebLivePage>) {
        if (importing) return
        val origin = screen
        importing = true
        showStatus("正在添加官网频道…")
        scope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { repository.addOfficialWebPages(pages) } }
            importing = false
            result.onSuccess { added ->
                showSettingsResult("已添加或保留 ${added.size} 个官网频道，重复频道已合并；当前播放不变", origin)
            }.onFailure { showSettingsResult("添加未完成，本批频道未写入，请重试", origin) }
        }
    }

    /** 首帧后调度一次的官网页预热：仅当上次看的是官网频道时才启动。 */
    private fun warmLastOfficialWebChannel() {
        scope.launch {
            val lastId = preferences.lastChannelId()
            // 存的是频道表主键（StableChannelId），不是 tvgId：必须按主键口径解析。
            val page = com.kantv.app.playback.OfficialWebChannelCatalog.pageForStoredChannelId(lastId)
            if (page != null) {
                com.kantv.app.playback.WebPlaybackPreloader.warm(this@MainActivity, page.url)
            }
        }
    }

    /** 已配置枢纽时首次导入通用订阅；未配对的通用构建不发起请求。 */
    private suspend fun ensureDefaultNasSubscription() {
        val endpoint = com.kantv.app.catalog.HubConfig.read(this).endpoint
        if (!com.kantv.app.catalog.HubEndpointPolicy.validEndpoint(endpoint)) return
        val prefs = getSharedPreferences("kantv_catalog_defaults", MODE_PRIVATE)
        if (prefs.getBoolean("default_m3u_applied", false)) return
        val url = endpoint.trimEnd('/') + "/live.m3u"
        runCatching {
            val refreshStartedAtMs = System.currentTimeMillis()
            val text = withContext(Dispatchers.IO) { PlaylistLoader().fromUrl(url) }
            repository.import(text, url, refreshStartedAtMs)
        }
        val expectedId = Hashing.sha256Hex(url.toByteArray(Charsets.UTF_8))
        val saved = repository.subscriptions().firstOrNull { it.id == expectedId }
        if (saved?.lastSuccessAtMs != null) {
            prefs.edit { putBoolean("default_m3u_applied", true) }
        }
    }

    private fun importFromUrl(url: String) {
        if (importing) return
        val origin = screen
        when (val address = OfficialWebsiteCatalog.resolve(url)) {
            is OfficialWebsiteCatalog.Address.Directory -> { settingsPanel.showOfficialChannels(address.site); return }
            is OfficialWebsiteCatalog.Address.Rejected -> { showSettingsResult(address.message, origin); return }
            is OfficialWebsiteCatalog.Address.Channel -> {
                if (address.page in com.kantv.app.playback.OfficialWebChannelCatalog.installedPages) {
                    addOfficialChannels(listOf(address.page))
                    return
                }
                // Keep the pre-existing, manually imported legacy TVB single-page path.
                importing = true
                showStatus("正在添加直播频道…")
                scope.launch {
                    val result = runCatching {
                        withContext(Dispatchers.IO) { repository.addWebLivePage(address.page.url) }
                    }
                    importing = false
                    result.onSuccess { channel ->
                        showSettingsResult("已添加 ${channel.name}；当前播放不变", origin)
                    }.onFailure { showSettingsResult("添加失败，请检查直播网页地址", origin) }
                }
                return
            }
            OfficialWebsiteCatalog.Address.Other -> Unit
        }
        importing = true
        showStatus("正在导入频道…")
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val refreshStartedAtMs = System.currentTimeMillis()
                    val text = PlaylistLoader().fromUrl(url)
                    repository.import(text, url, refreshStartedAtMs)
                }
            }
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
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val text = readText(uri)
                    repository.import(text, "content://local-playlist")
                }
            }
            importing = false
            result.onSuccess { finishImport(it, origin) }.onFailure { showSettingsResult("文件无法读取或不是有效的 M3U", origin) }
        }
    }

    private fun finishImport(result: CatalogImportResult, origin: Screen) {
        when (result) {
            is CatalogImportResult.Imported -> {
                scope.launch {
                    defaultPlaylistMode = withContext(Dispatchers.IO) { repository.defaultPlaylistMode() }
                    com.kantv.app.catalog.PlaylistRefreshScheduler.ensureScheduled(this@MainActivity)
                }
                val sourceNote = if (result.sourceCount > result.channelCount) {
                    "，包含 ${result.sourceCount} 个播放源"
                } else {
                    ""
                }
                Toast.makeText(this, "已使用自定义清单，现有 ${result.channelCount} 个频道$sourceNote；官网频道已保留", Toast.LENGTH_LONG).show()
                // Only the settings import or an empty-catalogue startup may navigate.
                if (screen != origin || (origin != Screen.SETTINGS && activeChannelId != null)) return
                val previousChannel = activeChannelId
                scope.launch {
                    val imported = repository.observeChannels().first { it.isNotEmpty() }
                    val last = preferences.lastChannelId()
                    if (screen != origin || activeChannelId != previousChannel) return@launch
                    channels = com.kantv.app.catalog.ChannelDirectory.ordered(imported)
                    activeChannelId = null
                    restoreChannel(last)
                }
            }
            is CatalogImportResult.Rejected -> showSettingsResult("没有找到可用频道，原频道列表已保留", origin)
            is CatalogImportResult.Preserved -> showSettingsResult("新播放源内容疑似不完整，已保留原频道列表", origin)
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

    private fun resumeTelevision() {
        val channel = currentChannel()
        if (webPlayerClosed && channel != null) play(channel) else if (channel == null) showChannelGroups() else showFullscreen()
    }

    private fun showFullscreen() {
        clearOverlay()
        screen = Screen.FULLSCREEN
        // 观看期间保持常亮：否则等待换台/起播时电视可能自动熄屏，观感上像是"卡住了"。
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        root.isFocusable = true
        root.isFocusableInTouchMode = true
        root.requestFocus()
        renderPlaybackState(currentPlaybackState)
    }

    private fun showStatus(text: String) {
        status.text = text
        status.visibility = View.VISIBLE
        status.bringToFront()
    }

    private fun clearOverlay() {
        sourceMenu?.dismiss()
        status.visibility = View.GONE
        if (::searchPanel.isInitialized) searchPanel.hide()
        if (::browsePanel.isInitialized) browsePanel.onHidden()
        if (::controlsPanel.isInitialized) controlsPanel.onHidden()
        if (::settingsPanel.isInitialized) settingsPanel.onHidden()
        for (index in root.childCount - 1 downTo 0) {
            val child = root.getChildAt(index)
            if (child !== playerView && child !== status) root.removeViewAt(index)
        }
        status.bringToFront()
    }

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

    private enum class Screen { FULLSCREEN, GROUPS, CHANNELS, CONTROLS, TRACKS, STREAM_INFO, GUIDE, MENU, SETTINGS, SUBSCRIPTIONS, OFFICIAL_SITES, OFFICIAL_CHANNELS, SEARCH }

    private companion object {
        const val matchSize = ViewGroup.LayoutParams.MATCH_PARENT
        const val WHITE = 0xFFF5F7FA.toInt()
    }
}
