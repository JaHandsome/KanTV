package com.kantv.app.catalog

import com.kantv.app.playback.HubRouteSelector
import com.kantv.app.playback.PlaybackRequest
import com.kantv.app.playback.RouteSourceKind
import com.kantv.app.playback.SourceQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogSourceOrderingTest {
    @Test fun ordinaryFlvUsesOnlyThePathAndHubRouteOverridesSuffix() {
        val json = """{"hub_schema":2,"channels":[{"channel_id":"one","routes":[
            {"route":"flv","url":"https://example.invalid/a.m3u8"},
            {"route":"hls-ts","url":"https://example.invalid/b.flv"}
        ]}]}"""
        val hub = (HubSubscriptionParser.parse(json) as HubParseOutcome.Parsed).subscription.channels.single()
        val requests = buildCatalogPlaybackRequests(
            ChannelEntity("one", 0, null, "one", null, null, ""),
            listOf("one.FLV?x=a.ts#b.mpd", "two.flv#anchor", "three?x=.flv", "four.ts#x.flv", "five.mpd").map {
                CatalogSource("https://example.invalid/$it", emptyMap(), official = false)
            },
            HubRouteSelector.plans(hub),
        )
        assertEquals(
            listOf("video/x-flv", "application/x-mpegURL", "video/x-flv", "video/x-flv", null, "video/mp2t", "application/dash+xml"),
            requests.map { it.mimeType },
        )
    }

    private fun request(uri: String, quality: Int = SourceQuality.NONE) = PlaybackRequest(
        channelId = "channel",
        uri = uri,
        quality = quality,
    )

    @Test
    fun serverScoreOrderPrecedesQualityAndDuplicateStoredUrisAreExcluded() {
        val highScore = request("http://a/one", SourceQuality.parse("1080p"))
        val lowScore = request("http://a/two", SourceQuality.parse("1080p"))
        val uhd = request("http://a/three", SourceQuality.parse("4k"))
        val custom = listOf(request("http://b/one"), request("http://b/two"))
        val hub = listOf(highScore, lowScore, uhd)
        val stored = listOf(request(uhd.uri)) + custom
        assertEquals(hub + custom, combinePlaybackRequests(hub, stored))
    }

    @Test fun catalogKeepsHubBadgesAndSourceKindsThroughNativeOrdering() {
        val body = """{"hub_schema":2,"channels":[{"channel_id":"one","routes":[
            {"route":"hls-ts","url":"native","url_key":"key","media":{"label":"4K","fps":50}}
        ]}]}"""
        val hub = (HubSubscriptionParser.parse(body) as HubParseOutcome.Parsed).subscription.channels.single()
        val official = "https://www.yangshipin.cn/tv/home#kantv-cctv1"
        val requests = buildCatalogPlaybackRequests(
            channel = ChannelEntity("one", 0, null, "one", null, null, ""),
            stored = listOf(
                CatalogSource(official, emptyMap(), official = true),
                CatalogSource("native", emptyMap(), official = false),
                CatalogSource("custom", emptyMap(), official = false),
            ),
            hubPlans = HubRouteSelector.plans(hub),
        )

        assertEquals(listOf("native", "custom"), requests.map { it.uri })
        assertEquals(listOf("4K · 50fps", null), requests.map { it.mediaLabel })
        assertEquals("key", requests.first().hubUrlKey)
        assertEquals(
            listOf(RouteSourceKind.HUB, RouteSourceKind.M3U),
            requests.map { it.routeSourceKind },
        )
    }

    @Test fun distinctNativeHeadersArePreserved() {
        val native = request("https://example.invalid/live")
        val other = native.copy(requestHeaders = mapOf("X-Fixture" to "other"))
        val stored = listOf(native, other)
        assertEquals(stored, combinePlaybackRequests(emptyList(), stored))
    }

    @Test
    fun qualityIsNeverInferredFromAUrl() {
        // Names that clearly contain a resolution must stay NONE unless the hub said so.
        assertEquals(SourceQuality.NONE, SourceQuality.parse(null))
        assertEquals(SourceQuality.NONE, SourceQuality.parse(""))
        assertEquals(SourceQuality.NONE, SourceQuality.parse("auto"))
        assertEquals(SourceQuality.NONE, SourceQuality.parse("原画"))
        assertTrue(SourceQuality.isKnown(SourceQuality.parse("1080p")))
        assertTrue(SourceQuality.isKnown(SourceQuality.parse("4k")))
        assertNotEquals(SourceQuality.NONE, SourceQuality.parse("720p"))
    }

    @Test
    fun aStrayQualityValueCannotOutrankTheCeiling() {
        val clamped = SourceQuality.qualityOf(Int.MAX_VALUE)
        assertTrue(clamped <= 8_000)
        assertTrue(SourceQuality.qualityOf(SourceQuality.parse("4k")) <= clamped || clamped == 8_000)
        assertEquals(SourceQuality.NONE, SourceQuality.qualityOf(Int.MIN_VALUE))
    }
}
