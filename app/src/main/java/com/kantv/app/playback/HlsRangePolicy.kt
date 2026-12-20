package com.kantv.app.playback

/** One instance per playback attempt. Only complete, eligible segments contribute samples. */
internal class HlsRangePolicy(private val metrics: PlaybackAttemptMetrics? = null) {
    enum class Mode { SINGLE, PROBING, DUAL, COOLDOWN }

    private var mode = Mode.SINGLE
    private var consecutive = 0
    private var missedProbes = 0
    private var lastSingleMs = 0L
    private var retryAtMs = 0L

    init {
        metrics?.onRangeMode(mode)
    }

    @Synchronized
    fun modeAt(nowMs: Long): Mode {
        if (mode == Mode.COOLDOWN && nowMs >= retryAtMs) transition(Mode.SINGLE)
        return mode
    }

    @Synchronized
    fun complete(startMode: Mode, durationMs: Long, downloadMs: Long, bodyMs: Long, nowMs: Long) {
        if (startMode != mode || durationMs <= 0 || downloadMs <= 0) return
        val ratio = downloadMs.toDouble() / durationMs
        when (mode) {
            Mode.SINGLE -> {
                lastSingleMs = downloadMs
                val limited = ratio >= 0.90 && bodyMs.toDouble() / downloadMs >= 0.40
                consecutive = if (limited) consecutive + 1 else 0
                if (consecutive == 2) transition(Mode.PROBING)
            }
            Mode.PROBING -> {
                // Two of at most three probes must save 15% and stay close to real time.
                if (ratio < 1.05 && downloadMs <= lastSingleMs * 0.85) {
                    if (++consecutive == 2) transition(Mode.DUAL)
                } else if (++missedProbes == 2) failed(nowMs)
            }
            Mode.DUAL -> {
                if (ratio >= 1.15) failed(nowMs) else consecutive = 0
            }
            Mode.COOLDOWN -> Unit
        }
    }

    @Synchronized
    fun failed(nowMs: Long) {
        if (mode != Mode.PROBING && mode != Mode.DUAL) return
        if (mode == Mode.DUAL && ++consecutive < 2) return
        coolDownUntil(nowMs + 20_000L)
    }

    @Synchronized
    fun coolDownUntil(deadlineMs: Long) {
        transition(Mode.COOLDOWN)
        retryAtMs = maxOf(retryAtMs, deadlineMs)
    }

    private fun transition(next: Mode) {
        mode = next
        metrics?.onRangeMode(next)
        consecutive = 0
        missedProbes = 0
    }
}
