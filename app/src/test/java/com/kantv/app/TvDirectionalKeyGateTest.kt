package com.kantv.app

import android.view.KeyEvent
import com.kantv.app.ui.TvDirectionalKeyGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvDirectionalKeyGateTest {
    @Test
    fun malformedFirstDirectionalRepeatIsAcceptedOnlyOnceUntilRelease() {
        val gate = TvDirectionalKeyGate()

        assertTrue(gate.shouldHandleDown(21, 1))
        assertFalse(gate.shouldHandleDown(21, 2))
        gate.release(21)
        assertTrue(gate.shouldHandleDown(21, 1))
    }

    @Test
    fun ordinaryNewDirectionalPressIsAlwaysAccepted() {
        val gate = TvDirectionalKeyGate()

        assertTrue(gate.shouldHandleDown(21, 0))
        assertFalse(gate.shouldHandleDown(21, 1))
        assertTrue(gate.shouldHandleDown(21, 0))
        assertTrue(gate.shouldHandleDown(22, 1))
    }

    @Test
    fun directionalKeyUpReleasesGateBeforeOverlayDispatchSoNextPressIsNotSwallowed() {
        val gate = TvDirectionalKeyGate()
        var overlayShowing = false
        val routed = mutableListOf<String>()

        // Remote emits initial repeatCount=1 on DPAD_RIGHT DOWN -> opens actions/controls overlay
        val firstDown = gate.dispatchBeforeOverlay(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_DPAD_RIGHT,
            overlayShowing = overlayShowing,
            onOverlay = { routed += "overlay"; true },
            onContinue = {
                val accepted = gate.shouldHandleDown(KeyEvent.KEYCODE_DPAD_RIGHT, 1)
                if (accepted) overlayShowing = true
                routed += "normal:$accepted"
                accepted
            },
        )
        assertTrue(firstDown)
        assertTrue(overlayShowing)

        // ACTION_UP arrives while overlay is showing: must release gate BEFORE delegating to overlay
        gate.dispatchBeforeOverlay(
            action = KeyEvent.ACTION_UP,
            keyCode = KeyEvent.KEYCODE_DPAD_RIGHT,
            overlayShowing = overlayShowing,
            onOverlay = { routed += "overlay-up"; false },
            onContinue = { routed += "normal-up"; true },
        )
        assertEquals(listOf("normal:true", "overlay-up"), routed)

        // Overlay closes; next DPAD_RIGHT press with repeatCount=1 must NOT be swallowed
        overlayShowing = false
        val secondDown = gate.dispatchBeforeOverlay(
            action = KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_DPAD_RIGHT,
            overlayShowing = overlayShowing,
            onOverlay = { false },
            onContinue = { gate.shouldHandleDown(KeyEvent.KEYCODE_DPAD_RIGHT, 1) },
        )
        assertTrue(secondDown)

        // Reset clears latched key across lifecycle stop
        gate.reset()
        assertTrue(gate.shouldHandleDown(KeyEvent.KEYCODE_DPAD_RIGHT, 1))
    }
}
