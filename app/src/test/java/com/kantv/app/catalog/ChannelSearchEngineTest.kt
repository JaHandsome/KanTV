package com.kantv.app.catalog

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelSearchEngineTest {
    private fun item(
        name: String,
        category: String = ChannelDirectory.category(name, null),
        badge: String? = null,
        programme: String? = null,
        aliases: List<String> = emptyList(),
        group: String? = null,
        id: String = name,
    ) = ChannelSearchItem(ChannelEntity(id, 0, null, name, group, null, ""), category, badge, programme, aliases)

    private val channels = listOf(
        item("CCTV-15 音乐"),
        item("CCTV5+", programme = "天下足球"),
        item("CCTV-5 体育", badge = "4K · 50fps"),
        item("TVB 翡翠台", programme = "愛·回家之開心速遞"),
        item("湖南衛視", programme = "你好，星期六"),
        item("無綫新聞台"),
        item("港台電視 31", aliases = listOf("RTHK 31")),
        item("港台电视32", aliases = listOf("RTHK32")),
        item("HOY TV", aliases = listOf("開電視")),
        item("TVB 明珠台", aliases = listOf("PEARL")),
        item("ViuTV"),
        item("CCTV-1 综合", programme = "新聞聯播"),
        item("广东卫视"),
        item("深圳都市"),
        item("4K 超高清", group = "广东荔枝网"),
        item("CCTV-8K 超高清"),
        item("星河频道", category = "港澳台"),
        item("有线新闻台", category = "港澳台"),
        item("TVBS 新闻", category = "港澳台"),
        item("澳門資訊", category = "港澳台"),
    )

    private fun names(query: String, preset: ChannelSearchPreset = ChannelSearchPreset.ALL) =
        ChannelSearchEngine.search(channels, query, preset).map { it.item.channel.name }

    @Test fun targetChannelsAndTraditionalAliasesMatchByInitials() {
        assertEquals("BTWS", PinyinInitials.of("兵团卫视"))
        assertEquals("TYXX", PinyinInitials.of("体育休闲"))
        assertEquals("WLYL", PinyinInitials.of("緯來育樂"))
        assertEquals("WXXWT", PinyinInitials.of("無綫新聞台"))
        val channel = item("体育频道", aliases = listOf("緯來體育"))
        assertEquals(SearchMatchReason.ALIAS, ChannelSearchEngine.search(listOf(channel), "WLTY").single().reason)
    }

    @Test fun everyBuiltInChannelAndAliasHasInitialsForAllHanCharacters() {
        val file = listOf(File("../server/config/channels.json"), File("server/config/channels.json")).first(File::isFile)
        val config = JSONObject(file.readText())
        val channels = config.getJSONArray("channels")
        val aliases = config.getJSONObject("aliases")
        val aliasKeys = aliases.keys().asSequence().toList()
        val names = List(channels.length()) { channels.getString(it) } +
            aliasKeys + aliasKeys.map { aliases.getString(it) }
        val missing = names.joinToString("").toSet().filter { char ->
            Character.UnicodeScript.of(char.code) == Character.UnicodeScript.HAN &&
                PinyinInitials.of(char.toString()).singleOrNull() !in 'A'..'Z'
        }
        assertTrue("缺少首字母 $missing", missing.isEmpty())
    }

    @Test fun emptyQueryReturnsTheDirectoryInOrderWithoutMergingOrDroppingAnyRow() {
        val rows = listOf(item("同名", id = "two"), item("同名", id = "one"))
        val hits = ChannelSearchEngine.search(rows, "  ")
        assertEquals(rows, hits.map { it.item })
        assertTrue(hits.all { it.reason == SearchMatchReason.PRESET && it.matchedProgramme == null })
        assertTrue(ChannelSearchEngine.search(emptyList(), "FC").isEmpty())
        assertTrue(names("ZZZ999").isEmpty())
        assertTrue(names("---").isEmpty())
        assertTrue(names("?!").isEmpty())
    }

    @Test fun numbersMatchChannelNumberStartsAndKeepPlusSeparate() {
        assertEquals(listOf("CCTV5+", "CCTV-5 体育"), names("5"))
        assertEquals(listOf("CCTV5+", "CCTV-5 体育"), names(" cctv ５ "))
        assertEquals(listOf("CCTV5+"), names("CCTV５＋"))
        assertEquals(listOf("港台電視 31"), names("31"))
        assertEquals(listOf("港台電視 31", "港台电视32"), names("3"))
        assertEquals(listOf("港台电视32"), names("GTDS32"))
    }

    @Test fun initialsAreContiguousAndIndependentOfScriptOrLatinPrefix() {
        assertEquals(listOf("TVB 翡翠台"), names("fc"))
        assertEquals(listOf("湖南衛視"), names("HN"))
        assertEquals(listOf("無綫新聞台"), names("wx"))
        assertEquals(listOf("港台電視 31", "港台电视32"), names("GT"))
        assertEquals(listOf("無綫新聞台"), names("无线新闻"))
        assertEquals(listOf("無綫新聞台"), names("無線新聞"))
        assertEquals(listOf("广东卫视"), names("廣東衛視"))
        assertEquals("CQWS", PinyinInitials.of("重慶衛視"))
        assertEquals("XZZY", PinyinInitials.of("西藏藏语"))
        assertEquals("XJWLMQ", PinyinInitials.of("新疆乌鲁木齐"))
        assertEquals("HLJHEB", PinyinInitials.of("黑龙江哈尔滨"))
        assertEquals("NMGHHHT", PinyinInitials.of("内蒙古呼和浩特"))
        assertEquals("TWDSXW", PinyinInitials.of("臺灣東森新聞"))
        assertEquals("GDSZ", PinyinInitials.of("廣東深圳"))
        assertEquals("CCTV15YY", PinyinInitials.of("CCTV-15 音樂"))
        assertEquals("ZWTX", PinyinInitials.of("朝闻天下"))
        assertTrue(ChannelSearchEngine.search(listOf(item("翡未知翠")), "FC").isEmpty())
    }

    @Test fun englishAndOnlyTheSuppliedAliasesMatchIncludingAliasInitials() {
        assertEquals(listOf("HOY TV"), names("hoy"))
        assertEquals(listOf("ViuTV"), names("VIU"))
        assertEquals(listOf("TVB 翡翠台", "TVB 明珠台", "TVBS 新闻"), names("tvb"))
        assertEquals(5, names("CCTV").size)
        assertEquals(listOf("HOY TV"), names("KDS"))
        assertEquals(listOf("HOY TV"), names("开电视"))
        assertEquals(listOf("港台電視 31", "港台电视32"), names("rthk"))
        assertEquals(listOf("TVB 明珠台"), names("PEARL"))
        assertEquals(SearchMatchReason.ALIAS, ChannelSearchEngine.search(channels, "KDS").single().reason)
        assertTrue(ChannelSearchEngine.search(listOf(item("HOY TV")), "开电视").isEmpty())
    }

    @Test fun programmesMatchOriginalSimplifiedAndInitialsButReturnTheOriginalTitle() {
        for (query in listOf("新闻联播", "新聞聯播", "XWLB")) {
            val hit = ChannelSearchEngine.search(channels, query).single()
            assertEquals("CCTV-1 综合", hit.item.channel.name)
            assertEquals(SearchMatchReason.PROGRAMME, hit.reason)
            assertEquals("新聞聯播", hit.matchedProgramme)
        }
        assertEquals(listOf("TVB 翡翠台"), names("AHJZKXSD"))
        assertEquals(listOf("湖南衛視"), names("NHXQL"))
        assertEquals(listOf("CCTV5+"), names("TXZQ"))
        assertNull(ChannelSearchEngine.search(channels, "FC").single().matchedProgramme)
    }

    @Test fun strongerMatchesComeFirstAndEachTierPreservesDirectoryOrder() {
        val rows = listOf(
            item("节目", programme = "FC 直播"),
            item("频道 FC"),
            item("别名", aliases = listOf("FC")),
            item("TVB翡翠台", programme = "FC"),
            item("翡翠中文"),
            item("FC1"),
        )
        val hits = ChannelSearchEngine.search(rows, "FC")
        assertEquals(listOf(5, 3, 4, 2, 1, 0).map(rows::get), hits.map { it.item })
        assertEquals(
            listOf(
                SearchMatchReason.EXACT_OR_PREFIX, SearchMatchReason.PINYIN_INITIALS,
                SearchMatchReason.PINYIN_INITIALS, SearchMatchReason.ALIAS,
                SearchMatchReason.CONTAINS, SearchMatchReason.PROGRAMME,
            ),
            hits.map { it.reason },
        )
    }

    @Test fun presetsFilterBeforeMatchingAndDoNotTreatAllGreaterChinaChannelsAsHongKong() {
        assertEquals(listOf("全部", "香港", "4K", "央视", "卫视", "广东"), ChannelSearchPreset.entries.map { it.label })
        assertEquals(
            listOf("TVB 翡翠台", "無綫新聞台", "港台電視 31", "港台电视32", "HOY TV", "TVB 明珠台", "ViuTV", "星河频道", "有线新闻台"),
            names("", ChannelSearchPreset.HONG_KONG),
        )
        assertEquals(listOf("CCTV-5 体育", "4K 超高清", "CCTV-8K 超高清"), names("", ChannelSearchPreset.UHD_4K))
        assertEquals(listOf("CCTV-5 体育"), names("5", ChannelSearchPreset.UHD_4K))
        assertEquals(names("CCTV"), names("", ChannelSearchPreset.CCTV))
        assertEquals(listOf("湖南衛視", "广东卫视"), names("", ChannelSearchPreset.SATELLITE))
        assertEquals(listOf("广东卫视", "深圳都市", "4K 超高清"), names("", ChannelSearchPreset.GUANGDONG))
        assertTrue(names("XWLB", ChannelSearchPreset.GUANGDONG).isEmpty())
    }

    @Test fun browseAndSearchAgreeOnCctvInclusion() {
        val sample = listOf(
            item("CCTV-1 综合"),
            item("CCTV-5 体育"),
            item("CCTV5+"),
            item("CCTV-13 新闻"),
            item("CCTV-14 少儿"),
            item("CCTV-16 奥林匹克"),
            item("央视频精选"),
            item("CGTN 国际"),
            item("广东体育"),
            item("无线新闻"),
        )
        val browseCctv = sample.filter { it.category == "央视" }.map { it.channel.name }
        val searchCctv = ChannelSearchEngine.search(sample, "", ChannelSearchPreset.CCTV).map { it.item.channel.name }
        assertEquals(
            listOf("CCTV-1 综合", "CCTV-5 体育", "CCTV5+", "CCTV-13 新闻", "CCTV-14 少儿", "CCTV-16 奥林匹克", "央视频精选"),
            browseCctv,
        )
        assertEquals(browseCctv, searchCctv)
    }
}
