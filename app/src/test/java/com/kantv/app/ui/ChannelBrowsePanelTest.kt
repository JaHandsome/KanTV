package com.kantv.app.ui

import com.kantv.app.catalog.ChannelEntity
import com.kantv.app.epg.EpgChannelRef
import com.kantv.app.epg.EpgChannelSchedule
import com.kantv.app.epg.EpgProgramme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test fun browseGroupsShowRecentsAndFavoritesAtTopWhenPresentAndHideWhenEmpty() {
        val sample = listOf(
            ChannelEntity("c1", 0, null, "CCTV-1 综合", null, null, ""),
            ChannelEntity("c2", 1, null, "湖南卫视", null, null, ""),
            ChannelEntity("c3", 2, null, "翡翠台", null, null, ""),
        )
        val withoutSpecial = buildBrowseGroupEntries(sample, emptyList(), emptyList())
        assertEquals(listOf(null, "央视", "卫视", "港澳台"), withoutSpecial.map { it.title })

        val withSpecial = buildBrowseGroupEntries(
            sample,
            recentIds = listOf("c3", "missing", "c1"),
            favoriteIds = listOf("c2", "c3"),
        )
        assertEquals(
            listOf(ChannelBrowsePanel.GROUP_RECENTS, ChannelBrowsePanel.GROUP_FAVORITES, null, "央视", "卫视", "港澳台"),
            withSpecial.map { it.title },
        )
        assertEquals(2, withSpecial[0].count)
        assertEquals(2, withSpecial[1].count)
        assertEquals("最近观看    2", groupRowLabel(withSpecial[0]))
        assertEquals("我的收藏    2", groupRowLabel(withSpecial[1]))
    }

    @Test fun resolveBrowseGroupChannelsPreservesLruAndFavoriteOrderAndSkipsMissingIds() {
        val sample = listOf(
            ChannelEntity("c1", 0, null, "CCTV-1 综合", null, null, ""),
            ChannelEntity("c2", 1, null, "湖南卫视", null, null, ""),
            ChannelEntity("c3", 2, null, "翡翠台", null, null, ""),
        )
        assertEquals(
            listOf("c3", "c1"),
            resolveBrowseGroupChannels(
                sample,
                ChannelBrowsePanel.GROUP_RECENTS,
                recentIds = listOf("c3", "deleted", "c1", "c3"),
                favoriteIds = listOf("c2"),
            ).map { it.id },
        )
        assertEquals(
            listOf("c2", "c3"),
            resolveBrowseGroupChannels(
                sample,
                ChannelBrowsePanel.GROUP_FAVORITES,
                recentIds = listOf("c1"),
                favoriteIds = listOf("c2", "missing", "c3"),
            ).map { it.id },
        )
        assertEquals(
            listOf("c1"),
            resolveBrowseGroupChannels(sample, "央视", emptyList(), emptyList()).map { it.id },
        )
        assertEquals(
            listOf("c1", "c2", "c3"),
            resolveBrowseGroupChannels(sample, null, emptyList(), emptyList()).map { it.id },
        )
    }

    @Test fun emptyBrowseListHidesSearchAndRowTextShowsFavoriteMarker() {
        assertFalse(showEmptyBrowseShowsSearch())
        assertEquals("★ 翡翠台", channelRowText("翡翠台", programme = null, active = false, favorite = true).toString())
        assertEquals("正在观看  ★ 翡翠台", channelRowText("翡翠台", programme = null, active = true, favorite = true).toString())
        assertEquals("翡翠台", channelRowText("翡翠台", programme = null, active = false, favorite = false).toString())
    }
}
