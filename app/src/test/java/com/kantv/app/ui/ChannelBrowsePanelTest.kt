package com.kantv.app.ui

import com.kantv.app.catalog.ChannelEntity
import com.kantv.app.epg.EpgChannelRef
import com.kantv.app.epg.EpgChannelSchedule
import com.kantv.app.epg.EpgProgramme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChannelBrowsePanelTest {
    private val channels = listOf("a", "b", "c", "region:d").mapIndexed { index, id ->
        ChannelEntity(id, index, null, id, null, null, "")
    }

    @Test fun choosesRememberedRowThenGuideOrCurrentThenFirstRow() {
        assertEquals(3, initialChannelFocusIndex(channels, "channel:region:d", "c", "b"))
        assertEquals(2, initialChannelFocusIndex(channels, "channel:missing", "c", "b"))
        assertEquals(1, initialChannelFocusIndex(channels, "group:c", null, "b"))
        assertEquals(0, initialChannelFocusIndex(channels, null, "missing", "b"))
        assertEquals(0, initialChannelFocusIndex(channels, null, null, null))
        assertEquals(-1, initialChannelFocusIndex(emptyList(), null, null, null))
    }

    @Test fun movesConsumeBoundariesAndDelegateWithoutAFocusedRow() {
        assertNull(verticalChannelTarget(-1, 1, 4))
        assertNull(verticalChannelTarget(0, 1, 0))
        assertEquals(0, verticalChannelTarget(0, -1, 4))
        assertEquals(3, verticalChannelTarget(3, 1, 4))
        assertEquals(0, verticalChannelTarget(2, -3, 4))
        assertEquals(3, verticalChannelTarget(2, Int.MAX_VALUE, 4))
    }

    @Test fun keyRepeatsAdvanceThePendingIndexWhileTheFocusedRowIsBeingRecycled() {
        var pending: Int? = null
        repeat(40) { pending = verticalChannelTarget(focused = 2, offset = 1, count = 100, pending = pending) }
        assertEquals(42, pending)
        assertEquals(41, verticalChannelTarget(-1, -1, 100, pending))
        assertEquals(99, verticalChannelTarget(98, 1, 100, pending = 99))
    }

    @Test fun visibleButtonsStayStillAndPartialButtonsScrollOnlyTheMissingPixels() {
        assertEquals(0, channelScrollDelta(0, 94, 200))
        assertEquals(0, channelScrollDelta(106, 200, 200))
        assertEquals(-4, channelScrollDelta(-4, 90, 200))
        assertEquals(11, channelScrollDelta(117, 211, 200))
    }

    @Test fun labelsRespectStartEndAndGapsBetweenProgrammes() {
        val guide = EpgChannelSchedule(
            EpgChannelRef("a", null, "一台"), "a",
            listOf(EpgProgramme("1", 100, 200, "早间新闻"), EpgProgramme("2", 300, 400, "天气")),
        )
        assertEquals("暂无节目单", programmeLabel(null, 100))
        assertEquals("暂无节目单", programmeLabel(guide.copy(programmes = emptyList()), 100))
        assertEquals("接下来：早间新闻", programmeLabel(guide, 99))
        assertEquals("正在播：早间新闻", programmeLabel(guide, 100))
        assertEquals("接下来：天气", programmeLabel(guide, 200))
        assertEquals("正在播：天气", programmeLabel(guide, 399))
        assertEquals("查看节目单", programmeLabel(guide, 400))
    }
}
