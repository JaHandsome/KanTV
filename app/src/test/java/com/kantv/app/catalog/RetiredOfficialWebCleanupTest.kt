package com.kantv.app.catalog

import com.kantv.app.data.M3uPlaylistImporter
import com.kantv.app.data.ReadyPlaylistImport
import com.kantv.app.playback.HubRouteSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RetiredOfficialWebCleanupTest {
    @Test fun matchesAllFormerCatalogHostsButNotNamesInPathsQueriesOrOtherDomains() {
        for (domain in listOf(
            "yangshipin.cn", "gdtv.cn", "yicai.com", "tv.cctv.com", "news.tvb.com",
            "www.rthk.hk", "news.now.com", "www.tdm.com.mo", "news.ebc.net.tw",
            "news.cts.com.tw", "news.pts.org.tw", "www.ctitv.com.tw", "news.tvbs.com.tw",
        )) {
            assertTrue(domain, RetiredOfficialWebCleanup.matches("https://$domain/live?channel=1#channel"))
            assertTrue(domain, RetiredOfficialWebCleanup.matches(" HTTP://${domain.uppercase()}.:8080/invalid path "))
            assertFalse(domain, RetiredOfficialWebCleanup.matches("https://cdn.$domain/live/stream.m3u8"))
            assertFalse(domain, RetiredOfficialWebCleanup.matches("https://$domain/live/playlist.m3u8?token=abc"))
            assertFalse(domain, RetiredOfficialWebCleanup.matches("https://$domain.example.invalid/stream"))
            assertFalse(domain, RetiredOfficialWebCleanup.matches("https://other$domain.invalid/stream"))
            assertFalse(domain, RetiredOfficialWebCleanup.matches("https://example.invalid/$domain?ref=https://$domain/"))
        }
        assertTrue(RetiredOfficialWebCleanup.matches("https://example.invalid@www.yicai.com/tv"))
        assertTrue(RetiredOfficialWebCleanup.matches("https://www%2Egdtv.cn/live"))
        assertTrue(RetiredOfficialWebCleanup.matches("https://www.yicai.com\\tv"))
        assertFalse(RetiredOfficialWebCleanup.matches("https://news.tvb.com@example.invalid/stream"))
        assertFalse(RetiredOfficialWebCleanup.matches("https://notyicai.com/stream"))
        assertFalse(RetiredOfficialWebCleanup.matches("https://media.cctv.com/stream"))
    }

    @Test fun playbackRequestsRejectMarkedAndUnmarkedPagesEvenBeforeScrub() {
        val channel = ChannelEntity("one", 7, null, "one", null, null, "")
        val stored = CatalogSourceCodec.decode("""[
            {"url":"https://example.invalid/page","official":true},
            {"url":"https://www.yangshipin.cn/tv/home?pid=42#kantv-cctv1","official":false},
            {"url":"https://news.tvb.com/tc/live/C"},
            {"url":"https://example.invalid/a","headers":{"X-Fixture":"preserved"}}
        ]""")
        val body = """{"hub_schema":2,"channels":[{"channel_id":"one","routes":[
            {"route":"hls-ts","url":"https://example.invalid/native"}
        ]}]}"""
        val plan = HubRouteSelector.plans(
            (HubSubscriptionParser.parse(body) as HubParseOutcome.Parsed).subscription.channels.single(),
        ).single()
        val plans = listOf(
            plan.copy(uri = "https://www.gdtv.cn/tvChannelDetail/43"),
            plan.copy(route = HubRouteType.WEB_EMBED, uri = "https://example.invalid/web"),
            plan.copy(uri = stored.first().url),
            plan,
        )
        val requests = buildCatalogPlaybackRequests(channel, stored, plans)
        assertEquals(listOf(plan.uri, "https://example.invalid/a"), requests.map { it.uri })
        assertEquals(mapOf("X-Fixture" to "preserved"), requests.last().requestHeaders)
        assertTrue(buildCatalogPlaybackRequests(channel, stored.dropLast(1), plans.dropLast(1)).isEmpty())
        assertEquals(4, stored.size)
    }

    @Test fun playlistRefreshCannotReintroduceRetiredPages() {
        val text = """#EXTM3U
            #EXTINF:-1,Old
            https://tv.cctv.com/live/cctv1/
            #EXTINF:-1,New
            https://example.invalid/stream.m3u8
        """.trimIndent()
        val ready = M3uPlaylistImporter().prepare(text) as ReadyPlaylistImport
        assertEquals(listOf("New"), ready.importableChannels().map { it.name })
    }
}
