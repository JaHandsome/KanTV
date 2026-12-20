package com.kantv.app.playback

/** A new instance for each open or live seek. Late HTTP callbacks retain only their own instance. */
class PlaybackAttemptMetrics internal constructor(
    private val sessionId: Long,
    private val openGeneration: Long,
    internal val weakLiveOffsetMs: Long? = null,
) {
    @Volatile internal var rangeMode: String? = null
        private set
    @Volatile internal var rangeRateLimited = false
        private set
    internal var droppedFrames = 0
        private set

    // Serialized by the owning policy. Cooldown and returning to single never lower the peak.
    internal fun onRangeMode(mode: HlsRangePolicy.Mode) {
        when (mode) {
            HlsRangePolicy.Mode.SINGLE -> if (rangeMode == null) rangeMode = "single"
            HlsRangePolicy.Mode.PROBING -> if (rangeMode != "dual") rangeMode = "probing"
            HlsRangePolicy.Mode.DUAL -> rangeMode = "dual"
            HlsRangePolicy.Mode.COOLDOWN -> Unit
        }
    }

    internal fun onRateLimited() {
        rangeRateLimited = true
    }

    internal fun onDroppedFrames(sessionId: Long, generation: Long, count: Int) {
        if (this.sessionId == sessionId && openGeneration == generation && count > 0) {
            droppedFrames += count
        }
    }
}

enum class PlaybackSwitchReason(val code: String) {
    STALL_BACKUP_TIMEOUT("stall_backup_timeout"),
    STALL_LAST_TIMEOUT("stall_last_timeout"),
    REBUFFER_UNSTABLE("rebuffer_unstable"),
    FIRST_FRAME_TIMEOUT("first_frame_timeout"),
    FRAME_FREEZE("frame_freeze"),
    BEHIND_LIVE_WINDOW("behind_live_window"),
    ENDED("ended"),
    PLAYER_ERROR("player_error"),
    MANUAL_SWITCH("manual_switch"),
}
