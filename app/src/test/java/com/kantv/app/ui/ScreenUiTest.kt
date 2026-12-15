package com.kantv.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenUiTest {
    @Test fun panelFitsEvenWhenAvailableWidthIsBelowMinimumDp() {
        assertEquals(0, channelPanelWidth(0, 1f))
        assertEquals(480, channelPanelWidth(480, 1f))
        assertEquals(960, channelPanelWidth(960, 2f))
    }

    @Test fun panelStillUsesProportionalWidthBetweenDpLimits() {
        assertEquals(540, channelPanelWidth(1000, 1f))
        assertEquals(630, channelPanelWidth(1500, 1f))
        assertEquals(1440, channelPanelWidth(3840, 2f))
    }
}
