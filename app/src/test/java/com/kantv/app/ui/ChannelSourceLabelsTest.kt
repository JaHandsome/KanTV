package com.kantv.app.ui

import com.kantv.app.catalog.HubChannelIdentity
import com.kantv.app.catalog.HubRouteRegistry
import com.kantv.app.catalog.HubSubscriptionStore
import com.kantv.app.playback.PlaybackRequest
import com.kantv.app.playback.RouteSourceKind
import com.kantv.app.playback.SupportedWebLivePage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelSourceLabelsTest {
    @Test
    fun hubBadgeUsesOnlyTheFirstPlayableRoute() {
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
        fun badge(id: String) = registry.plansForInternal(HubChannelIdentity.internalId(id)).firstOrNull()?.media?.badgeLabel()
        assertEquals("1080p · 50fps", badge("news"))
        assertNull(badge("blocked"))
        assertNull(badge("unlabelled"))
    }

    @Test fun retainedHubPageGetsTheActiveMarkForItsCanonicalGeckoUrl() {
        val page = PlaybackRequest("c", "https://www.yangshipin.cn/tv/home#kantv-cctv1", hubRoute = "web-embed")
        val canonical = requireNotNull(SupportedWebLivePage.from(page.uri)).url
        assertTrue(page.uri != canonical)
        val requests = listOf(PlaybackRequest("c", "local"), page)
        assertEquals(listOf("自定义线路 1", "✓ 央视频"), ChannelSourceLabels.labelsForRequests(requests, canonical))
    }

    @Test
    fun officialPageUriGetsProviderNameWithoutAnyTransportDetail() {
        val uri = "https://www.yicai.com/tv"

        val labels = ChannelSourceLabels.labelsForRequests(listOf(PlaybackRequest("channel", uri)))

        assertEquals(1, labels.size)
        assertTrue(labels[0].contains("第一财经"))
        assertFalse(labels[0].contains(uri))
    }

    @Test
    fun importedAddressesAreNumberedInOrderRegardlessOfPosition() {
        val uris = listOf(
            "https://example.com/a/playlist.m3u8",
            "https://www.yicai.com/tv",
            "http://192.168.0.1:8000/secret-token/stream",
        )

        val labels = ChannelSourceLabels.labelsForRequests(uris.map { PlaybackRequest("channel", it) })

        assertEquals(3, labels.size)
        assertEquals("自定义线路 1", labels[0])
        assertEquals("自定义线路 2", labels[2])
        // 安全口径：任何标签都不得回显原始地址（含内网地址与 token 参数）。
        labels.forEachIndexed { index, label ->
            assertFalse("label $index leaks uri", label.contains(uris[index]))
        }
    }

    @Test fun mixedSourcesHaveIndependentCountersAndOnlyTheActiveUriGetsATick() {
        val requests = listOf(
            PlaybackRequest("c", "https://www.yangshipin.cn/tv/home#kantv-cctv1"),
            PlaybackRequest("c", "a", hubRoute = "hls-ts", mediaLabel = "4K · 50fps"),
            PlaybackRequest("c", "local", mediaLabel = "4K"),
            PlaybackRequest("c", "b", routeSourceKind = RouteSourceKind.HUB, mediaLabel = "1080p"),
            PlaybackRequest("c", "c", hubRoute = "flv"),
            PlaybackRequest("c", "https://www.gdtv.cn/tvChannelDetail/43"),
            PlaybackRequest("c", "https://news.tvb.com/tc/live/C"),
            PlaybackRequest("c", "https://tv.cctv.com/live/cctv1/"),
            PlaybackRequest("c", "https://www.yicai.com/tv", hubRoute = "web-embed"),
            PlaybackRequest("c", "another"),
        )
        val expected = listOf(
            "央视频", "线路 1 · 4K · 50fps", "自定义线路 1", "✓ 线路 2 · 1080p", "线路 3",
            "广东荔枝网", "TVB 官网", "央视官网", "第一财经官网（可能需要登录）", "自定义线路 2",
        )
        assertEquals(expected, ChannelSourceLabels.labelsForRequests(requests, "b"))
        assertEquals("✓ 央视频", ChannelSourceLabels.labelsForRequests(requests, requests.first().uri).first())
        assertEquals("✓ 自定义线路 2", ChannelSourceLabels.labelsForRequests(requests, "another").last())
        assertEquals(emptyList<String>(), ChannelSourceLabels.labelsForRequests(emptyList()))
        expected.forEach { label ->
            assertFalse("jargon leaked in $label", label.contains("频道枢纽") || label.contains("自添来源"))
        }
    }

    @Test fun noTransportDetailsCanBeSmuggledThroughTheBadgeOrHeaders() {
        val requests = listOf("4K · 50fps\nX-Test: secret", "720p?token=secret", "192.0.2.1", "example.invalid").map {
            PlaybackRequest(
                channelId = "test",
                uri = "https://example.invalid/path?token=secret",
                requestHeaders = mapOf("X-Test" to "secret"),
                hubRoute = "hls-ts",
                hubUrlKey = "opaque",
                mediaLabel = it,
            )
        }
        assertEquals((1..4).map { "线路 $it" }, ChannelSourceLabels.labelsForRequests(requests, "different"))
    }
}
