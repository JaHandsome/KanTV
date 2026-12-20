package com.kantv.app.playback

class PlaybackCoordinator(
    private val engineFactory: PlaybackEngineFactory,
    private val scheduler: RetryScheduler,
    private val policy: RecoveryPolicy = RecoveryPolicy(),
    private val elapsedRealtimeMs: () -> Long,
    private val onStateChanged: (PlaybackUiState) -> Unit,
    private val onFirstFrame: (channelId: String) -> Unit,
    private val onTracksChanged: () -> Unit = {},
    /**
     * 每次观测到画面推进（渲染出新的一帧）时回调。回流用它统计"画面推进事件数"与冻结段
     * （段长按"画面恢复推进"计，见 `PlaybackFeedbackCollector`）。
     */
    private val onPictureProgress: () -> Unit = {},
    /**
     * 一次被计入的缓冲区间结束（`RebufferHealthPolicy` 的 counted rebuffer，单次 ≥600ms）时回调，
     * 参数为该区间时长。回流用它把"反复短缓冲"计入 outcome 判定——这个节奏不产生恢复动作，
     * 既不会进 `stalls`，也够不到 6 秒冻结段，只靠事实出口才能被看见。
     */
    private val onRebufferCounted: (durationMs: Long) -> Unit = {},
    /**
     * 已接受的会话内切换线路时切分回流。首次起播和手动选线由调用方拿到 RouteSession 后开始。
     */
    private val onActiveSourceChanged: (PlaybackRequest) -> Unit = {},
    /** 仅在失败后即将离开当前原生线路时结算，手动切线和原地重试不触发。 */
    private val onNativeSourceFailed: (PlaybackRequest, PlaybackErrorKind) -> Unit = { _, _ -> },
    private val onPlaybackStable: (PlaybackRequest) -> Unit = {},
    /** Checked only at a failure boundary, including timeouts without a player error. */
    private val isNetworkAvailable: () -> Boolean = { true },
    /** 自动切走、终端失败或进入冷却时记录，原地重开和手动切线不计。 */
    private val onSourceAttemptFailed: (PlaybackRequest, PlaybackErrorKind) -> Unit = { _, _ -> },
    private val isSourceCoolingDown: (PlaybackRequest) -> Boolean = { false },
    private val onFeedbackAttempt: (RouteSession, PlaybackAttemptMetrics) -> Unit = { _, _ -> },
    private val onSwitchReason: (PlaybackSwitchReason) -> Unit = {},
) {
    constructor(
        engine: PlaybackEngine,
        scheduler: RetryScheduler,
        policy: RecoveryPolicy = RecoveryPolicy(),
        elapsedRealtimeMs: () -> Long,
        onStateChanged: (PlaybackUiState) -> Unit,
        onFirstFrame: (channelId: String) -> Unit,
        onTracksChanged: () -> Unit = {},
    ) : this(
        PlaybackEngineFactory { engine }, scheduler, policy, elapsedRealtimeMs,
        onStateChanged, onFirstFrame, onTracksChanged,
    )

    private var nextSessionId = 1L
    private var selectionGeneration = 0L
    private var engine: PlaybackEngine? = null
    private var activeRouteSession: RouteSession? = null
    private var desiredPictureMode = PictureMode.FILL
    private var released = false
    private val healthPolicy = RebufferHealthPolicy(hasBackupSource = { hasBackupSource })
    /** Increments on every candidate start, reopen, resume, and session teardown. */
    private var sourceGeneration = 0L
    private var sourceStartedAtMs = 0L
    private var receivedMediaProgress = false
    /** One early switch per candidate: the threshold is a level, the switch happens once. */
    private var unstableCandidateHandled = false

    /**
     * 播放期间收到新的阵容时，**只更新后备候选**，不打断当前播放。
     *
     * 正在播放的那条线路保持不动；下一次自愈切线 / 重载会从新阵容里挑（顺序即新阵容的顺序）。
     * 这样"枢纽中途修好或换线"能在下一次重试被用上，而不是整场沿用开播那一刻的阵容。
     *
     * 返回 true 表示候选集合确有变化。
     */
    fun updateCandidates(requests: List<PlaybackRequest>): Boolean {
        val session = activeRouteSession ?: return false
        if (released || requests.isEmpty() || requests.any { it.channelId != activeChannelId }) return false
        val playing = activeRequests.getOrNull(activeSourceIndex) ?: return false
        val merged = buildList {
            add(playing)
            requests.forEach { candidate -> if (candidate != playing) add(candidate) }
        }
        if (merged == activeRequests) return false
        val previouslyHadBackup = hasBackupSource
        activeRouteSession = session.copy(route = session.route.copy(requests = merged))
        activeRequests = merged
        activeSourceIndex = 0
        val available = hasBackupSource
        if (previouslyHadBackup != available) scheduleFirstFrameFallback(available)
        scheduleStallFallbackIfNeeded()
        return true
    }

    /** Captures the selection epoch before asynchronous catalogue work, including A → B → A. */
    fun currentSelectionToken(): RouteSelectionToken? = activeRouteSession?.let {
        RouteSelectionToken(selectionGeneration, it.route.channelId)
    }

    fun updateCandidates(token: RouteSelectionToken, requests: List<PlaybackRequest>): Boolean {
        if (token.selectionGeneration != selectionGeneration || token.channelId != activeChannelId) return false
        return updateCandidates(requests)
    }

    fun selectTrack(sessionId: Long, kind: PlaybackTrackKind, id: String?): Boolean =
        sessionId != 0L && sessionId == activeSessionId && engine?.selectTrack(sessionId, kind, id) == true

    fun setPictureMode(mode: PictureMode) {
        desiredPictureMode = mode
        engine?.setPictureMode(mode)
    }

    var trackSnapshot: PlaybackTrackSnapshot? = null
        private set

    private var activeSessionId = 0L
    private var activeChannelId: String? = null
    private var activeRequests: List<PlaybackRequest> = emptyList()
    private var activeSourceIndex = 0
    private val hasBackupSource get() = nextAvailableBackup() != null
    // A catalogue refresh can append the just-failed source again, even when sorted last.
    private fun nextAvailableBackup(): Int? = (activeSourceIndex + 1..activeRequests.lastIndex)
        .firstOrNull { !isSourceCoolingDown(activeRequests[it]) }

    private var awaitingLiveRecoveryFrame = false
    private var recoveryStartedAtMs: Long? = null
    private var automaticReopens = 0
    private var renderedFirstFrame = false
    /** 最近一次"画面确实推进"的时刻（elapsedRealtime）；冻结判定与"稳定"判定都以它为准。 */
    private var lastPictureProgressAtMs = 0L
    /** 画面推进事件计数：判定"窗口内是否推进过"用计数，避免依赖时钟分辨率。 */
    private var pictureProgressCount = 0L
    private var openingStage = OpeningStage.CONNECTING
    private var bufferingGeneration = 0L
    private var frameProgressGeneration = 0L
    private var stablePlaybackGeneration = 0L
    private var paused = false
    private var pausedAtMs = 0L
    private var pendingRecoveryOnResume = false
    private var cooldownDueMs: Long? = null
    private var cooldownAttempt = 0
    private var recoveryGeneration = 0L
    private var terminalFailure = false

    /** One-based index for display, or zero when no channel is active. */
    val sourceIndex: Int
        get() = if (activeRequests.isEmpty()) 0 else activeSourceIndex + 1
    val sourceCount: Int
        get() = activeRequests.size

    fun select(request: PlaybackRequest) {
        select(listOf(request))
    }

    /** Selects one route in catalogue order. */
    fun select(requests: List<PlaybackRequest>) {
        selectRoute(PlaybackRoute(requests.first().channelId, requests))
    }

    /** Manual source pick: the user's choice is respected and health history never reorders it. */
    fun selectManualSource(request: PlaybackRequest) {
        select(request)
    }

    /** Invalidates slow catalogue selection work and tears down the old route immediately. */
    fun beginSelection(channelId: String): RouteSelectionToken {
        check(!released) { "Playback coordinator has been released" }
        val token = RouteSelectionToken(++selectionGeneration, channelId)
        deactivateCurrentRoute(notifyIdle = false)
        return token
    }

    /** beginSelection clears the active channel. Only the current, unconsumed generation can start. */
    fun isSelectionPending(token: RouteSelectionToken): Boolean =
        !released && activeRouteSession == null && token.selectionGeneration == selectionGeneration

    fun selectRoute(token: RouteSelectionToken, route: PlaybackRoute): RouteSession? {
        if (!isSelectionPending(token) || token.channelId != route.channelId) return null
        return activateRoute(route)
    }

    fun selectRequests(token: RouteSelectionToken, requests: List<PlaybackRequest>): RouteSession? {
        if (!isSelectionPending(token) || requests.isEmpty()) return null
        return selectRoute(token, PlaybackRoute(requests.first().channelId, requests))
    }

    /**
     * Manual source pick inside an existing selection: the user's candidate is the only one tried
     * first, and candidate health is not allowed to reorder it.
     */
    fun selectManualSource(token: RouteSelectionToken, request: PlaybackRequest): RouteSession? {
        return selectRequests(token, listOf(request))
    }

    fun selectRoute(route: PlaybackRoute): RouteSession {
        check(!released) { "Playback coordinator has been released" }
        selectionGeneration++
        deactivateCurrentRoute(notifyIdle = false)
        return activateRoute(route)
    }

    fun isActiveSession(sessionId: Long): Boolean {
        val active = activeRouteSession ?: return false
        return active.sessionId == sessionId &&
            activeSessionId == sessionId
    }

    private fun activateRoute(route: PlaybackRoute): RouteSession {
        val routeSession = RouteSession(nextSessionId++, route)
        activeRouteSession = routeSession
        activeSessionId = routeSession.sessionId
        activeChannelId = route.channelId
        activateNative(route)
        return routeSession
    }

    private fun activateNative(route: PlaybackRoute) {
        scheduler.cancelAll()
        cooldownDueMs = null
        cooldownAttempt = 0
        terminalFailure = false
        recoveryGeneration++
        // The repository orders automatic candidates. A manual pick contains just that line.
        activeRequests = route.requests.toList()
        activeSourceIndex = 0
        paused = false
        pendingRecoveryOnResume = false
        clearRecoveryBudget()
        ensureEngine()
        startActiveSource()
    }

    /**
     * Switches to the following configured source. Returns false when there is none.
     *
     * A manual switch records no candidate-health evidence: the user's choice is not a measurement of
     * the candidate they left. Only [onCandidateUnstable] and terminal errors record outcomes.
     */
    fun switchToNextSource(): Boolean {
        if (paused) return false
        if (activeSourceIndex >= activeRequests.lastIndex) return false
        onSwitchReason(PlaybackSwitchReason.MANUAL_SWITCH)
        switchToNextSourceInternal()
        return true
    }

    fun activeRequest(): PlaybackRequest? = activeRequests.getOrNull(activeSourceIndex)

    private fun switchToNextSourceInternal(index: Int = activeSourceIndex + 1) {
        activeSourceIndex = index
        terminalFailure = false
        cooldownDueMs = null
        recoveryGeneration++
        sourceGeneration++
        scheduler.cancelAll()
        startActiveSource(notifySourceChange = true)
    }

    fun pause() {
        if (activeRouteSession == null || paused) return
        paused = true
        pausedAtMs = elapsedRealtimeMs()
        recoveryGeneration++
        bufferingGeneration++
        frameProgressGeneration++
        stablePlaybackGeneration++
        sourceGeneration++
        healthPolicy.pause(pausedAtMs)
        scheduler.cancelAll()
        engine?.pause()
    }

    fun resume() {
        if (activeRouteSession == null || !paused) return
        paused = false
        // A resume starts a new source epoch: intervals opened before it can never be extended.
        sourceGeneration++
        lastPictureProgressAtMs = elapsedRealtimeMs()
        if (!renderedFirstFrame) sourceStartedAtMs += lastPictureProgressAtMs - pausedAtMs
        healthPolicy.resume(lastPictureProgressAtMs, sourceGeneration)
        if (terminalFailure) return
        if (cooldownDueMs != null) {
            scheduleCooldown()
            return
        }
        if (pendingRecoveryOnResume && activeSessionId != 0L) {
            reopenActiveSource()
            engine?.resume()
        } else {
            engine?.resume()
            if (activeSessionId != 0L) {
                if (renderedFirstFrame) {
                    scheduleFrameProgressFallback()
                    scheduleStablePlayback()
                } else {
                    scheduleFirstFrameFallback()
                }
            }
        }
    }

    fun stop() {
        if (released) return
        selectionGeneration++
        deactivateCurrentRoute(notifyIdle = true)
    }

    fun release() {
        if (released) return
        selectionGeneration++
        deactivateCurrentRoute(notifyIdle = true)
        // The engine is only torn down here, when the coordinator itself is going away. Selection
        // changes keep it: rebuilding the whole renderer chain on every channel change made each
        // zap pay a full engine construction.
        engine?.release()
        engine = null
        released = true
    }

    private fun deactivateCurrentRoute(notifyIdle: Boolean) {
        clearRouteState()
        if (notifyIdle) engine?.stop() else engine?.stopForSelectionChange()
        if (notifyIdle) onStateChanged(PlaybackUiState.Idle)
    }

    private fun clearRouteState() {
        scheduler.cancelAll()
        cooldownDueMs = null
        cooldownAttempt = 0
        terminalFailure = false
        recoveryGeneration++
        sourceGeneration++
        if (activeSessionId != 0L) {
            healthPolicy.endSource(elapsedRealtimeMs(), RebufferEndReason.SESSION_ENDED)
        }
        trackSnapshot = null
        activeRouteSession = null
        activeSessionId = 0L
        activeChannelId = null
        activeRequests = emptyList()
        activeSourceIndex = 0
        paused = false
        pendingRecoveryOnResume = false
        clearRecoveryBudget()
        renderedFirstFrame = false
        bufferingGeneration++
        frameProgressGeneration++
        stablePlaybackGeneration++
        unstableCandidateHandled = false
    }

    private fun ensureEngine(): PlaybackEngine {
        engine?.let { return it }
        val created = engineFactory.create()
        created.setPictureMode(desiredPictureMode)
        created.setEventListener(::onEngineEvent)
        engine = created
        return created
    }

    private fun onEngineEvent(event: PlaybackEvent) {
        if (event.sessionId != activeSessionId) return
        // Media3 can retry the format even while paused. Attach the new counters without
        // advancing the health policy, watch time, or opening stage.
        if (event is PlaybackEvent.Technical && event.update is PlaybackTechnicalUpdate.AttemptStarted) {
            activeRouteSession?.let { onFeedbackAttempt(it, event.update.metrics) }
            return
        }
        if (paused || pendingRecoveryOnResume || cooldownDueMs != null || terminalFailure) return
        // The health policy runs first and may leave for the next candidate. Everything below would
        // then be applied to the candidate that just replaced this one, so stop here instead.
        val observedSessionId = activeSessionId
        val observedSourceGeneration = sourceGeneration
        val wasBuffering = healthPolicy.bufferingStartedAtMs != null
        observeHealth(event)
        // The last native source may have entered cooldown while processing this very event.
        if (activeSessionId != observedSessionId || sourceGeneration != observedSourceGeneration || cooldownDueMs != null) return
        when (event) {
            is PlaybackEvent.Loading -> {
                onStateChanged(
                    if (renderedFirstFrame) {
                        PlaybackUiState.Buffering(activeChannelId.orEmpty())
                    } else {
                        PlaybackUiState.Loading(activeChannelId.orEmpty(), openingStage)
                    },
                )
                if (renderedFirstFrame && !wasBuffering) {
                    // Buffering is governed by the network stall deadline, including any pending freeze action.
                    frameProgressGeneration++
                    stablePlaybackGeneration++
                    scheduleStallFallbackIfNeeded()
                }
            }
            is PlaybackEvent.Ready -> {
                if (renderedFirstFrame) {
                    bufferingGeneration++
                    scheduler.cancelAll()
                    // Exclude buffering time without counting Ready as picture progress.
                    scheduleFrameProgressFallback(windowStartMs = elapsedRealtimeMs())
                    scheduleStablePlayback()
                }
                if (!renderedFirstFrame) openingStage = OpeningStage.PREPARING
                onStateChanged(if (renderedFirstFrame) PlaybackUiState.Ready(activeChannelId.orEmpty()) else PlaybackUiState.Loading(activeChannelId.orEmpty(), openingStage))
            }
            is PlaybackEvent.FirstFrame -> {
                val channelId = activeChannelId ?: return
                renderedFirstFrame = true
                awaitingLiveRecoveryFrame = false
                lastPictureProgressAtMs = elapsedRealtimeMs()
                pendingRecoveryOnResume = false
                bufferingGeneration++
                scheduler.cancelAll()
                onStateChanged(PlaybackUiState.Ready(channelId))
                onFirstFrame(channelId)
                scheduleFrameProgressFallback()
                scheduleStablePlayback()
            }
            is PlaybackEvent.VideoProgress -> {
                if (wasBuffering) bufferingGeneration++
                // 先记录"画面推进"，再重新布防：布防抓到的计数必须**已经包含这一次推进**，
                // 否则计时器到点会误判为"刚推进过"，画面冻结永远检测不到（2026-09-18 实证）。
                lastPictureProgressAtMs = elapsedRealtimeMs()
                pictureProgressCount++
                onPictureProgress()
                if (renderedFirstFrame) {
                    scheduleFrameProgressFallback()
                }
            }
            is PlaybackEvent.Technical -> {
                val next = when (val update = event.update) {
                    is PlaybackTechnicalUpdate.AttemptStarted -> return
                    is PlaybackTechnicalUpdate.StreamDeliverySelected -> openingStage
                    is PlaybackTechnicalUpdate.RuntimeGeneration -> if (update.reopened) {
                        trackSnapshot = null
                        if (!renderedFirstFrame) {
                            receivedMediaProgress = false
                            sourceStartedAtMs = elapsedRealtimeMs()
                            scheduleFirstFrameFallback()
                        }
                        OpeningStage.TRYING_ALTERNATIVE
                    } else {
                        openingStage
                    }
                    PlaybackTechnicalUpdate.PreparingPlayback -> {
                        if (!renderedFirstFrame && !receivedMediaProgress) {
                            receivedMediaProgress = true
                            if (hasBackupSource) scheduleFirstFrameFallback()
                        }
                        OpeningStage.PREPARING
                    }
                    is PlaybackTechnicalUpdate.TracksDetected -> {
                        trackSnapshot = PlaybackTrackSnapshot(event.sessionId, activeChannelId ?: return, update.tracks)
                        onTracksChanged()
                        if (update.tracks.isNotEmpty()) OpeningStage.PREPARING else openingStage
                    }
                }
                if (!renderedFirstFrame && next != openingStage) {
                    openingStage = next
                    onStateChanged(PlaybackUiState.Loading(activeChannelId.orEmpty(), openingStage))
                }
            }
            is PlaybackEvent.Ended -> handleFailure(PlaybackErrorKind.TEMPORARY_NETWORK, END_OF_LIVE_STREAM)
            is PlaybackEvent.Error -> handleFailure(event.kind, event.errorCode)
        }
    }

    private fun handleFailure(
        kind: PlaybackErrorKind,
        errorCode: Int,
        reason: PlaybackSwitchReason = when {
            kind == PlaybackErrorKind.BEHIND_LIVE_WINDOW -> PlaybackSwitchReason.BEHIND_LIVE_WINDOW
            errorCode == END_OF_LIVE_STREAM -> PlaybackSwitchReason.ENDED
            errorCode == FIRST_FRAME_TIMEOUT_ERROR_CODE -> PlaybackSwitchReason.FIRST_FRAME_TIMEOUT
            errorCode == FRAME_PROGRESS_TIMEOUT_ERROR_CODE -> PlaybackSwitchReason.FRAME_FREEZE
            else -> PlaybackSwitchReason.PLAYER_ERROR
        },
    ) {
        if (paused) return
        onSwitchReason(reason)
        renderedFirstFrame = false
        bufferingGeneration++
        frameProgressGeneration++
        stablePlaybackGeneration++
        scheduler.cancelAll()
        openingStage = OpeningStage.TRYING_ALTERNATIVE
        if (kind == PlaybackErrorKind.BEHIND_LIVE_WINDOW && activeRequest()?.isFlv() != true &&
            (!awaitingLiveRecoveryFrame || !hasBackupSource) && reserveRecoveryAttempt()
        ) {
            // A second window miss before a recovered picture is evidence to try the backup.
            sourceGeneration++
            beginSourceHealth()
            awaitingLiveRecoveryFrame = true
            onStateChanged(PlaybackUiState.Loading(activeChannelId.orEmpty(), openingStage))
            scheduleFirstFrameFallback()
            engine?.recoverToLive(activeSessionId)
            return
        }
        val timeout = errorCode == FIRST_FRAME_TIMEOUT_ERROR_CODE || errorCode == STALL_ERROR_CODE
        if (timeout && switchAfterFailure(kind)) return
        if (engine?.tryAlternative(activeSessionId, kind, errorCode) == true) {
            pendingRecoveryOnResume = false
            sourceGeneration++
            beginSourceHealth()
            onStateChanged(PlaybackUiState.Loading(activeChannelId.orEmpty(), openingStage))
            scheduleFirstFrameFallback()
            return
        }
        if (!timeout && switchAfterFailure(kind)) return
        if (kind == PlaybackErrorKind.AUTHORIZATION || kind == PlaybackErrorKind.UNSUPPORTED_FORMAT) {
            recordAttemptFailure(kind)
            terminalFailure = true
            pendingRecoveryOnResume = false
            engine?.stop()
            onStateChanged(PlaybackUiState.Failed(activeChannelId.orEmpty(), kind))
            return
        }
        scheduleReopenOrFail(kind)
    }

    private fun recordAttemptFailure(kind: PlaybackErrorKind) {
        if (kind == PlaybackErrorKind.OFFLINE || !isNetworkAvailable()) return
        activeRequest()?.let { onSourceAttemptFailed(it, kind) }
    }

    private fun switchAfterFailure(failureKind: PlaybackErrorKind): Boolean {
        val index = nextAvailableBackup() ?: return false
        activeRequest()?.let { onNativeSourceFailed(it, failureKind) }
        recordAttemptFailure(failureKind)
        switchToNextSourceInternal(index)
        return true
    }

    private fun beginSourceHealth() {
        awaitingLiveRecoveryFrame = false
        receivedMediaProgress = false
        sourceStartedAtMs = elapsedRealtimeMs()
        healthPolicy.beginSource(activeSessionId, sourceGeneration, sourceStartedAtMs)
        unstableCandidateHandled = false
    }

    private fun startActiveSource(notifySourceChange: Boolean = false) {
        val request = activeRequests.getOrNull(activeSourceIndex) ?: return
        renderedFirstFrame = false
        pendingRecoveryOnResume = false
        bufferingGeneration++
        frameProgressGeneration++
        stablePlaybackGeneration++
        beginSourceHealth()
        trackSnapshot = null
        openingStage = if (activeSourceIndex > 0) OpeningStage.TRYING_ALTERNATIVE else OpeningStage.CONNECTING
        onStateChanged(PlaybackUiState.Loading(request.channelId, openingStage))
        if (notifySourceChange) onActiveSourceChanged(request)
        val player = ensureEngine()
        scheduleFirstFrameFallback()
        player.play(activeSessionId, request)
    }

    /**
     * Feeds one engine event into the health state machine. Only the rebuffer policy decides whether
     * a candidate is unstable; this method merely records the evidence and, on the exact event that
     * crosses the threshold, leaves for the next candidate *before* Media3 raises 1002.
     */
    private fun observeHealth(event: PlaybackEvent) {
        val verdict = healthPolicy.onEvent(event, elapsedRealtimeMs())
        if (verdict.event != null) {
            // The hub feedback path needs this same evidence: a self-recovering rebuffer raises no
            // recovery action and no freeze segment, so nothing else in the report can see it.
            onRebufferCounted(verdict.event.durationMs)
        }
        if (verdict.unstable && !unstableCandidateHandled) {
            unstableCandidateHandled = true
            onCandidateUnstable()
        }
    }

    /** Spend the in-place recovery budget only when no healthy alternative remains. */
    private fun onCandidateUnstable() {
        onSwitchReason(PlaybackSwitchReason.REBUFFER_UNSTABLE)
        healthPolicy.endSource(elapsedRealtimeMs(), RebufferEndReason.SOURCE_SWITCHED)
        renderedFirstFrame = false
        bufferingGeneration++
        frameProgressGeneration++
        stablePlaybackGeneration++
        scheduler.cancelAll()
        openingStage = OpeningStage.TRYING_ALTERNATIVE
        if (switchAfterFailure(PlaybackErrorKind.TEMPORARY_NETWORK)) return
        scheduleReopenOrFail(PlaybackErrorKind.TEMPORARY_NETWORK)
    }

    private fun scheduleReopenOrFail(kind: PlaybackErrorKind) {
        // Invalidate the event which closed the previous buffering interval, including on cooldown.
        val generation = ++sourceGeneration
        if (!reserveRecoveryAttempt()) {
            recordAttemptFailure(kind)
            pendingRecoveryOnResume = false
            val delay = (30_000L * (1L shl cooldownAttempt.coerceAtMost(4))).coerceAtMost(300_000L)
            cooldownAttempt++
            cooldownDueMs = elapsedRealtimeMs() + delay
            recoveryGeneration++
            engine?.stop()
            onStateChanged(PlaybackUiState.Failed(activeChannelId.orEmpty(), kind, delay))
            scheduleCooldown()
            return
        }
        val observedSession = activeSessionId
        val delay = policy.retryDelaysMs.getOrElse(automaticReopens - 1) { policy.retryDelaysMs.lastOrNull() ?: 0L }
        onStateChanged(PlaybackUiState.Recovering(activeChannelId.orEmpty(), automaticReopens))
        pendingRecoveryOnResume = true
        scheduler.schedule(delay) {
            if (!paused && activeSessionId == observedSession && sourceGeneration == generation && pendingRecoveryOnResume) {
                reopenActiveSource()
            }
        }
    }

    private fun reopenActiveSource() {
        pendingRecoveryOnResume = false
        beginSourceHealth()
        openingStage = OpeningStage.CONNECTING
        onStateChanged(PlaybackUiState.Loading(activeChannelId.orEmpty(), openingStage))
        scheduleFirstFrameFallback()
        engine?.reopen(activeSessionId)
    }

    private fun scheduleCooldown() {
        val due = cooldownDueMs ?: return
        val session = activeSessionId
        val generation = recoveryGeneration
        scheduler.schedule((due - elapsedRealtimeMs()).coerceAtLeast(0L)) {
            if (!paused && activeSessionId == session && generation == recoveryGeneration && cooldownDueMs != null) {
                cooldownDueMs = null
                recoveryGeneration++
                activeSourceIndex = 0
                sourceGeneration++
                clearRecoveryBudget()
                startActiveSource(notifySourceChange = true)
            }
        }
    }

    private fun scheduleStallFallbackIfNeeded() {
        if (!renderedFirstFrame || paused) return
        val startMs = healthPolicy.bufferingStartedAtMs ?: return
        val observedSession = activeSessionId
        val observedGeneration = ++bufferingGeneration
        val limitMs = healthPolicy.stallLimitMs
        val deadlineMs = startMs + limitMs
        scheduler.schedule((deadlineMs - elapsedRealtimeMs()).coerceAtLeast(0L)) {
            if (!paused && activeSessionId == observedSession && bufferingGeneration == observedGeneration) {
                val reason = if (limitMs == RebufferHealthPolicy.BACKUP_REBUFFER_LIMIT_MS) {
                    PlaybackSwitchReason.STALL_BACKUP_TIMEOUT
                } else {
                    PlaybackSwitchReason.STALL_LAST_TIMEOUT
                }
                handleFailure(PlaybackErrorKind.TEMPORARY_NETWORK, STALL_ERROR_CODE, reason)
            }
        }
    }

    // Arm on candidate start, not on Loading. A lineup change may change the limit, never the start.
    private fun scheduleFirstFrameFallback(available: Boolean = hasBackupSource) {
        engine?.setHasBackupSource(available)
        if (renderedFirstFrame || paused || terminalFailure || pendingRecoveryOnResume || cooldownDueMs != null) return
        val observedSession = activeSessionId
        val observedGeneration = ++bufferingGeneration
        val timeoutMs = when {
            !available -> LAST_SOURCE_FIRST_FRAME_MS
            receivedMediaProgress -> FIRST_FRAME_WITH_PROGRESS_MS
            else -> FIRST_FRAME_WITH_BACKUP_MS
        }
        val deadlineMs = sourceStartedAtMs + timeoutMs
        // While awaiting the first frame this is the only active watchdog.
        scheduler.cancelAll()
        scheduler.schedule((deadlineMs - elapsedRealtimeMs()).coerceAtLeast(0L)) {
            if (!paused && !renderedFirstFrame && activeSessionId == observedSession &&
                bufferingGeneration == observedGeneration
            ) {
                handleFailure(PlaybackErrorKind.TEMPORARY_NETWORK, FIRST_FRAME_TIMEOUT_ERROR_CODE)
            }
        }
    }

    private fun scheduleFrameProgressFallback(windowStartMs: Long = lastPictureProgressAtMs) {
        if (!renderedFirstFrame || paused) return
        val observedSession = activeSessionId
        val observedGeneration = ++frameProgressGeneration
        val observedProgressCount = pictureProgressCount
        scheduler.schedule(FRAME_PROGRESS_TIMEOUT_MS) {
            if (paused || !renderedFirstFrame || activeSessionId != observedSession) return@schedule
            // 画面在此期间确实推进过 → 不是冻结。
            if (pictureProgressCount > observedProgressCount) return@schedule
            // 只有在本次布防仍然有效时才触发动作，避免与恢复阶梯重复触发。
            if (frameProgressGeneration != observedGeneration) return@schedule
            // 安全阀：真实广播本就有静止画面（字幕版、静止图、黑场），
            // 持续到 PICTURE_FREEZE_ACTION_MS 才进恢复阶梯。
            val frozenForMs = elapsedRealtimeMs() - windowStartMs
            if (frozenForMs < PICTURE_FREEZE_ACTION_MS) {
                scheduler.schedule(PICTURE_FREEZE_ACTION_MS - frozenForMs) {
                    if (!paused && renderedFirstFrame && activeSessionId == observedSession &&
                        frameProgressGeneration == observedGeneration && pictureProgressCount == observedProgressCount
                    ) handleFailure(PlaybackErrorKind.DECODER, FRAME_PROGRESS_TIMEOUT_ERROR_CODE)
                }
                return@schedule
            }
            handleFailure(PlaybackErrorKind.DECODER, FRAME_PROGRESS_TIMEOUT_ERROR_CODE)
        }
    }

    private fun scheduleStablePlayback() {
        if (!renderedFirstFrame || paused) return
        val observedSession = activeSessionId
        val observedGeneration = ++stablePlaybackGeneration
        val observedProgressCount = pictureProgressCount
        scheduler.schedule(policy.stablePlaybackBeforeResetMs) {
            if (
                activeSessionId == observedSession &&
                stablePlaybackGeneration == observedGeneration &&
                renderedFirstFrame &&
                !paused
            ) {
                // 「稳定」必须以画面为准：窗口内画面必须推进过，且此刻没有停住。
                // 否则一条"播放器报就绪、画面冻着"的线会被判稳定，进而重置恢复预算，
                // 于是陷入"每几分钟试两次 → 判成功 → 再等一分钟"的死循环（2026-09-17 实证）。
                val pictureAdvanced = pictureProgressCount > observedProgressCount
                val pictureMovingNow = elapsedRealtimeMs() - lastPictureProgressAtMs < FRAME_PROGRESS_TIMEOUT_MS
                if (!pictureAdvanced || !pictureMovingNow) {
                    return@schedule
                }
                engine?.onPlaybackStable(observedSession)
                activeRequest()?.let(onPlaybackStable)
                cooldownAttempt = 0
                clearRecoveryBudget()
            }
        }
    }

    private fun reserveRecoveryAttempt(): Boolean {
        val now = elapsedRealtimeMs()
        val startedAt = recoveryStartedAtMs ?: now.also { recoveryStartedAtMs = it }
        if (automaticReopens >= policy.maxAutomaticReopens || now - startedAt > policy.maxActiveRecoveryMs) return false
        automaticReopens++
        return true
    }

    private fun clearRecoveryBudget() {
        recoveryStartedAtMs = null
        automaticReopens = 0
    }

    private companion object {
        const val END_OF_LIVE_STREAM = -10_001
        const val STALL_ERROR_CODE = -10_002
        const val FIRST_FRAME_TIMEOUT_ERROR_CODE = -10_003
        const val FRAME_PROGRESS_TIMEOUT_ERROR_CODE = -10_004
        const val FIRST_FRAME_WITH_BACKUP_MS = 5_500L
        const val FIRST_FRAME_WITH_PROGRESS_MS = 13_000L
        const val LAST_SOURCE_FIRST_FRAME_MS = 15_000L
        const val FRAME_PROGRESS_TIMEOUT_MS = 6_000L
        /** 画面持续不推进到这个时长才动手自愈；更短的静止可能只是字幕版/静止图。 */
        const val PICTURE_FREEZE_ACTION_MS = 15_000L
    }
}
enum class OpeningStage { CONNECTING, PREPARING, TRYING_ALTERNATIVE }

sealed interface PlaybackUiState {
    data object Idle : PlaybackUiState
    data class Loading(val channelId: String, val stage: OpeningStage = OpeningStage.CONNECTING) : PlaybackUiState
    data class Buffering(val channelId: String) : PlaybackUiState
    data class Ready(val channelId: String) : PlaybackUiState
    data class Recovering(val channelId: String, val attempt: Int) : PlaybackUiState
    data class Failed(val channelId: String, val kind: PlaybackErrorKind, val autoRetryInMs: Long? = null) : PlaybackUiState
}
