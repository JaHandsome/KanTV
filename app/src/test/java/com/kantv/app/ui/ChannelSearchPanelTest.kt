package com.kantv.app.ui

import com.kantv.app.catalog.ChannelAlias
import com.kantv.app.catalog.ChannelAliasTable
import com.kantv.app.catalog.ChannelEntity
import com.kantv.app.catalog.ChannelSearchHit
import com.kantv.app.catalog.ChannelSearchItem
import com.kantv.app.catalog.ChannelSearchPreset
import com.kantv.app.catalog.HubChannelIdentity
import com.kantv.app.catalog.HubRouteRegistry
import com.kantv.app.catalog.HubSubscriptionStore
import com.kantv.app.catalog.SearchMatchReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelSearchPanelTest {

    private fun channel(id: String, name: String) = ChannelEntity(
        id = id,
        position = 0,
        tvgId = null,
        name = name,
        groupTitle = null,
        logoUrl = null,
        encryptedRequest = "",
    )

    private fun item(
        name: String = "翡翠台",
        category: String = "港澳台",
        badge: String? = null,
        programme: String? = null,
        aliases: List<String> = emptyList(),
    ) = ChannelSearchItem(channel("id-1", name), category, badge, programme, aliases)

    // ---- 页内键盘 ----

    @Test
    fun keyboardHasThirtySixKeysLettersThenDigits() {
        val keys = searchKeys()
        assertEquals(36, keys.size)
        assertEquals('A', keys.first())
        assertEquals('Z', keys[25])
        assertEquals('0', keys[26])
        assertEquals('9', keys.last())
        assertEquals(keys.size, keys.distinct().size)
    }

    // ---- 结果行文案 ----

    @Test
    fun searchBadgeUsesOnlyTheFirstPlayableRoute() {
        val store = HubSubscriptionStore()
        val registry = HubRouteRegistry(store, localOfficialPages = emptyList())
        val payload = """
            {"hub_schema":2,"seq":1,"channels":[
              {"channel_id":"news","routes":[
                {"route":"unknown","url":"a","score":99,"media":{"label":"4K"}},
                {"route":"dash-clearkey","url":"b","score":98,"media":{"label":"4K"}},
                {"route":"hls-ts","url":"c","score":70,"media":{"label":"720p"}},
                {"route":"hls-ts","url":"d","score":80,"media":{"label":"1080p","fps":50}}]},
              {"channel_id":"blocked","routes":[
                {"route":"dash-clearkey","url":"b","score":98,"media":{"label":"4K"}}]},
              {"channel_id":"unlabelled","routes":[
                {"route":"hls-ts","url":"e","score":90},
                {"route":"hls-ts","url":"f","score":80,"media":{"label":"1080p"}}]}
            ]}
        """.trimIndent()
        store.recordSuccess(payload, "v1", 1L, 100L, applied = true)
        fun badge(id: String) = registry.hubBadgeLabel(HubChannelIdentity.internalId(id))
        assertEquals("1080p · 50fps", badge("news"))
        assertNull(badge("blocked"))
        assertNull(badge("unlabelled"))
    }

    @Test
    fun rowShowsNameBadgeAndCategory() {
        val row = searchResultRowText(ChannelSearchHit(item(badge = "4K"), SearchMatchReason.PRESET), active = false)
        assertEquals("翡翠台 · 4K · 港澳台", row.firstLine)
        assertEquals("暂无节目单", row.secondLine)
        assertFalse(row.highlight)
    }

    @Test
    fun badgeRangeCoversOnlyTheQualityBadge() {
        val row = searchResultRowText(ChannelSearchHit(item(badge = "1080p"), SearchMatchReason.PRESET), active = false)
        assertEquals(" · 1080p", row.firstLine.substring(row.badgeStart, row.badgeEnd))
    }

    @Test
    fun rowWithoutBadgeHasNoBadgeRange() {
        val row = searchResultRowText(ChannelSearchHit(item(), SearchMatchReason.PRESET), active = false)
        assertEquals(-1, row.badgeStart)
        assertEquals(-1, row.badgeEnd)
    }

    @Test
    fun activeChannelGetsWatchingPrefix() {
        val row = searchResultRowText(ChannelSearchHit(item(), SearchMatchReason.PRESET), active = true)
        assertTrue(row.firstLine.startsWith("正在观看  "))
    }

    @Test
    fun currentProgrammeIsShownOnSecondLine() {
        val row = searchResultRowText(
            ChannelSearchHit(item(programme = "新闻联播"), SearchMatchReason.EXACT_OR_PREFIX),
            active = false,
        )
        assertEquals("正在播：新闻联播", row.secondLine)
        assertFalse(row.highlight)
    }

    @Test
    fun programmeMatchIsHighlighted() {
        val row = searchResultRowText(
            ChannelSearchHit(item(programme = "新闻联播"), SearchMatchReason.PROGRAMME, matchedProgramme = "新闻联播"),
            active = false,
        )
        assertEquals("正在播：新闻联播", row.secondLine)
        assertTrue(row.highlight)
    }

    // ---- 获焦对比度：蓝底上必须用深色 ----

    @Test
    fun focusedRowUsesDarkColorsOnBlueBackground() {
        val colors = searchRowColors(focused = true, highlight = true)
        assertEquals(0xFF000000.toInt(), colors.title)
        assertEquals(0xFF0B1926.toInt(), colors.badge)
        assertEquals(0xFF0B1926.toInt(), colors.secondary)
    }

    @Test
    fun unfocusedRowUsesWhiteGoldAndGrey() {
        val plain = searchRowColors(focused = false, highlight = false)
        assertEquals(0xFFF5F7FA.toInt(), plain.title)
        assertEquals(0xFFFFD166.toInt(), plain.badge)
        assertEquals(0xFFB6BEC9.toInt(), plain.secondary)
        assertEquals(0xFFFFD166.toInt(), searchRowColors(focused = false, highlight = true).secondary)
    }

    // ---- 遥控交互口径 ----

    @Test
    fun resultHintDescribesConfirmRightAndLeft() {
        assertEquals("确认立即观看 · 右键选来源与节目单 · 左键回键盘", SEARCH_RESULT_HINT)
    }

    @Test
    fun onlyShortRightPressOpensActionsMenu() {
        assertTrue(searchResultRightOpensActions(repeatCount = 0))
        assertFalse(searchResultRightOpensActions(repeatCount = 1))
        assertFalse(searchResultRightOpensActions(repeatCount = 4))
    }

    @Test
    fun initialFocusLandsOnKeyboardInsteadOfAlreadySelectedAllPreset() {
        assertEquals(
            SearchInitialFocusTarget.KEYBOARD_FIRST,
            searchInitialFocusTarget(hasRestoredResult = false, hasKeyboardKeys = true),
        )
        assertEquals(
            SearchInitialFocusTarget.RESTORED_RESULT,
            searchInitialFocusTarget(hasRestoredResult = true, hasKeyboardKeys = true),
        )
        assertEquals(
            SearchInitialFocusTarget.PRESET_FIRST,
            searchInitialFocusTarget(hasRestoredResult = false, hasKeyboardKeys = false),
        )
    }

    @Test
    fun presetUpFocusReachesVisibleSystemInputAndStaysPutWhenHidden() {
        assertEquals(99, presetNextFocusUpId(presetButtonId = 10, systemInputId = 99, systemInputVisible = true))
        assertEquals(10, presetNextFocusUpId(presetButtonId = 10, systemInputId = 99, systemInputVisible = false))
        assertEquals(10, presetNextFocusUpId(presetButtonId = 10, systemInputId = null, systemInputVisible = true))
    }

    @Test
    fun backKeyFirstExitsSystemInputInsteadOfClosingPanel() {
        assertTrue(searchBackExitsSystemInput(systemInputVisible = true))
        assertFalse(searchBackExitsSystemInput(systemInputVisible = false))
    }

    // ---- 左栏高度预算（1080p 电视 = 540dp 高） ----

    @Test
    fun leftColumnFitsWithinHeightBudget() {
        val height = searchLeftColumnHeightDp()
        assertTrue("左栏高度 $height dp 超出预算", height <= SEARCH_LEFT_COLUMN_MAX_DP)
        assertTrue("左栏预算应留出外层上下 padding", height <= 540 - 2 * 20)
    }

    // ---- 状态栏文案 ----

    @Test
    fun statusCountsFoundChannels() {
        assertEquals("找到 12 个频道", searchStatusText("FC", ChannelSearchPreset.ALL, 12))
    }

    @Test
    fun presetOnlyStatusNamesThePreset() {
        assertEquals("香港 · 共 16 个频道", searchStatusText("", ChannelSearchPreset.HONG_KONG, 16))
    }

    // ---- 别名聚合 ----

    @Test
    fun aliasesAggregateByServerChannelId() {
        val table = ChannelAliasTable.from(
            listOf(ChannelAlias("TVB翡翠", "hk-1"), ChannelAlias("翡翠", "hk-1"), ChannelAlias("湖南", "cn-1")),
            emptyList(),
        )
        val index = aliasesByChannelId(table)
        assertEquals(listOf("TVB翡翠", "翡翠"), index["hk-1"])
        assertEquals(listOf("湖南"), index["cn-1"])
    }

    // ---- 导航：搜索入口 ----

    @Test
    fun rightOnSearchRowOpensSearch() {
        val decision = ChannelBrowseNav.decideKey(
            ChannelBrowseNav.Page.GROUPS,
            ChannelBrowseNav.Key.RIGHT,
            focusIsSearch = true,
        )
        assertEquals(ChannelBrowseNav.Decision.OPEN_SEARCH, decision)
    }

    @Test
    fun searchRowWinsOverGroupRowOnGroupsPage() {
        val decision = ChannelBrowseNav.decideKey(
            ChannelBrowseNav.Page.GROUPS,
            ChannelBrowseNav.Key.RIGHT,
            focusIsGroup = true,
            focusIsSearch = true,
        )
        assertEquals(ChannelBrowseNav.Decision.OPEN_SEARCH, decision)
    }

    @Test
    fun searchPageRetreatLeavesSearchToHost() {
        assertEquals(ChannelBrowseNav.Retreat.LEAVE_SEARCH, ChannelBrowseNav.retreat(ChannelBrowseNav.Page.SEARCH))
        assertEquals(
            ChannelBrowseNav.Decision.RETREAT,
            ChannelBrowseNav.decideKey(ChannelBrowseNav.Page.SEARCH, ChannelBrowseNav.Key.BACK),
        )
    }

    @Test
    fun searchPageDirectionalKeysPassThroughToPanel() {
        for (key in listOf(ChannelBrowseNav.Key.UP, ChannelBrowseNav.Key.DOWN, ChannelBrowseNav.Key.LEFT, ChannelBrowseNav.Key.RIGHT)) {
            assertEquals(
                ChannelBrowseNav.Decision.PASS_THROUGH,
                ChannelBrowseNav.decideKey(ChannelBrowseNav.Page.SEARCH, key),
            )
        }
    }
}
