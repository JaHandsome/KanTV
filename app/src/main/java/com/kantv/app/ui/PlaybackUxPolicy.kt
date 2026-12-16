package com.kantv.app.ui

import com.kantv.app.epg.EpgChannelSchedule
import com.kantv.app.playback.PlaybackErrorKind
import com.kantv.app.playback.PlaybackRouteClassifier
import com.kantv.app.playback.PlaybackStatusCopy
import com.kantv.app.playback.PlaybackUiState

/**
 * Pure TV UX & playback orchestration policies for [com.kantv.app.MainActivity].
 *
 * Kept Android-free so cold-start key handling, lifecycle flag restoration, rapid-zap
 * debouncing, failure Hub-sync retry/fallback, and calm status/OSD copy are covered by JVM tests.
 */
internal object PlaybackUxPolicy {
    const val ZAP_DEBOUNCE_MS = 250L
    const val CHANNEL_OSD_DURATION_MS = 2_500L
    const val EPG_PREWARM_DELAY_MS = 2_000L
    const val TERMINAL_FALLBACK_DELAY_MS = 1_200L

    /**
     * Startup list render freeze only needs to swallow a navigation key when the user is on a
     * browse list (`GROUPS`/`CHANNELS`) AND a background catalog update arrived while frozen.
     * Never consume the first key in `FULLSCREEN` or when no pending catalog update exists.
     */
    fun shouldConsumeStartupThawKey(
        isBrowseListScreen: Boolean,
        hasPendingCatalogUpdate: Boolean,
        isNavigationKey: Boolean,
    ): Boolean = isBrowseListScreen && hasPendingCatalogUpdate && isNavigationKey

    /**
     * [com.kantv.app.playback.PlaybackCoordinator.resume] does not emit Loading/Ready on normal
     * resume; re-acquire [com.kantv.app.playback.PlaybackActivityFlag] when resuming an active,
     * non-terminal native playback session.
     */
    fun shouldReacquireNativePlaybackOnResume(
        state: PlaybackUiState,
        hasActiveNativeRequest: Boolean,
    ): Boolean = hasActiveNativeRequest && state !is PlaybackUiState.Idle && state !is PlaybackUiState.Failed

    /**
     * Selecting the already-active channel without a manual source override dismisses Browse back
     * to fullscreen instead of tearing down and reconnecting the live stream.
     */
    fun shouldDismissInsteadOfRestart(
        requestedChannelId: String,
        sourceIndex: Int?,
        activeChannelId: String?,
        playbackState: PlaybackUiState,
        webPlayerClosed: Boolean,
        hasActiveSession: Boolean,
    ): Boolean =
        sourceIndex == null &&
            !webPlayerClosed &&
            hasActiveSession &&
            activeChannelId == requestedChannelId &&
            playbackState !is PlaybackUiState.Idle &&
            playbackState !is PlaybackUiState.Failed

    /** Paired Hub builds receive channels via HubSubscriptionCoordinator; never duplicate via /live.m3u. */
    fun shouldAutoImportDefaultNasM3u(hubConfigured: Boolean): Boolean = !hubConfigured

    enum class FailureAction {
        SYNC_HUB_FIRST,
        WAIT_FOR_AUTO_RETRY,
        TERMINAL_FALLBACK,
    }

    fun decideFailureAction(
        state: PlaybackUiState.Failed,
        hubConfigured: Boolean,
        alreadyTriedHubSyncRetry: Boolean,
    ): FailureAction = when {
        hubConfigured && !alreadyTriedHubSyncRetry -> FailureAction.SYNC_HUB_FIRST
        state.autoRetryInMs == null -> FailureAction.TERMINAL_FALLBACK
        else -> FailureAction.WAIT_FOR_AUTO_RETRY
    }

    enum class PostFailureHubSyncAction {
        RETRY_ONCE,
        WAIT_FOR_AUTO_RETRY,
        TERMINAL_FALLBACK,
    }

