package com.kantv.app.ui

import com.kantv.app.catalog.ChannelEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelBrowsePanelTest {
    private val channels = listOf("a", "b", "c", "region:d").mapIndexed { index, id ->
        ChannelEntity(id, index, null, id, null, null, "")
    }

    @Test fun choosesRememberedRowThenCurrentThenFirstRow() {
        assertEquals(3, initialChannelFocusIndex(channels, "region:d", "b"))
        assertEquals(1, initialChannelFocusIndex(channels, "missing", "b"))
        assertEquals(0, initialChannelFocusIndex(channels, null, "missing"))
        assertEquals(0, initialChannelFocusIndex(channels, null, null))
        assertEquals(-1, initialChannelFocusIndex(emptyList(), null, null))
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

    @Test fun browseGroupsStartWithFavoritesOnlyWhenNonEmpty() {
        val sample = listOf(
            ChannelEntity("c1", 0, null, "CCTV-1 综合", null, null, ""),
            ChannelEntity("c2", 1, null, "湖南卫视", null, null, ""),
            ChannelEntity("c3", 2, null, "翡翠台", null, null, ""),
        )
        val withoutSpecial = buildBrowseGroupEntries(sample, emptyList())
        assertEquals(listOf("央视", "卫视", "港澳台"), withoutSpecial.map { it.title })

        val withSpecial = buildBrowseGroupEntries(
            sample,
            favoriteIds = listOf("c2", "c3"),
        )
        assertEquals(
            listOf(ChannelBrowsePanel.GROUP_FAVORITES, "央视", "卫视", "港澳台"),
            withSpecial.map { it.title },
        )
        assertEquals(listOf("c2", "c3"), withSpecial[0].channels.map { it.id })
        assertEquals("‹ 我的收藏 ›", groupHeading(withSpecial[0].title, withSpecial.size))
        assertEquals("央视", groupHeading("央视", 1))
        assertEquals("‹ 央视 ›", groupHeading("央视", 2))
    }

    @Test fun cyclingSkipsMissingOrDuplicateIdsAndPreservesDirectoryOrder() {
        val sample = listOf(
            ChannelEntity("c1", 0, null, "CCTV-1 综合", null, null, ""),
            ChannelEntity("c2", 1, null, "湖南卫视", null, null, ""),
            ChannelEntity("c3", 2, null, "翡翠台", null, null, ""),
        )
        val groups = buildBrowseGroupEntries(sample, listOf("c3", "deleted", "c1", "c3"))
        assertEquals(listOf("c3", "c1"), groups[0].channels.map { it.id })
        assertEquals(listOf("c1"), groups[1].channels.map { it.id })
        val plain = buildBrowseGroupEntries(sample, listOf("missing"))
        assertEquals(listOf("央视", "卫视", "港澳台"), plain.map { it.title })
        assertTrue(plain.all { it.channels.isNotEmpty() })
        assertTrue(buildBrowseGroupEntries(emptyList(), listOf("c1")).isEmpty())
    }

    @Test fun removingLastFavoriteFallsBackToCurrentCategoryOrFirstGroup() {
        val first = ChannelEntity("c1", 0, null, "CCTV-1 综合", null, null, "")
        val current = ChannelEntity("c2", 1, null, "湖南卫视", null, null, "")
        val channels = listOf(first, current)
        val previous = buildBrowseGroupEntries(channels, listOf(current.id)).first().title
        val groups = buildBrowseGroupEntries(channels, emptyList())

        assertEquals(1, resolveBrowseGroupIndex(groups, previous, current))
        assertEquals(0, resolveBrowseGroupIndex(groups, previous, null))
        assertEquals(0, resolveBrowseGroupIndex(groups.take(1), previous, current))
        assertEquals(0, resolveBrowseGroupIndex(groups, "央视", current))
    }

    @Test fun welcomeCardOffersThreePlainActionsWithoutJargon() {
        assertEquals(listOf("连接家庭服务", "添加网络列表", "导入本地文件"), welcomeActionLabels())
        val forbidden = listOf("M3U", "Hub", "NAS", "频道枢纽", "回流凭据", "官网")
        listOf(WELCOME_GUIDE, welcomeActionLabels().joinToString(" ")).forEach { text ->
            forbidden.forEach { jargon ->
                assertFalse("welcome copy leaked '$jargon': $text", text.contains(jargon))
            }
        }
    }

    @Test fun singleLineRowsContainOnlyChannelNameAndMarkers() {
        assertEquals("★ 翡翠台", channelRowText("翡翠台", active = false, favorite = true))
        assertEquals("● ★ 翡翠台", channelRowText("翡翠台", active = true, favorite = true))
        assertEquals("翡翠台", channelRowText("翡翠台", active = false))
        assertFalse(channelRowText("CCTV-1\n综合", active = true).contains('\n'))
    }
}
