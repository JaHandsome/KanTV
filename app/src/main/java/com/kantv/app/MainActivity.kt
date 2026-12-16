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
import android.widget.LinearLayout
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
import com.kantv.app.catalog.CatalogStartup
import com.kantv.app.catalog.OfficialWebsiteCatalog
import com.kantv.app.catalog.ChannelEntity
import com.kantv.app.catalog.ChannelAliasStore
import com.kantv.app.catalog.FeedbackFailReason
import com.kantv.app.catalog.HubRefreshOutcome
import com.kantv.app.catalog.HubRefreshPolicy
import com.kantv.app.catalog.HubRouteRegistry
import com.kantv.app.catalog.HubWiring
import com.kantv.app.catalog.PlaylistAttempt
import com.kantv.app.catalog.PlaylistLoader
import com.kantv.app.ui.ChannelBrowseNav
import com.kantv.app.ui.ChannelBrowsePanel
import com.kantv.app.ui.ChannelSearchPanel
import com.kantv.app.ui.hubBadgeLabel
import com.kantv.app.ui.ChannelSourceLabels
import com.kantv.app.ui.ChannelZapDebouncer
import com.kantv.app.ui.ManualSourceSelection
import com.kantv.app.ui.PlaybackControlsPanel
import com.kantv.app.ui.PlaybackMenuAction
import com.kantv.app.ui.PlaybackMenuOverlay
import com.kantv.app.ui.PlaybackUxPolicy
import com.kantv.app.ui.ScreenUi
import com.kantv.app.ui.SettingsOverlayPanel
import com.kantv.app.ui.TvDirectionalKeyGate
import com.kantv.app.ui.channelListRefreshResultText
import com.kantv.app.epg.EpgChannelRef
import com.kantv.app.diagnostics.NativeDiagnosticsSampler
import com.kantv.app.diagnostics.HubFeedbackUploadWorker
import com.kantv.app.diagnostics.PlaybackFeedbackCollector
import com.kantv.app.playback.PlaybackActivityFlag
import com.kantv.app.playback.MainThreadRetryScheduler
import com.kantv.app.playback.Media3PlaybackEngine
import com.kantv.app.playback.AdaptivePlaybackEngine
import com.kantv.app.playback.PictureMode
import com.kantv.app.playback.PlaybackEngineFactory
import com.kantv.app.playback.PlaybackKernel
import com.kantv.app.playback.PlaybackCoordinator
import com.kantv.app.playback.PlaybackRequest
import com.kantv.app.playback.PlaybackRoute
import com.kantv.app.playback.PlaybackRouteIntent
import com.kantv.app.playback.PlaybackStatusCopy
import com.kantv.app.playback.RouteSelectionToken
import com.kantv.app.playback.RouteSession
import com.kantv.app.playback.PlaybackDiagnostics
import com.kantv.app.playback.PlaybackDiagnosticSnapshot
import com.kantv.app.playback.PlaybackErrorKind
import com.kantv.app.playback.PlaybackTrackKind
import com.kantv.app.playback.PlaybackUiState
import com.kantv.app.playback.SupportedWebLivePage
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
    data object ManualSourceUnavailable : CatalogSourceSelectionResult
    data object StaleSelection : CatalogSourceSelectionResult
}

/** 选源菜单打开后目录可能已更新：按线路稳定身份解析，失效时由宿主刷新菜单而非静默切到其他线路。 */
internal fun PlaybackCoordinator.selectCatalogSource(
    selection: RouteSelectionToken,
    requests: List<PlaybackRequest>,
    manualSource: ManualSourceSelection?,
): CatalogSourceSelectionResult {
    if (manualSource == null) {
        val session = selectRequests(selection, requests) ?: return CatalogSourceSelectionResult.StaleSelection
        return CatalogSourceSelectionResult.Selected(session, requests)
    }
    val matched = manualSource.resolveIn(requests) ?: return CatalogSourceSelectionResult.ManualSourceUnavailable
    val session = selectManualSource(selection, matched) ?: return CatalogSourceSelectionResult.StaleSelection
    return CatalogSourceSelectionResult.Selected(session, listOf(matched))
}

internal object ManualSourceIntentExtras {
    private const val EXTRA_PRESENT = "manualSourcePresent"
    private const val EXTRA_HUB_URL_KEY = "manualSourceHubUrlKey"
    private const val EXTRA_URI_HASH = "manualSourceUriHash"
    private const val EXTRA_HUB_ROUTE = "manualSourceHubRoute"
    private const val EXTRA_SOURCE_KIND = "manualSourceKind"
    private const val EXTRA_OFFICIAL_PROVIDER = "manualSourceOfficialProvider"
    private const val EXTRA_OFFICIAL_PAGE_HASH = "manualSourceOfficialPageHash"

    fun write(intent: android.content.Intent, selection: ManualSourceSelection) {
        intent.putExtra(EXTRA_PRESENT, true)
        intent.putExtra(EXTRA_HUB_URL_KEY, selection.hubUrlKey)
        intent.putExtra(EXTRA_URI_HASH, selection.uriHash)
        intent.putExtra(EXTRA_HUB_ROUTE, selection.hubRoute)
        intent.putExtra(EXTRA_SOURCE_KIND, selection.routeSourceKind.name)
        intent.putExtra(EXTRA_OFFICIAL_PROVIDER, selection.officialProvider)
        intent.putExtra(EXTRA_OFFICIAL_PAGE_HASH, selection.officialPageUrlHash)
    }