    fun decidePostFailureHubSyncAction(
        appliedNewerPayload: Boolean,
        autoRetryInMs: Long?,
    ): PostFailureHubSyncAction = when {
        appliedNewerPayload -> PostFailureHubSyncAction.RETRY_ONCE
        autoRetryInMs == null -> PostFailureHubSyncAction.TERMINAL_FALLBACK
        else -> PostFailureHubSyncAction.WAIT_FOR_AUTO_RETRY
    }

    sealed interface TerminalFallback {
        data class PreviousChannel(val channelId: String) : TerminalFallback
        data object OpenBrowse : TerminalFallback
        data object OpenSettings : TerminalFallback
    }

    fun decideTerminalFallback(
        failedChannelId: String,
        previousChannelId: String?,
        availableChannelIds: Set<String>,
    ): TerminalFallback = when {
        !previousChannelId.isNullOrBlank() &&
            previousChannelId != failedChannelId &&
            previousChannelId in availableChannelIds -> TerminalFallback.PreviousChannel(previousChannelId)
        availableChannelIds.isNotEmpty() -> TerminalFallback.OpenBrowse
        else -> TerminalFallback.OpenSettings
    }

    enum class ResumePostStopAction {
        RUN_PENDING_TERMINAL_FALLBACK,
        RUN_TERMINAL_FALLBACK_FOR_FAILED,
        RENDER_CURRENT_STATE,
        NONE,
    }

    /**
     * Decides how `onStart()` should recover UI/fallback after `onStop()` cancelled in-flight
     * failure Hub sync or terminal fallback delays and hid the overlay spinner.
     */
    fun decideResumePostStopAction(
        isFullscreen: Boolean,
        hasPendingTerminalFallback: Boolean,
        state: PlaybackUiState,
    ): ResumePostStopAction = when {
        !isFullscreen -> ResumePostStopAction.NONE
        hasPendingTerminalFallback -> ResumePostStopAction.RUN_PENDING_TERMINAL_FALLBACK
        state is PlaybackUiState.Failed && state.autoRetryInMs == null ->
            ResumePostStopAction.RUN_TERMINAL_FALLBACK_FOR_FAILED
        state is PlaybackUiState.Failed ||
            state is PlaybackUiState.Loading ||
            state is PlaybackUiState.Buffering ||
            state is PlaybackUiState.Recovering -> ResumePostStopAction.RENDER_CURRENT_STATE
        else -> ResumePostStopAction.NONE
    }

    sealed interface NativeStatusDisplay {
        data object Hidden : NativeStatusDisplay
        data class Spinner(val line: PlaybackStatusCopy.Line) : NativeStatusDisplay
        data class Recovered(val line: PlaybackStatusCopy.Line) : NativeStatusDisplay
    }

