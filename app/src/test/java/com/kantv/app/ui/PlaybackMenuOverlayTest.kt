package com.kantv.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackMenuOverlayTest {
    private val actions = mutableListOf<String>()
    private val menu = PlaybackMenuState(
        manage = { actions += "manage" },
        exit = { actions += "exit" },
    )

    @Test fun menuOffersManageAndExit() {
        assertEquals(listOf("管理", "退出看电视"), menu.items.map { it.label })
        menu.select(MenuItem.MANAGE)
        assertEquals(listOf("manage"), actions)
    }

    @Test fun exitTriggersImmediatelyWithoutConfirmation() {
        menu.select(MenuItem.EXIT)
        assertEquals(listOf("exit"), actions)
    }
}
