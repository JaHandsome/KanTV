package com.kantv.app.playback

import androidx.annotation.IntRange

/**
 * DASH + ClearKey 的播放期 DRM 参数。
 * 只携带 EME key response（内联密钥）与 uuid，不携带任何凭据或原始 URL。
 */
data class DrmRequest(
    /** 必须为 ClearKey 的 uuid；默认 Widevine 会导致 ClearKey 内容黑屏。 */
    val uuid: String,
    /** EME ClearKey key response。 */
    val keyResponseJson: String,
)

enum class RouteSourceKind { HUB, M3U }

data class PlaybackRequest(
    val channelId: String,
    val uri: String,
    val mimeType: String? = null,
    val requestHeaders: Map<String, String> = emptyMap(),
    val preferredKernel: PlaybackKernel? = null,
    /** 枢纽 route 字段（服务端下发，客户端不推断）。非枢纽来源为 null。 */
    val hubRoute: String? = null,
    /** 枢纽线路的 url_key（40 位哈希）。回流只上报它，绝不上报原始 URL。 */
    val hubUrlKey: String? = null,
    /** 仅有 dash-clearkey 线路会带上。 */
    val drm: DrmRequest? = null,
    /**
     * 服务端枢纽下发的清晰度档位（[SourceQuality.NONE] 表示没有权威元数据）。
     *
     * 只允许由 `HubRoutePlan` 填充：绝不从 URL、文件名或请求头推断分辨率。手动选择线路时该
     * 字段不参与任何重排。
     */
    val quality: Int = SourceQuality.NONE,
    val mediaLabel: String? = null,
    val routeSourceKind: RouteSourceKind = if (hubRoute != null) RouteSourceKind.HUB else RouteSourceKind.M3U,
)

data class PlaybackCompatibility(
    val preferredKernel: PlaybackKernel? = null,
)

/** Generic compatibility defaults. Device-gated exceptions are intentionally not enabled. */
object PlaybackCompatibilityPolicy {
    fun forChannel(_identity: String?, _channelId: String): PlaybackCompatibility = PlaybackCompatibility()
}

enum class PlaybackTrackKind { VIDEO, AUDIO, SUBTITLE, OTHER }

enum class StreamDeliveryStrategy {
    DIRECT,
    // Historical diagnostic codes. Their persisted ordinals must stay fixed.
    HLS_PARALLEL_PREFETCH,
    HLS_CACHED_PLAYLIST,
}

enum class StreamDeliveryReason {
    DEFAULT,
    PREFETCH_ENABLED,
    MASTER_PLAYLIST,
    ENCRYPTED_PLAYLIST,
    INITIALIZATION_SEGMENT,
    INVALID_MEDIA_PLAYLIST,
    PREFETCH_NETWORK_FAILURE,
    UNSUPPORTED_CODEC,
    UNVERIFIED_BOOTSTRAP,
    BYTE_RANGE_PLAYLIST,
    GAP_PLAYLIST,
    LOW_LATENCY_PLAYLIST,
    PREFETCH_PENDING,
}

data class PlaybackTrackInfo(
    val kind: PlaybackTrackKind,
    val codec: String?,
    val mimeType: String?,
    val language: String?,
    val width: Int? = null,
    val height: Int? = null,
    val frameRate: Float? = null,
    val channelCount: Int? = null,
    val sampleRate: Int? = null,
    val selected: Boolean = false,
    val supported: Boolean = true,
    val selectionId: String? = null,
    val label: String? = null,
)

enum class KernelSelectionReason {
    DEFAULT,
    SOURCE_COMPATIBILITY,
    LEARNED_PREFERENCE,
    MANUAL_REOPEN,
    FIRST_FRAME_TIMEOUT,
    FRAME_STALLED,
    BUFFERING_TIMEOUT,
    FORMAT_UNSUPPORTED,
    DECODER_ERROR,
    STREAM_ENDED,
    OTHER_ERROR,
}

data class PlaybackTrackSnapshot(
    val sessionId: Long,
    val channelId: String,
    val tracks: List<PlaybackTrackInfo>,
)

sealed interface PlaybackTechnicalUpdate {
    data object PreparingPlayback : PlaybackTechnicalUpdate
    data class RuntimeGeneration(val generation: Long) : PlaybackTechnicalUpdate
    data class StreamDeliverySelected(
        val strategy: StreamDeliveryStrategy,
        val reason: StreamDeliveryReason,
    ) : PlaybackTechnicalUpdate

    data class KernelSelected(
        val kernel: PlaybackKernel,
        val reason: KernelSelectionReason,
    ) : PlaybackTechnicalUpdate

    data class TracksDetected(
        val tracks: List<PlaybackTrackInfo>,
    ) : PlaybackTechnicalUpdate
}

enum class PlaybackErrorKind {
    OFFLINE,
    TEMPORARY_NETWORK,
    AUTHORIZATION,
    BEHIND_LIVE_WINDOW,
    UNSUPPORTED_FORMAT,
    DECODER,
    UNKNOWN,
}

sealed interface PlaybackEvent {
    val sessionId: Long

    data class Loading(override val sessionId: Long) : PlaybackEvent
    data class Ready(override val sessionId: Long) : PlaybackEvent
    data class FirstFrame(override val sessionId: Long) : PlaybackEvent
    data class VideoProgress(
        override val sessionId: Long,
        val presentationTimeUs: Long,
    ) : PlaybackEvent
    data class Technical(
        override val sessionId: Long,
        val update: PlaybackTechnicalUpdate,
    ) : PlaybackEvent
    data class Ended(override val sessionId: Long) : PlaybackEvent
    data class Error(
        override val sessionId: Long,
        val kind: PlaybackErrorKind,
        val errorCode: Int,
    ) : PlaybackEvent
}

data class RecoveryPolicy(
    @param:IntRange(from = 0) val maxAutomaticReopens: Int = 2,
    @param:IntRange(from = 1) val maxActiveRecoveryMs: Long = 30_000,
    @param:IntRange(from = 1) val stablePlaybackBeforeResetMs: Long = 60_000,
    val retryDelaysMs: List<Long> = listOf(1_000, 2_000),
)

enum class BufferProfile(
    val minBufferMs: Int,
    val maxBufferMs: Int,
    val playbackBufferMs: Int,
    val rebufferMs: Int,
) {
    UPSTREAM_BASELINE(25_000, 45_000, 1_000, 3_000),
}
