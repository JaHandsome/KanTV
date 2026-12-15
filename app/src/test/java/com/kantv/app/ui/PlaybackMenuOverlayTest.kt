package com.kantv.app.ui

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackMenuOverlayTest {
    private val removed = mutableListOf<Any>()
    private val restored = mutableListOf<Any>()
    private val menu = PlaybackMenuState<Any>({ removed.add(it) }, { restored.add(it) })
    private val result = Any()
    private val actions = Any()

    private fun press(key: Int) = menu.handleKey(key) { error("Unexpected vertical move") }

    @Test fun rightCannotEscapeToSearchOrBrowseWhileCenterStillClicks() {
        assertFalse(press(KeyEvent.KEYCODE_DPAD_RIGHT))
        menu.show(actions, result)
        repeat(3) { assertTrue(press(KeyEvent.KEYCODE_DPAD_RIGHT)) }
        assertTrue(press(KeyEvent.KEYCODE_TAB))
        assertFalse(press(KeyEvent.KEYCODE_DPAD_CENTER))
        assertSame(actions, menu.root)
        assertTrue(restored.isEmpty())
    }

    @Test fun cancelRemovesMenuAndRestoresOnlyTheOriginalResultOnce() {
        for (key in listOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_LEFT)) {
            menu.show(actions, result)
            assertTrue(press(key))
            assertSame(actions, removed.removeAt(0))
            assertSame(result, restored.removeAt(0))
            assertNull(menu.root)
            assertFalse(press(key))
            assertTrue(restored.isEmpty())
        }
    }

    @Test fun replacingChannelActionsWithSourcesDoesNotCaptureTheActionButton() {
        val sources = Any()
        val actionButton = Any()
        menu.show(actions, result)
        menu.select(PlaybackMenuAction("选择播放来源", opensSubmenu = true) {
            assertSame(actions, menu.root)
        })
        menu.show(sources, actionButton)
        assertTrue(restored.isEmpty())
        assertTrue(press(KeyEvent.KEYCODE_BACK))
        assertEquals(listOf(actions, sources), removed)
        assertSame(result, restored.single())
    }

    @Test fun cancellingWhileSourcesLoadInvalidatesThePendingMenu() {
        menu.show(actions, result)
        val generation = menu.generation
        menu.select(PlaybackMenuAction("选择播放来源", opensSubmenu = true) {})
        assertEquals(generation, menu.generation)
        assertTrue(press(KeyEvent.KEYCODE_DPAD_LEFT))
        assertTrue(generation != menu.generation)
        assertSame(result, restored.single())
    }

    @Test fun clickAndExplicitDismissForgetAnchorAndDoNotOverrideNewFocus() {
        val guide = Any()
        menu.show(actions, result)
        menu.select(PlaybackMenuAction("查看节目单") {
            assertNull(menu.root)
            menu.show(Any(), guide)
        })
        assertTrue(restored.isEmpty())
        assertTrue(press(KeyEvent.KEYCODE_BACK))
        assertSame(guide, restored.single())
        menu.show(actions, result)
        menu.dismiss()
        menu.show(actions, null)
        assertTrue(press(KeyEvent.KEYCODE_BACK))
        menu.show(actions, result)
        menu.select(PlaybackMenuAction("继续看电视") {})
        assertNull(menu.root)
        assertEquals(listOf(guide), restored)
    }
}
