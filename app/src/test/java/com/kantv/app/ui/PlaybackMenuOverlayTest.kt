package com.kantv.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackMenuOverlayTest {
    private val actions = mutableListOf<String>()
    private val menu = PlaybackMenuState(
        manage = { actions += "manage" },
        exit = { actions += "exit" },
        dismiss = { actions += "dismiss" },
    )

    @Test fun firstPageOnlyOffersManageAndExit() {
        assertEquals(listOf("管理", "退出看电视"), menu.items.map { it.label })
        menu.select(MenuItem.CONFIRM)
        assertTrue(actions.isEmpty())
        menu.select(MenuItem.MANAGE)
        assertEquals(listOf("manage"), actions)
    }

    @Test fun exitRequiresADistinctConfirmationAndCannotBeTriggeredByRepeatingExit() {
        menu.select(MenuItem.EXIT)
        menu.select(MenuItem.EXIT)
        assertTrue(actions.isEmpty())
        assertTrue(menu.confirming)
        assertEquals(listOf("确认退出", "取消"), menu.items.map { it.label })
        menu.select(MenuItem.CONFIRM)
        assertEquals(listOf("exit"), actions)
    }

    @Test fun cancellationReturnsToFullscreenWithoutFinishing() {
        assertFalse(menu.confirming)
        menu.select(MenuItem.EXIT)
        menu.select(MenuItem.CANCEL)
        assertEquals(listOf("dismiss"), actions)
    }

    @Test fun loginBlockedWebPageMenuExposesChannelSwitchEscapeBeforeManageAndExit() {
        val loginMenu = PlaybackMenuState(
            manage = { actions += "manage" },
            exit = { actions += "exit" },
            dismiss = { actions += "dismiss" },
            switchChannel = { actions += "channels" },
        )
        assertEquals(listOf("切换频道", "管理", "退出看电视"), loginMenu.items.map { it.label })
        loginMenu.select(MenuItem.CHANNELS)
        assertEquals(listOf("channels"), actions)
        assertFalse(loginMenu.confirming)
    }
}