    fun read(intent: android.content.Intent?): ManualSourceSelection? {
        if (intent?.getBooleanExtra(EXTRA_PRESENT, false) != true) return null
        val uriHash = intent.getStringExtra(EXTRA_URI_HASH)?.takeIf { it.isNotBlank() } ?: return null
        val kind = intent.getStringExtra(EXTRA_SOURCE_KIND)
            ?.let { name -> runCatching { com.kantv.app.playback.RouteSourceKind.valueOf(name) }.getOrNull() }
            ?: return null
        return ManualSourceSelection(
            hubUrlKey = intent.getStringExtra(EXTRA_HUB_URL_KEY)?.takeIf { it.isNotBlank() },
            uriHash = uriHash,
            hubRoute = intent.getStringExtra(EXTRA_HUB_ROUTE)?.takeIf { it.isNotBlank() },
            routeSourceKind = kind,
            officialProvider = intent.getStringExtra(EXTRA_OFFICIAL_PROVIDER)?.takeIf { it.isNotBlank() },
            officialPageUrlHash = intent.getStringExtra(EXTRA_OFFICIAL_PAGE_HASH)?.takeIf { it.isNotBlank() },
        )
    }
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

internal fun PlaybackCoordinator.startedFeedbackRequest(
    session: RouteSession,
    selected: PlaybackRequest?,
): PlaybackRequest? = when (session.route) {
    is PlaybackRoute.Blocked -> null
    is PlaybackRoute.Native -> activeRequest()?.takeIf { acceptsNativeDiagnostics(session.sessionId) }
    // launchOfficialWeb 中止时会同步 stop，原会话已失效。
    is PlaybackRoute.OfficialWeb -> selected?.takeIf {
        acceptsOfficialWebResult(session.sessionId, session.routeGeneration)
    }
}

internal suspend fun <T> importResultIfAlive(
    alive: () -> Boolean,
    load: suspend () -> T,
): Result<T>? {
    val result = try {
        Result.success(withContext(Dispatchers.IO) { load() })
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }
    return result.takeIf { alive() }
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
    private lateinit var channelOsdCard: LinearLayout
    private lateinit var channelOsdTitle: TextView
    private lateinit var channelOsdSubtitle: TextView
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

    private data class PendingTerminalFallback(
        val channelId: String,
        val reasonMessage: String?,
    )

    private var channels: List<ChannelEntity> = emptyList()
    private var recentChannelIds: List<String> = emptyList()
    private var favoriteChannelIds: List<String> = emptyList()
    @Volatile
    private var latestEpgGuide: EpgGuide? = null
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
    private val zapDebouncer = ChannelZapDebouncer()
    private val commitZapRunnable = Runnable { commitPendingZap() }
    private var warmOfficialRunnable: Runnable? = null
    private var postFirstFrameWarmupRunnable: Runnable? = null
    private var currentPlaybackState: PlaybackUiState = PlaybackUiState.Idle
    /**
     * 上一个正在看的频道（换台时记录）。播放宿主自动恢复全部失败时回退到它，
     * 避免把用户留在黑屏上——这是"不打断观看"的最低保障。
     */
    private var previousChannelIdForFallback: String? = null
    private var bootstrapped = false
    /** 仅在冷启动首次恢复频道/落点时执行一次，后续后台目录更新不得抢占搜索/设置/浏览焦点。 */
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
    /** 官网页 Gecko 预热只在首帧后调度一次。 */
    private var prewarmScheduled = false
    private val openedChannels by lazy { getSharedPreferences("opened_channels", MODE_PRIVATE) }
    private val epgRepository by lazy { DefaultEpgRepository.shared(this) }
    private var firstChannelOpening = false
    private var webPlayerClosed = false
    private var launchedWebSession: RouteSession? = null
    private var channelAvailabilityJob: Job? = null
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
        val canceled = result.resultCode == RESULT_CANCELED || result.data == null
        if (!PlaybackUxPolicy.acceptsWebReturn(
                launchedWebSession, routeSessionId, routeGeneration, canceled, coordinator::acceptsOfficialWebResult,
            )
        ) return@registerForActivityResult
        launchedWebSession = null
        webPlayerClosed = true
        playerView.visibility = View.VISIBLE
        pendingPlayOnStart = null
        coordinator.stop()
        // 网页播放期间拉到的订阅在这里补应用：原来只有"回主页且原生播放进入 Idle/Failed"
        // 才补，用户一直用网页播放时服务端线路变更会一直不生效。
        applyDeferredHubSubscription()
        scope.launch { refreshRecentsAndFavoritesCache() }
        if (canceled) {
            showChannelGroups()
            return@registerForActivityResult
        }
        val offset = result.data?.getIntExtra("channelOffset", 0) ?: 0
        val chosenId = result.data?.getStringExtra("selectedChannelId")
        if (result.data?.getBooleanExtra(com.kantv.app.playback.PlaybackFallbackContract.RESULT_CHANNEL_FALLBACK, false) == true && chosenId != null) {
            // 消费后立即清空回退目标，并严格拒绝回退到当前频道或其等价身份，防止自回退循环。
            previousChannelIdForFallback = null
            val current = activeChannel?.takeIf { it.id == activeChannelId }
                ?: channels.firstOrNull { it.id == activeChannelId }
            val restored = PlaybackUxPolicy.resolveFallbackChannel(
                chosenChannelId = chosenId,
                currentChannelId = activeChannelId,
                currentChannel = current,
                channels = channels,
            )
            if (restored != null) {
                play(restored, recordPreviousForFallback = false)
            } else {
                showChannelGroups()
            }
            return@registerForActivityResult
        }
        if (chosenId != null) {
            val manualSource = ManualSourceIntentExtras.read(result.data)
            playWhenChannelAvailable(chosenId, manualSource)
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

        // 枢纽：端点/token 走构建期注入；别名表与订阅状态复用进程级单例。
        repository = HubWiring.repository(this)
        hubStore = HubWiring.store(this)
        hubRoutes = HubWiring.routeRegistry(this)
        hubAliasCache = ChannelAliasStore.of(this)
        preferences = AppPreferences(this)
        scope.launch { refreshRecentsAndFavoritesCache() }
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
                val played = activeChannel?.takeIf { it.id == channelId } ?: channels.firstOrNull { it.id == channelId }
                recentChannelIds = (listOf(channelId) + recentChannelIds.filterNot { it == channelId })
                    .take(AppPreferences.MAX_RECENT_CHANNELS)
                scope.launch {
                    recentChannelIds = if (played != null) {
                        PlaybackUxPolicy.persistSuccessfulChannelPlayback(preferences, played)
                    } else {
                        preferences.saveLastChannelId(channelId)
                        preferences.recordRecentChannel(channelId)
                    }
                }
                if (!prewarmScheduled) {
                    prewarmScheduled = true
                    // 预热让位首帧:出画 500ms 后再起后台 Gecko 预热。
                    warmOfficialRunnable = Runnable {
                        if (!isFinishing && !isDestroyed) warmLastOfficialWebChannel()
                    }.also { playerView.postDelayed(it, 500L) }
                    // 出画约 2 秒后在 IO 预热 EPG，并做一次轻量更新检查（不打断播放）。
                    postFirstFrameWarmupRunnable = Runnable {
                        if (!isFinishing && !isDestroyed) prewarmEpgAndCheckUpdate()
                    }.also { playerView.postDelayed(it, PlaybackUxPolicy.EPG_PREWARM_DELAY_MS) }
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
                handleTerminalPlaybackFailure(
                    failedChannelId = route.channelId,
                    reasonMessage = PlaybackUxPolicy.sanitizeBlockedMessage(route.message),
                )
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
            catalogStartup.prepareUntilReady(::prepareCatalogStartup) {
                showStatus("正在准备频道…\n首次启动需要一点时间，会自动重试。")
            }
        }
        scope.launch {
            repository.observeChannels().collectChannelUpdates(::refreshRecentsAndFavoritesCache) { newChannels ->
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
                    screenIsGroups = screen == Screen.GROUPS,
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
                    PlaybackUxPolicy.CatalogUpdateAction.SHOW_EMPTY_SETTINGS -> {
                        settingsPanel.showSettings("还没有频道，可刷新频道列表或在高级管理中添加")
                    }
                    PlaybackUxPolicy.CatalogUpdateAction.UPDATE_GROUPS -> {
                        // 启动期列表冻结（2026-09-20 无感启动）：冻结期间只记脏标记；解冻后原位更新不夺焦点。
                        if (listRenderFrozen) {
                            listRenderDirty = true
                        } else if (!browsePanel.updateGroupsInPlace()) {
                            showChannelGroups()
                        }
                    }
                    PlaybackUxPolicy.CatalogUpdateAction.UPDATE_CHANNELS -> {
                        if (listRenderFrozen) {
                            listRenderDirty = true
                        } else if (!browsePanel.updateChannelsInPlace()) {
                            showGroupChannels(browsePanel.currentGroupTitle)
                        }
                    }
                    PlaybackUxPolicy.CatalogUpdateAction.NONE -> Unit
                }
            }
        }
    }

