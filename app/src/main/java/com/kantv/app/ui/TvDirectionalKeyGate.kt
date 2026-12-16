package com.kantv.app.ui

import android.view.KeyEvent

/** Accepts a TV remote whose first directional DOWN may already have repeatCount=1. */
internal class TvDirectionalKeyGate {
    private var downKey: Int? = null

    fun shouldHandleDown(keyCode: Int, repeatCount: Int): Boolean {
        if (repeatCount == 0 || downKey != keyCode) {
            downKey = keyCode
            return true
        }
        return false
    }

    fun release(keyCode: Int) {
        if (downKey == keyCode) downKey = null
    }

    fun reset() {
        downKey = null
    }

    /**
     * Releases any latched directional key on ACTION_UP before delegating to overlay/menu branches,
     * so a DPAD_RIGHT press that opens a menu cannot leave the gate latched after the menu closes.
     */
    inline fun <T> dispatchBeforeOverlay(
        action: Int,
        keyCode: Int,
        overlayShowing: Boolean,
        onOverlay: () -> T,
        onContinue: () -> T,
    ): T {
        if (action == KeyEvent.ACTION_UP) release(keyCode)
        return if (overlayShowing) onOverlay() else onContinue()
    }
}
