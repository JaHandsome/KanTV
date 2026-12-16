package com.kantv.app.update

import java.util.concurrent.atomic.AtomicBoolean

/** One automatic attempt per process (or every [MANIFEST_CHECK_INTERVAL_MS]), unless deferred. */
internal class AutomaticUpdateAttempt {
    private val reserved = AtomicBoolean(false)
    private val inFlight = AtomicBoolean(false)

    fun reserve(returningFromPermission: Boolean): Boolean =
        returningFromPermission || reserved.compareAndSet(false, true)

    fun reserveIfDue(
        returningFromPermission: Boolean,
        nowMs: Long,
        lastCheckAtMs: Long,
        intervalMs: Long = MANIFEST_CHECK_INTERVAL_MS,
    ): Boolean {
        if (returningFromPermission) return true
        if (reserved.compareAndSet(false, true)) return true
        return lastCheckAtMs > 0L && nowMs - lastCheckAtMs >= intervalMs && !inFlight.get()
    }

    fun begin(): Boolean = inFlight.compareAndSet(false, true)

    fun finish() {
        inFlight.set(false)
    }

    suspend fun runIfIdle(flow: suspend () -> Unit) {
        if (!begin()) return
        try {
            flow()
        } finally {
            finish()
        }
    }

    fun retryWhenForeground() {
        reserved.set(false)
    }

    companion object {
        const val MANIFEST_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1_000L
    }
}