    override fun onDestroy() {
        pendingPlayOnStart = null
        cancelPendingZap()
        cancelFailureOrchestration(clearPendingFallback = true)
        foregroundHubSyncJob?.cancel()
        foregroundHubSyncJob = null
        openingHandler.removeCallbacks(openingTick)
        osdHandler.removeCallbacks(hideChannelOsdRunnable)
        if (::playerView.isInitialized) {
            warmOfficialRunnable?.let(playerView::removeCallbacks)
            postFirstFrameWarmupRunnable?.let(playerView::removeCallbacks)
        }
        warmOfficialRunnable = null
        postFirstFrameWarmupRunnable = null
        if (::statusView.isInitialized) statusView.hide()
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
        cancelChannelWait()
        activityStarted = false
        lifecycleEpoch++
        directionalKeyGate.reset()
        cancelPendingZap()
        cancelFailureOrchestration(clearPendingFallback = false)
        foregroundHubSyncJob?.cancel()
        foregroundHubSyncJob = null
        openingHandler.removeCallbacks(openingTick)
        osdHandler.removeCallbacks(hideChannelOsdRunnable)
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
        val epoch = ++lifecycleEpoch
        com.kantv.app.update.LanUpdateManager.scheduleForegroundAutoUpdate(this)
        if (BuildConfig.KANTV_DIAGNOSTICS) nativeDiagnostics.onAppForegrounded()
        scope.launch {
            catalogStartup.awaitPreparation()
            com.kantv.app.catalog.PlaylistRefreshScheduler.ensureScheduled(this@MainActivity)
        }
        val resumeToken = if (::coordinator.isInitialized) coordinator.currentSelectionToken() else null
        scope.launch {
            runCatching {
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
                play(pending.channel, pending.manualSource)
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

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        directionalKeyGate.dispatchBeforeOverlay(
            action = event.action,
            keyCode = event.keyCode,
            overlayShowing = sourceMenu?.isShowing == true,
            onOverlay = {
                if (event.action == KeyEvent.ACTION_DOWN &&
                    directionalKeyGate.effectiveRepeat(event.keyCode, event.repeatCount) == null
                ) return true
                if (sourceMenu?.handleKey(event) == true) true else super.dispatchKeyEvent(event)
            },
            onContinue = { dispatchNonMenuKeyEvent(event) },
        )

    private fun dispatchNonMenuKeyEvent(event: KeyEvent): Boolean {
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
            if (searchPanel.handleKey(event, directionalKeyGate)) return true
            return super.dispatchKeyEvent(event)
        }
        val guardedDirectional = event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT) &&
            screen in setOf(Screen.FULLSCREEN, Screen.GROUPS, Screen.CHANNELS)
        if (event.action == KeyEvent.ACTION_UP && guardedDirectional) {
            directionalKeyGate.release(event.keyCode)
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        // 启动期列表冻结：用户第一次按键即解冻；绝不吞掉全屏首键或无待刷新目录变化时的按键。
        if (listRenderFrozen) {
            listRenderFrozen = false
            val hadPendingUpdate = listRenderDirty
            listRenderDirty = false
            val thawScreen = screen
            val isBrowseList = thawScreen == Screen.GROUPS || thawScreen == Screen.CHANNELS
            if (isBrowseList && hadPendingUpdate) {
                window.decorView.post {
                    if (screen != thawScreen) return@post
                    when (thawScreen) {
                        Screen.GROUPS -> if (!browsePanel.updateGroupsInPlace()) showChannelGroups()
                        Screen.CHANNELS -> if (!browsePanel.updateChannelsInPlace()) {
                            showGroupChannels(browsePanel.currentGroupTitle)
                        }
                        else -> Unit
                    }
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
        if (event.keyCode == KeyEvent.KEYCODE_BACK) return handleBack()
        if (browseDecision(event.keyCode) == ChannelBrowseNav.Decision.MOVE_FOCUS) {
            if (browsePanel.moveVerticalFocus(if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1)) return true
        }
        if (guardedDirectional && !directionalKeyGate.shouldHandleDown(event.keyCode, event.repeatCount)) return true
        val effectiveRepeat = if (guardedDirectional) 0 else event.repeatCount
        when (browseDecision(event.keyCode, effectiveRepeat)) {
            ChannelBrowseNav.Decision.SHOW_ACTIONS -> {
                (currentFocus?.tag as? ChannelEntity)?.let(::showChannelActions)
                return true
            }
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
                    scheduleRelativeChannelZap(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    scheduleRelativeChannelZap(1)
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
            Screen.UPDATE -> settingsPanel.showSettings()
            Screen.ADVANCED -> settingsPanel.showSettings()
            Screen.OFFICIAL_SITES -> settingsPanel.showAdvanced()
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
            isFocusable = false
        }
        statusContainer = FrameLayout(this).apply {
            isFocusable = false
            isFocusableInTouchMode = false
        }
        statusView = PlaybackStatusView(this).also { it.attachTo(statusContainer) }
        channelOsdTitle = TextView(this).apply {
            setTextColor(WHITE)
            textSize = 24f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        channelOsdSubtitle = TextView(this).apply {
            setTextColor(0xFFB9C2CC.toInt())
            textSize = 17f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, ui.dp(4), 0, 0)
            visibility = View.GONE
        }
        channelOsdCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = false
            isFocusableInTouchMode = false
            visibility = View.GONE
            setPadding(ui.dp(24), ui.dp(14), ui.dp(24), ui.dp(14))
            background = ui.rounded(0xCC101216.toInt(), 14)
            addView(channelOsdTitle)
            addView(channelOsdSubtitle)
        }
        root.addView(playerView, match())
        root.addView(statusContainer, match())
        root.addView(
            channelOsdCard,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START,
            ).apply {
                leftMargin = ui.dp(36)
                bottomMargin = ui.dp(32)
                rightMargin = ui.dp(36)
            },
        )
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
     * 1. 维护跨线程的「正在播放」标志；
     * 2. 驱动枢纽回流采集（首帧 / 停帧 / 失败）；
     * 3. 失败后触发一次进程内枢纽快速同步，有新订阅时自动重试一次，彻底失败时优雅回退。
     */
    private fun handlePlaybackStateChanged(state: PlaybackUiState) {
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
            runCatching {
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
        runCatching {
            HubWiring.syncIfDue(
                context = this,
                minIntervalMs = minIntervalMs,
                repository = repository,
                playbackActive = PlaybackActivityFlag::isActive,
            )
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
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

    /** 打开浏览或搜索页时按 60s 防抖触发一次轻量同步。 */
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
                    runCatching {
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
                        val latestRequests = runCatching { repository.playbackRequests(failedChannelId) }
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

    /** 终态失败或 Blocked：优先平滑回到上一个能看的频道，无上一频道则打开频道列表，绝不留在黑屏上。 */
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
                if (screen == Screen.FULLSCREEN) showChannelGroups()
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
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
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
                runCatching { repository.playbackRequests(channel.id) }.getOrNull()
            } ?: return@launch
            if (fresh.isNotEmpty() && coordinator.updateCandidates(selection, fresh)) {
                currentAttemptRouteSnapshots = (currentAttemptRouteSnapshots + PlaybackUxPolicy.routeSnapshots(fresh)).distinct()
            }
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
        HubFeedbackUploadWorker.reportResult(this, result)
    }

    private suspend fun restoreLastChannel() {
        refreshRecentsAndFavoritesCache()
        val channel = preferences.resolveLastChannel(channels)
        if (channel == null) {
            showChannelGroups()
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
            if (screen == Screen.GROUPS && !listRenderFrozen) {
                browsePanel.updateGroupsInPlace()
            } else if (screen == Screen.CHANNELS && !listRenderFrozen) {
                if (!browsePanel.updateChannelsInPlace(restoreFocusIfLost = sourceMenu?.isShowing != true)) {
                    showGroupChannels(browsePanel.currentGroupTitle)
                }
            } else if (screen == Screen.SEARCH && sourceMenu?.isShowing != true) {
                searchPanel.focusResult(channel.id)
            }
        }
        Toast.makeText(this, if (nowFavorite) "已加入我的收藏" else "已取消收藏", Toast.LENGTH_SHORT).show()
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
                ensureDeduped = { repository.dedupeNameVariants() },
            )
            if (BuildConfig.DEBUG) runCatching {
                java.io.File(filesDir, "catalog-startup-state.json").writeText(org.json.JSONObject()
                    .put("catalogPreparationMs", SystemClock.elapsedRealtime() - catalogStartedAt)
                    .put("reusedLocal", bootstrapResult.reusedLocal)
                    .put("updatedOfficial", bootstrapResult.updatedOfficial)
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

    /**
     * 播放宿主返回的频道若当前列表里还没有（导入/刷新竞态、或频道刚被重命名合并），
     * 原先会静默什么都不做，用户停在黑屏上。这里改为短时自动重试，仍找不到才给一次提示。
     */
    private fun playWhenChannelAvailable(channelId: String, manualSource: ManualSourceSelection?) {
        cancelChannelWait()
        channelAvailabilityJob = scope.launch {
            PlaybackUxPolicy.waitForChannel(
                find = { channels.firstOrNull { it.id == channelId } },
                active = { activityStarted && !isFinishing && !isDestroyed },
                preparing = { showStatus("正在准备这个频道…") },
                unavailable = { showStatus("这个频道暂时不可用，正在回到频道列表…") },
                play = { play(it, manualSource) },
                returnToList = ::showChannelGroups,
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
                webPlayerClosed = webPlayerClosed,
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
        webPlayerClosed = false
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
            withContext(Dispatchers.IO) {
                runCatching {
                    HubWiring.applyDeferredIfAny(
                        context = this@MainActivity,
                        repository = repository,
                        playbackActive = PlaybackActivityFlag::isActive,
                    )
                }
            }
            val requests = withContext(Dispatchers.IO) { repository.playbackRequests(channel.id) }
            if (isFinishing || isDestroyed || !coordinator.isSelectionPending(selection)) return@launch
            if (!activityStarted) {
                pendingPlayOnStart = PendingPlay(selection, channel, manualSource)
                return@launch
            }
            when (val resolution = coordinator.selectCatalogSource(selection, requests, manualSource)) {
                CatalogSourceSelectionResult.StaleSelection -> return@launch
                CatalogSourceSelectionResult.ManualSourceUnavailable -> {
                    coordinator.stop()
                    if (::statusView.isInitialized) statusView.hide()
                    if (requests.isNotEmpty()) {
                        displayChannelSourcesMenu(
                            channel = channel,
                            requests = requests,
                            subtitle = "所选线路已更新或失效，请从最新线路中重新选择",
                        )
                    } else {
                        Toast.makeText(this@MainActivity, "该频道暂无可用线路", Toast.LENGTH_SHORT).show()
                        showChannelGroups()
                    }
                    return@launch
                }
                is CatalogSourceSelectionResult.Selected -> {
                    val routeSession = resolution.session
                    currentAttemptRouteSnapshots = PlaybackUxPolicy.routeSnapshots(resolution.attemptedRequests)
                    val selected = resolution.attemptedRequests.firstOrNull()
                    val started = coordinator.startedFeedbackRequest(routeSession, selected)
                    if (started != null && started.hubUrlKey != activeFeedbackUrlKey) {
                        beginHubFeedback(channel, started)
                    }
                    if (routeSession.route is PlaybackRoute.Native) {
                        beginNativeDiagnostics()
                    }
                }
            }
        }
    }

    private fun launchOfficialWeb(session: RouteSession, route: PlaybackRoute.OfficialWeb) {
        android.util.Log.i("KanTvRoute", "launchOfficialWeb provider=${route.page.provider}")
        PlaybackActivityFlag.release(nativePlaybackOwner)
        finishHubFeedback()
        stopNativeDiagnostics(com.kantv.app.diagnostics.DiagnosticEntryKind.STOP)
        if (screen != Screen.FULLSCREEN) {
            playerView.visibility = View.VISIBLE
            webPlayerClosed = true
            coordinator.stop()
            return
        }
        val fallbackChannelId = PlaybackUxPolicy.resolveOfficialWebFallbackTarget(
            currentChannelId = route.channelId,
            currentChannel = activeChannel?.takeIf { it.id == route.channelId }
                ?: channels.firstOrNull { it.id == route.channelId },
            previousChannelId = previousChannelIdForFallback,
            channels = channels,
        )
        // 2026-09-15：WebView 宿主已删除，官网页只剩 GeckoView 一条路；
        val target = GeckoMirrorLiveActivity::class.java
        launchedWebSession = session
        playerView.visibility = View.GONE
        officialWebPlayer.launch(android.content.Intent(this, target)
            .putExtra("pageUrl", route.page.url)
            .putExtra("channelId", route.channelId)
            .putExtra("channelTvgId", route.page.tvgId)
            .putExtra(PlaybackRouteIntent.EXTRA_SESSION_ID, session.sessionId)
            .putExtra(PlaybackRouteIntent.EXTRA_ROUTE_GENERATION, session.routeGeneration)
            .putExtra(com.kantv.app.playback.PlaybackFallbackContract.EXTRA_PREVIOUS_CHANNEL_ID, fallbackChannelId)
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
        cancelPendingZap()
        val currentIndex = channels.indexOfFirst { it.id == activeChannelId }.takeIf { it >= 0 } ?: 0
        val targetIndex = (currentIndex + offset).mod(channels.size)
        play(channels[targetIndex])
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
        val target = zapDebouncer.consumePending(channels) { it.id } ?: return
        if (!activityStarted || isFinishing || isDestroyed || screen != Screen.FULLSCREEN) return
        if (!webPlayerClosed && target.id == activeChannelId &&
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
        val content = PlaybackUxPolicy.channelOsdContent(
            channelName = channel.name,
            isFavorite = channel.id in favoriteChannelIds,
            schedule = latestEpgGuide?.schedules?.get(channel.id),
            nowMs = System.currentTimeMillis(),
        )
        channelOsdTitle.text = content.title
        if (content.subtitle.isNullOrBlank()) {
            channelOsdSubtitle.visibility = View.GONE
        } else {
            channelOsdSubtitle.text = content.subtitle
            channelOsdSubtitle.visibility = View.VISIBLE
        }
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
            this@MainActivity.play(channel)
        override fun showChannelSources(channel: ChannelEntity) =
            this@MainActivity.showChannelSources(channel)
        override fun showGroupChannels(groupTitle: String?) =
            this@MainActivity.showGroupChannels(groupTitle)
        override fun showSettings() = settingsPanel.showSettings()
        override fun notifyProgrammeUnavailable(message: String) {
            Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
        }
        override suspend fun loadEpg(refs: List<EpgChannelRef>) =
            epgRepository.load(refs).also { latestEpgGuide = it }
        override fun dismissBrowse() = resumeTelevision()
        override fun showSearch() = this@MainActivity.showSearch(Screen.GROUPS)
        override fun recentChannelIds(): List<String> = this@MainActivity.recentChannelIds
        override fun favoriteChannelIds(): List<String> = this@MainActivity.favoriteChannelIds
        override fun showChannelGroups() = this@MainActivity.showChannelGroups()
    }

    /** 搜索面板宿主：播放、换源、节目单与别名/画质来源全部复用既有实现。 */
    private val searchHost = object : ChannelSearchPanel.Host {
        override fun channels(): List<ChannelEntity> = this@MainActivity.channels
        override fun currentChannel(): ChannelEntity? = this@MainActivity.currentChannel()
        override fun play(channel: ChannelEntity, sourceIndex: Int?) =
            this@MainActivity.play(channel)
        override fun showChannelActions(channel: ChannelEntity) =
            this@MainActivity.showChannelActions(channel)
        override fun dismissSearch() = leaveSearch()
        override suspend fun loadEpg(refs: List<EpgChannelRef>) =
            epgRepository.load(refs).also { latestEpgGuide = it }
        override fun qualityBadge(channelId: String): String? =
            hubRoutes.hubBadgeLabel(channelId)
        override fun aliasTable() = hubAliasCache.current()
        override fun serverChannelId(channelId: String): String? =
            hubRoutes.serverChannelIdForInternal(channelId)
    }

    private fun showSearch(origin: Screen, restoreChannelId: String? = null) {
        initialRestoreCompleted = true
        clearOverlay()
        searchOrigin = origin
        screen = Screen.SEARCH
        searchPanel.show(restoreChannelId)
        triggerBrowseHubSync()
    }

    /** 返回键：从搜索回到来源页（GROUPS 进则回 GROUPS，菜单/全屏进则回全屏）。 */
    private fun leaveSearch() {
        val origin = searchOrigin
        searchPanel.hide()
        if (origin == Screen.GROUPS) {
            clearOverlay()
            listRenderDirty = false
            screen = Screen.GROUPS
            browsePanel.showGroups(resetGroupMemory = false)
        } else {
            resumeTelevision()
        }
    }

    private fun showChannelGroups() {
        initialRestoreCompleted = true
        pendingPlayOnStart = null
        val fromBrowseDepth = screen in setOf(Screen.CHANNELS, Screen.GUIDE)
        clearOverlay()
        listRenderDirty = false
        screen = Screen.GROUPS
        browsePanel.showGroups(resetGroupMemory = !fromBrowseDepth)
        triggerBrowseHubSync()
    }

    private fun showGroupChannels(groupTitle: String?) {
        initialRestoreCompleted = true
        clearOverlay()
        listRenderDirty = false
        screen = Screen.CHANNELS
        browsePanel.showChannels(groupTitle)
        triggerBrowseHubSync()
    }

    private fun showChannelSources(channel: ChannelEntity, subtitle: String? = null) {
        cancelChannelWait()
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
            displayChannelSourcesMenu(channel, requests, subtitle)
        }
    }

    private fun displayChannelSourcesMenu(
        channel: ChannelEntity,
        requests: List<PlaybackRequest>,
        subtitle: String? = null,
    ) {
        val activeUri = coordinator.activeRequest()?.takeIf { it.channelId == channel.id }?.uri
        val labels = ChannelSourceLabels.labelsForRequests(requests, activeUri)
        val overlay = sourceMenu ?: PlaybackMenuOverlay(this@MainActivity, root).also { sourceMenu = it }
        overlay.show(
            "${channel.name} · 切换线路",
            subtitle ?: "确认立即切换 · 当前使用的线路已标 ✓",
            labels.mapIndexed { index, label ->
                val target = ManualSourceSelection.from(requests[index])
                PlaybackMenuAction(label, opensSubmenu = true) {
                    selectManualChannelSource(channel, target)
                }
            },
        )
    }

    private fun selectManualChannelSource(channel: ChannelEntity, target: ManualSourceSelection) {
        val menuGeneration = sourceMenu?.generation
        val origin = screen
        scope.launch {
            val latestRequests = withContext(Dispatchers.IO) { repository.playbackRequests(channel.id) }
            if (menuGeneration != sourceMenu?.generation || isFinishing || isDestroyed || !activityStarted || origin != screen) {
                return@launch
            }
            if (target.resolveIn(latestRequests) == null) {
                if (latestRequests.isNotEmpty()) {
                    displayChannelSourcesMenu(
                        channel = channel,
                        requests = latestRequests,
                        subtitle = "所选线路已更新或失效，请从最新线路中重新选择",
                    )
                } else {
                    sourceMenu?.dismiss()
                    Toast.makeText(this@MainActivity, "该频道暂无可用线路", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            sourceMenu?.dismiss()
            play(channel, manualSource = target)
        }
    }

    private fun showChannelActions(channel: ChannelEntity) {
        cancelChannelWait()
        val overlay = sourceMenu ?: PlaybackMenuOverlay(this, root).also { sourceMenu = it }
        val isFav = channel.id in favoriteChannelIds
        overlay.show(
            channel.name,
            "按确认选择操作",
            listOf(
                PlaybackMenuAction("看这个频道") { play(channel) },
                PlaybackMenuAction(PlaybackUxPolicy.favoriteActionLabel(isFav)) { toggleFavoriteChannel(channel) },
                PlaybackMenuAction("查看节目单") { showChannelGuide(channel) },
                PlaybackMenuAction("切换线路", opensSubmenu = true) { showChannelSources(channel) },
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
        override fun isFavorite(channelId: String): Boolean = channelId in favoriteChannelIds
        override fun toggleFavorite(channel: ChannelEntity): Boolean = toggleFavoriteChannel(channel)
        override fun activeSourceLabel(): String? {
            val active = coordinator.activeRequest() ?: return null
            return ChannelSourceLabels.activeLabelForRequest(
                request = active,
                sourceIndex = coordinator.sourceIndex,
                sourceCount = coordinator.sourceCount,
            )
        }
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
        override val channelCount get() = channels.size
        override val isHubConfigured get() = HubWiring.isHubConfigured(this@MainActivity)
        override val hubLastSuccessAtMs get() = if (::hubStore.isInitialized) hubStore.state().lastSuccessAtMs else 0L
        override val hubStatus get() = if (::hubStore.isInitialized) hubStore.state().status else com.kantv.app.catalog.HubSubscriptionStatus.NEVER_FETCHED

        override fun open(page: SettingsOverlayPanel.Page) {
            clearOverlay()
            screen = when (page) {
                SettingsOverlayPanel.Page.MENU -> Screen.MENU
                SettingsOverlayPanel.Page.SETTINGS -> Screen.SETTINGS
                SettingsOverlayPanel.Page.SUBSCRIPTIONS -> Screen.SUBSCRIPTIONS
                SettingsOverlayPanel.Page.UPDATE -> Screen.UPDATE
                SettingsOverlayPanel.Page.ADVANCED -> Screen.ADVANCED
                SettingsOverlayPanel.Page.OFFICIAL_SITES -> Screen.OFFICIAL_SITES
                SettingsOverlayPanel.Page.OFFICIAL_CHANNELS -> Screen.OFFICIAL_CHANNELS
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
                val hubConfigured = HubWiring.isHubConfigured(this@MainActivity)
                val hubOutcome = if (hubConfigured) {
                    withContext(Dispatchers.IO) {
                        runCatching {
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
                    val subCount = runCatching { repository.subscriptions().size }.getOrDefault(0)
                    if (subCount == 0) {
                        com.kantv.app.catalog.PlaylistRefreshSummary()
                    } else {
                        runCatching {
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
                    runCatching { repository.observeChannels().first().size }.getOrDefault(channels.size)
                }
                if (isFinishing || isDestroyed) return@launch
                onStatus(channelListRefreshResultText(hubOutcome, customRefresh, latestCount))
            }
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
        if (screen == origin && origin == Screen.UPDATE) {
            settingsPanel.showUpdate(message)
        } else if (screen == origin && (origin == Screen.ADVANCED || origin == Screen.OFFICIAL_CHANNELS)) {
            settingsPanel.showAdvanced(message)
        } else if (screen == origin && origin == Screen.SETTINGS) {
            settingsPanel.showSettings(message)
        } else {
            if (screen == Screen.FULLSCREEN) renderPlaybackState(currentPlaybackState)
            else status.visibility = View.GONE
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    private suspend fun <T> loadImport(load: suspend () -> T): Result<T>? =
        importResultIfAlive({ !isFinishing && !isDestroyed }, load)

    private fun addOfficialChannels(pages: List<SupportedWebLivePage>) {
        if (importing) return
        val origin = screen
        importing = true
        showStatus("正在添加官网频道…")
        scope.launch {
            val result = loadImport { repository.addOfficialWebPages(pages) } ?: return@launch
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

    /** 首帧后约 2 秒在后台预热节目单并做一次轻量更新检查（不打断播放）。 */
    private fun prewarmEpgAndCheckUpdate() {
        val snapshot = channels
        if (snapshot.isNotEmpty()) {
            scope.launch {
                val guide = withContext(Dispatchers.IO) {
                    runCatching { epgRepository.load(snapshot.map { it.toEpgChannelRef() }) }.getOrNull()
                }
                if (guide != null) latestEpgGuide = guide
            }
        }
        com.kantv.app.update.LanUpdateManager.checkForUpdate(this)
    }

    /**
     * 已配置枢纽时频道由枢纽自动同步，不再额外自动导入 /live.m3u 造成重复订阅。
     */
    private suspend fun ensureDefaultNasSubscription() {
        if (!PlaybackUxPolicy.shouldAutoImportDefaultNasM3u(HubWiring.isHubConfigured(this))) return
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
                    val result = loadImport { repository.addWebLivePage(address.page.url) } ?: return@launch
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
                scope.launch {
                    defaultPlaylistMode = withContext(Dispatchers.IO) { repository.defaultPlaylistMode() }
                    com.kantv.app.catalog.PlaylistRefreshScheduler.ensureScheduled(this@MainActivity)
                }
                val sourceNote = if (result.sourceCount > result.channelCount) {
                    "，包含 ${result.sourceCount} 条线路"
                } else {
                    ""
                }
                Toast.makeText(this, "已导入自定义列表，现有 ${result.channelCount} 个频道$sourceNote；官网频道已保留", Toast.LENGTH_LONG).show()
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
                    restoreLastChannel()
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
        if (::statusView.isInitialized) statusView.hide()
        status.text = text
        status.visibility = View.VISIBLE
        status.bringToFront()
    }

    private fun clearOverlay() {
        cancelChannelWait()
        cancelPendingZap()
        // 仅暂停终态回退计时，不清空 pendingTerminalFallback；回到 FULLSCREEN 后若仍处于终态失败则继续回退。
        cancelFailureOrchestration(clearPendingFallback = false)
        sourceMenu?.dismiss()
        status.visibility = View.GONE
        if (::statusView.isInitialized) statusView.hide()
        hideChannelOsd()
        if (::searchPanel.isInitialized) searchPanel.hide()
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
        GROUPS,
        CHANNELS,
        CONTROLS,
        TRACKS,
        STREAM_INFO,
        GUIDE,
        MENU,
        SETTINGS,
        SUBSCRIPTIONS,
        UPDATE,
        ADVANCED,
        OFFICIAL_SITES,
        OFFICIAL_CHANNELS,
        SEARCH,
    }

    private companion object {
        const val matchSize = ViewGroup.LayoutParams.MATCH_PARENT
        const val WHITE = 0xFFF5F7FA.toInt()
    }
}
