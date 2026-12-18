package com.kantv.app.catalog

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class ChannelDirectoryTest {
    @Test fun outOfRangeCctvNumbersSortLastInOriginalPositionOrder() {
        val names = listOf("CCTV-2147483647", "CCTV-999999+", "CCTV-99999999999", "CCTV-1000000", "CCTV-5")
        val rows = names.mapIndexed { i, name -> ChannelEntity("$i", i, null, name, null, null, "") }
        assertEquals(
            listOf("CCTV-5", "CCTV-999999+", "CCTV-2147483647", "CCTV-99999999999", "CCTV-1000000"),
            ChannelDirectory.ordered(rows.reversed()).map { it.name },
        )
    }

    @Test fun aliasesRetainServerChannelGroupingAndOrder() {
        val table = ChannelAliasTable.from(
            listOf(ChannelAlias("TVB翡翠", "hk-1"), ChannelAlias("翡翠", "hk-1"), ChannelAlias("湖南", "cn-1")),
            emptyList(),
        )
        val index = table.aliases.groupBy({ it.channelId }, { it.name })
        assertEquals(listOf("TVB翡翠", "翡翠"), index["hk-1"])
        assertEquals(listOf("湖南"), index["cn-1"])
        assertEquals("hk-1", table.channelIdForAlias("翡翠"))
    }

    @Test fun cctvIncludesThemedChannelsAndExcludesCgtnAndRegionalStations() {
        val sample = listOf(
            "CCTV-1 综合",
            "CCTV-5 体育",
            "CCTV5+",
            "CCTV-13 新闻",
            "CCTV-14 少儿",
            "CCTV-16 奥林匹克",
            "央视频精选",
            "CGTN 国际",
            "广东体育",
            "无线新闻",
        )
        val browseCctv = sample.filter { ChannelDirectory.category(it, null) == "央视" }
        assertEquals(
            listOf("CCTV-1 综合", "CCTV-5 体育", "CCTV5+", "CCTV-13 新闻", "CCTV-14 少儿", "CCTV-16 奥林匹克", "央视频精选"),
            browseCctv,
        )
    }

    @Test fun categoriesFollowChannelNotProvider() {
        assertEquals("卫视", ChannelDirectory.category("广东卫视", "广东荔枝网"))
        assertEquals("卫视", ChannelDirectory.category("广东卫视", "央视频·卫视"))
        assertEquals("央视", ChannelDirectory.category("CCTV-2 财经", "导入"))
        assertEquals("央视", ChannelDirectory.category("CCTV-5", "导入"))
        assertEquals("央视", ChannelDirectory.category("CCTV-5+", "导入"))
        assertEquals("央视", ChannelDirectory.category("CCTV-13", "导入"))
        assertEquals("央视", ChannelDirectory.category("CCTV-14", "导入"))
        assertEquals("央视", ChannelDirectory.category("CCTV-16 奥林匹克", "导入"))
        assertEquals("港澳台", ChannelDirectory.category("TVB 财经频道", "无綫新闻"))
        assertEquals("港澳台", ChannelDirectory.category("无线新闻", "无綫新闻"))
        assertEquals("港澳台", ChannelDirectory.category("無綫新聞台", null))
        assertEquals("港澳台", ChannelDirectory.category("TVB 新闻台", null))
        assertEquals("广东", ChannelDirectory.category("广东新闻", "广东荔枝网"))
        assertEquals("广东", ChannelDirectory.category("广东体育", "广东荔枝网"))
        assertEquals("未分类", ChannelDirectory.category("CGTN 法语频道", "央视频"))
        assertEquals("广东", ChannelDirectory.category("广东珠江", "导入"))
        for (name in listOf("岭南戏曲", "嶺南戲曲", "广州综合", "广州新闻", "南方影视", "南方经视", "南方少儿")) {
            for (group in listOf(null, "广东荔枝网", "央视频·卫视", "导入")) {
                assertEquals(name, "广东", ChannelDirectory.category(name, group))
            }
        }
        assertEquals("未分类", ChannelDirectory.category("卡酷少儿", "导入"))
        assertEquals("未分类", ChannelDirectory.category("嘉佳卡通", "广东荔枝网"))
        assertEquals("未分类", ChannelDirectory.category("中国教育电视台 1 频道", "央视频·卫视"))
        assertEquals("未分类", ChannelDirectory.category("未识别频道", null))
    }

    @Test fun cctvChannelsStayTogetherInNumericOrderWithPlusAfterFive() {
        val channels = listOf("CCTV-10", "CCTV-5+", "CCTV-13", "CCTV-2", "CCTV-5").mapIndexed { i, name ->
            ChannelEntity("$i", i, null, name, null, null, "")
        }
        assertEquals(
            listOf("CCTV-2", "CCTV-5", "CCTV-5+", "CCTV-10", "CCTV-13"),
            ChannelDirectory.ordered(channels).map { it.name },
        )
    }

    @Test fun onlyFirstFinanceBelongsToSatellite() {
        assertEquals("卫视", ChannelDirectory.category("第一财经", "财经直播"))
        assertEquals("未分类", ChannelDirectory.category("东方财经", "导入"))
        assertEquals("央视", ChannelDirectory.category("CCTV-2 财经", "央视频·央视"))
        assertEquals("港澳台", ChannelDirectory.category("TVB 財經頻道", "港澳台"))
    }

    @Test fun categoriesMatchEveryServerChannelAndDisplayName() {
        val config = JSONObject(File("../server/config/channels.json").readText())
        val groups = config.getJSONObject("groups")
        val mapping = config.getJSONObject("channel_groups")
        val displays = config.getJSONObject("epg_names")
        val channels = config.getJSONArray("channels")
        assertEquals(listOf("央视", "卫视", "广东", "港澳台", "未分类"), ChannelDirectory.categories)
        assertEquals(ChannelDirectory.categories.dropLast(1).toSet(), groups.keys().asSequence().toSet())
        assertEquals(76, channels.length())
        val rows = (0 until channels.length()).map { index ->
            val name = channels.getString(index)
            val expected = mapping.getString(name)
            val title = groups.getString(expected)
            val display = displays.optString(name, name)
            for (label in setOf(name, display)) {
                assertEquals(label, expected, ChannelDirectory.category(label, null))
                assertEquals(label, expected, ChannelDirectory.category(label, title))
            }
            ChannelEntity(name, index, null, display, title, null, "")
        }
        assertEquals(76, rows.distinctBy { it.id }.size)
        assertEquals(listOf(20, 16, 10, 30), rows.groupingBy(ChannelDirectory::category).eachCount().values.toList())
        assertEquals(rows, ChannelDirectory.ordered(rows.reversed()))
    }

    @Test fun importedNamesAreIndependentOfProviderGroupsAndKeepQualitySuffixTolerance() {
        assertEquals("港澳台", ChannelDirectory.category("香港衛視", "省级卫视"))
        assertEquals("港澳台", ChannelDirectory.category("緯來體育", "体育"))
        assertEquals("港澳台", ChannelDirectory.category("翡翠台HD", "导入"))
        assertEquals("卫视", ChannelDirectory.category("第一财经频道", "财经"))
        assertEquals("卫视", ChannelDirectory.category("湖南卫视HD", "导入"))
        assertEquals("卫视", ChannelDirectory.category("重庆卫视", "导入"))
        assertEquals("广东", ChannelDirectory.category("广东体育高清", "导入"))
        assertEquals("广东", ChannelDirectory.category("南方經視 HD", null))
        assertEquals("未分类", ChannelDirectory.category("南方购物", null))
        // 服务端精确分组标题可承接未来新增频道，而不受第三方 provider 组名误导。
        assertEquals("港澳台", ChannelDirectory.category("未来新港台频道", "🌊港澳台"))
        assertEquals("卫视", ChannelDirectory.category("未来新财经频道", "📶省级卫视"))
        for (name in listOf("CGTN", "中国教育电视台", "未识别频道")) {
            for (group in listOf(null, "广东荔枝网", "央视频·卫视", "导入")) {
                assertEquals(name, "未分类", ChannelDirectory.category(name, group))
            }
        }
    }
}
