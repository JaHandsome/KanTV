package com.kantv.app.playback

/** One instance per playback attempt. Only complete, eligible segments contribute samples. */
internal class HlsRangePolicy {
    enum class Mode { SINGLE, PROBING, DUAL, COOLDOWN }

    private var mode = Mode.SINGLE
    private var consecutive = 0
    private var lastSingleMs = 0L
    private var retryAtMs = 0L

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
                if (ratio >= 0.95 || downloadMs > lastSingleMs * 0.85) {
                    failed(nowMs)
                } else if (++consecutive == 2) {
                    transition(Mode.DUAL)
                }
            }
            Mode.DUAL -> {
                consecutive = if (ratio >= 1.15) consecutive + 1 else 0
                if (consecutive == 2) failed(nowMs)
            }
            Mode.COOLDOWN -> Unit
        }
    }

    @Synchronized
    fun failed(nowMs: Long) {
        if (mode != Mode.PROBING && mode != Mode.DUAL) return
        transition(Mode.COOLDOWN)
        retryAtMs = nowMs + 60_000L
    }

    private fun transition(next: Mode) {
        mode = next
        consecutive = 0
    }
}