    /**
     * Maps native [PlaybackUiState] to calm [PlaybackStatusCopy] output:
     * - Loading hides elapsed seconds until >= [PlaybackStatusCopy.FIRST_HINT_SECONDS] (10s).
     * - Recovering hides retry caps (no `1/2`).
     * - Ready shows a 1.5s "已自动恢复" confirmation only when recovery actually happened.
     */
    fun nativeStatusDisplay(
        state: PlaybackUiState,
        channelName: String,
        elapsedSeconds: Long,
        hadRecovery: Boolean,
        syncingHubAfterFailure: Boolean = false,
    ): NativeStatusDisplay = when (state) {
        PlaybackUiState.Idle -> NativeStatusDisplay.Hidden
        is PlaybackUiState.Loading -> NativeStatusDisplay.Spinner(
            PlaybackStatusCopy.loading(
                channelName = channelName,
                elapsedSeconds = elapsedSeconds,
                recoveryAttempt = 0,
                recoveryBudget = 1,
            ),
        )
        is PlaybackUiState.Buffering -> NativeStatusDisplay.Spinner(
            PlaybackStatusCopy.Line(headline = "正在缓冲", detail = "请稍候"),
        )
        is PlaybackUiState.Recovering -> {
            val attempt = state.attempt.coerceAtLeast(1)
            NativeStatusDisplay.Spinner(
                PlaybackStatusCopy.loading(
                    channelName = channelName,
                    elapsedSeconds = elapsedSeconds,
                    recoveryAttempt = attempt,
                    recoveryBudget = attempt.coerceAtLeast(2),
                ),
            )
        }
        is PlaybackUiState.Ready ->
            if (hadRecovery) NativeStatusDisplay.Recovered(PlaybackStatusCopy.recovered())
            else NativeStatusDisplay.Hidden
        is PlaybackUiState.Failed -> when {
            syncingHubAfterFailure -> NativeStatusDisplay.Spinner(
                PlaybackStatusCopy.Line(headline = "信号暂不可用", detail = "正在检查新线路，请稍候"),
            )
            state.autoRetryInMs != null -> {
                val retrySeconds = (state.autoRetryInMs / 1_000L).coerceAtLeast(1L)
                val headline = if (state.kind == PlaybackErrorKind.OFFLINE) {
                    "网络已断开"
                } else {
                    "信号暂不可用，正在等待重试"
                }
                NativeStatusDisplay.Spinner(
                    PlaybackStatusCopy.Line(
                        headline = headline,
                        detail = "约 $retrySeconds 秒后自动再试 · 按确认可换台",
                    ),
                )
            }
            else -> NativeStatusDisplay.Spinner(
                PlaybackStatusCopy.Line(
                    headline = "${channelName.ifBlank { "这个频道" }} 暂时无法播放",
                    detail = terminalFailureDetail(state.kind),
                ),
            )
        }
    }

    fun terminalFailureDetail(kind: PlaybackErrorKind): String = when (kind) {
        PlaybackErrorKind.OFFLINE -> "请检查网络连接 · 按返回键换个频道"
        else -> "正在为您返回其他频道"
    }

    fun sanitizeBlockedMessage(rawMessage: String): String =
        if (rawMessage == PlaybackRouteClassifier.EMPTY_ROUTE_MESSAGE || rawMessage.contains("导入播放源")) {
            "这个频道暂时无法播放"
        } else {
            rawMessage
        }

    data class ChannelOsdContent(
        val title: String,
        val subtitle: String?,
    )

    fun channelOsdContent(
        channelName: String,
        isFavorite: Boolean,
        schedule: EpgChannelSchedule?,
        nowMs: Long,
    ): ChannelOsdContent {
        val cleanName = channelName.ifBlank { "当前频道" }
        val title = if (isFavorite) "★ $cleanName" else cleanName
        val window = schedule?.window(nowMs)
        val subtitle = when {
            window?.current != null -> "正在播：${window.current.title}"
            window?.next != null -> "接下来：${window.next.title}"
            else -> null
        }
        return ChannelOsdContent(title = title, subtitle = subtitle)
    }
}

/**
 * Pure rapid-zap state accumulator for fullscreen UP/DOWN channel stepping.
 * Consecutive presses advance relative to the pending target so intermediate channels are skipped.
 */
internal class ChannelZapDebouncer {
    var pendingChannelId: String? = null
        private set

    fun <T> step(
        channels: List<T>,
        activeChannelId: String?,
        offset: Int,
        idOf: (T) -> String,
    ): T? {
        if (channels.isEmpty()) return null
        val anchorId = pendingChannelId ?: activeChannelId
        val currentIndex = channels.indexOfFirst { idOf(it) == anchorId }.takeIf { it >= 0 } ?: 0
        val target = channels[(currentIndex + offset).mod(channels.size)]
        pendingChannelId = idOf(target)
        return target
    }

    fun <T> consumePending(channels: List<T>, idOf: (T) -> String): T? {
        val targetId = pendingChannelId ?: return null
        pendingChannelId = null
        return channels.firstOrNull { idOf(it) == targetId }
    }

    fun clear() {
        pendingChannelId = null
    }
}
