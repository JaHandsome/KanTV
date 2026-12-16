package com.kantv.app.ui

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ChannelBrowseNavTest {

    private data class FakeChannel(val id: String, val identityKey: String?)

    @Test fun bothHostsShareFullscreenEntryKeys() {
        val expected = mapOf(
            KeyEvent.KEYCODE_DPAD_UP to ChannelBrowseNav.Action.PREVIOUS,
            KeyEvent.KEYCODE_DPAD_DOWN to ChannelBrowseNav.Action.NEXT,
            KeyEvent.KEYCODE_DPAD_LEFT to ChannelBrowseNav.Action.CHANNELS,
            KeyEvent.KEYCODE_DPAD_CENTER to ChannelBrowseNav.Action.CHANNELS,
            KeyEvent.KEYCODE_ENTER to ChannelBrowseNav.Action.CHANNELS,
            KeyEvent.KEYCODE_NUMPAD_ENTER to ChannelBrowseNav.Action.CHANNELS,
            KeyEvent.KEYCODE_DPAD_RIGHT to ChannelBrowseNav.Action.CONTROLS,
            KeyEvent.KEYCODE_MENU to ChannelBrowseNav.Action.MENU,
            KeyEvent.KEYCODE_BACK to ChannelBrowseNav.Action.MENU,
        )
        expected.forEach { (key, action) -> assertEquals(action, ChannelBrowseNav.fullscreenAction(key)) }
        assertNull(ChannelBrowseNav.fullscreenAction(KeyEvent.KEYCODE_VOLUME_UP))
        listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER).forEach {
            assertEquals(true, ChannelBrowseNav.isConfirmKey(it))
        }
        assertEquals(false, ChannelBrowseNav.isConfirmKey(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(false, ChannelBrowseNav.isConfirmKey(KeyEvent.KEYCODE_BACK))
    }

    @Test fun leftAndRightCycleInPlaceWithNoEmptyLanding() {
        assertEquals(3, ChannelBrowseNav.cycleGroup(0, -1, 4))
        assertEquals(0, ChannelBrowseNav.cycleGroup(3, 1, 4))
        assertEquals(2, ChannelBrowseNav.cycleGroup(1, 1, 4))
        assertEquals(0, ChannelBrowseNav.cycleGroup(0, -1, 1))
        assertEquals(-1, ChannelBrowseNav.cycleGroup(-1, 1, 0))
    }

    // ---- 当前频道判定（ChannelIdentity.shouldMerge 口径） ----

    @Test
    fun activeChannelIdWinsBeforeIdentityMerge() {
        val channels = listOf(
            FakeChannel(id = "a", identityKey = "tvb-news"),
            FakeChannel(id = "b", identityKey = "cctv-1"),
        )
        val resolved = ChannelBrowseNav.resolveCurrentChannel(
            channels = channels,
            activeChannelId = "b",
            playedId = "a",
            playedIdentity = "tvb-news",
            idOf = { it.id },
            identityOf = { it.identityKey },
        )
        assertSame(channels[1], resolved)
    }

    @Test
    fun identityMatchFindsSameServiceAcrossDifferentRowIds() {
        val channels = listOf(
            FakeChannel(id = "row-1", identityKey = "tvb-news"),
            FakeChannel(id = "row-2", identityKey = "cctv-1"),
        )
        val resolved = ChannelBrowseNav.resolveCurrentChannel(
            channels = channels,
            activeChannelId = null,
            playedId = "played-row",
            playedIdentity = "tvb-news",
            idOf = { it.id },
            identityOf = { it.identityKey },
        )
        assertSame(channels[0], resolved)
    }

    @Test
    fun fallsBackToRowIdWhenNeitherSideHasIdentity() {
        val channels = listOf(FakeChannel(id = "same-row", identityKey = null), FakeChannel(id = "other", identityKey = null))
        val same = ChannelBrowseNav.resolveCurrentChannel(
            channels = channels,
            activeChannelId = null,
            playedId = "same-row",
            playedIdentity = null,
            idOf = { it.id },
            identityOf = { it.identityKey },
        )
        val different = ChannelBrowseNav.resolveCurrentChannel(
            channels = channels,
            activeChannelId = null,
            playedId = "missing-row",
            playedIdentity = null,
            idOf = { it.id },
            identityOf = { it.identityKey },
        )
        assertSame(channels[0], same)
        assertNull(different)
    }

    @Test
    fun asymmetricIdentityNeverMerges() {
        val channels = listOf(FakeChannel(id = "row-1", identityKey = null))
        val resolved = ChannelBrowseNav.resolveCurrentChannel(
            channels = channels,
            activeChannelId = null,
            playedId = "row-1",
            playedIdentity = "tvb-news",
            idOf = { it.id },
            identityOf = { it.identityKey },
        )
        assertNull(resolved)
    }

    @Test
    fun returnsNullWhenNothingPlayed() {
        val resolved = ChannelBrowseNav.resolveCurrentChannel(
            channels = listOf(FakeChannel(id = "a", identityKey = null)),
            activeChannelId = null,
            playedId = null,
            playedIdentity = null,
            idOf = { it.id },
            identityOf = { it.identityKey },
        )
        assertNull(resolved)
    }
}
