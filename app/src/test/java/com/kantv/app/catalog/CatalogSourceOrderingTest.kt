package com.kantv.app.catalog

import com.kantv.app.playback.HubRouteSelector
import com.kantv.app.playback.PlaybackRequest
import com.kantv.app.playback.RouteSourceKind
import com.kantv.app.playback.SourceQuality
import com.kantv.app.playback.SupportedWebLivePage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogSourceOrderingTest {
    private fun request(uri: String, quality: Int = SourceQuality.NONE) = PlaybackRequest(
        channelId = "channel",
        uri = uri,
        quality = quality,
    )

    @Test
    fun nativeSourcesComeFirstAndBothGroupsKeepTheirRelativeOrder() {
        val sources = listOf(
            CatalogSource("http://a/1", emptyMap(), official = false),
            CatalogSource("http://b/1", emptyMap(), official = true),
            CatalogSource("http://c/1", emptyMap(), official = false),
            CatalogSource("http://d/1", emptyMap(), official = true),
        )

        val ordered = CatalogSourceOrdering.stable(sources)

        assertEquals(
            listOf("http://a/1", "http://c/1", "http://b/1", "http://d/1"),
            ordered.map { it.url },
        )
        // Nothing is dropped and nothing is duplicated.
        assertEquals(sources.size, ordered.size)
        assertEquals(sources.map { it.url }.toSet(), ordered.map { it.url }.toSet())
    }

    @Test
    fun nativeFirstPreservesAllCandidatesAndRelativeOrderWithinEachGroup() {
        val nativeA = request("http://a/one")
        val nativeB = request("http://a/two")
        val nativeC = request("http://a/three")
        val first = request("https://www.yangshipin.cn/tv/home#kantv-cctv1")
        val last = request("https://www.yangshipin.cn/tv/home#kantv-cctv2")
        val ordered = CatalogSourceOrdering.nativeFirstOfficialWebFallback(
            listOf(first, nativeA, nativeB, last, nativeC),
        )
        assertEquals(listOf(nativeA, nativeB, nativeC, first, last), ordered)
        assertEquals(5, ordered.toSet().size)
        assertEquals(listOf(first, last), CatalogSourceOrdering.nativeFirstOfficialWebFallback(listOf(first, last)))
    }

    @Test
    fun hubQualityThenScorePrecedeCustomSourcesAndEachFallbackAppearsOnce() {
        val highScore = request("http://a/one", SourceQuality.parse("1080p"))
        val lowScore = request("http://a/two", SourceQuality.parse("1080p"))
        val uhd = request("http://a/three", SourceQuality.parse("4k"))
        val hubPage = request("https://www.yangshipin.cn/tv/home#kantv-cctv1").copy(hubRoute = "web-embed")
        val localPage = request("https://www.yangshipin.cn/tv/home#kantv-cctv2")
        val custom = listOf(request("http://b/one"), request("http://b/two"))
        val hub = listOf(hubPage, highScore, lowScore, uhd)
        val stored = listOf(localPage, hubPage.copy(hubRoute = null), request(uhd.uri)) + custom
        val expected = listOf(uhd, highScore, lowScore) + custom + listOf(hubPage, localPage)
        assertEquals(expected, combinePlaybackRequests(hub, stored, hubPage.copy(hubRoute = null)))
        assertEquals(expected, combinePlaybackRequests(hub, stored, localPage))
        assertEquals(expected, combinePlaybackRequests(hub, custom, localPage))
        assertEquals(listOf(localPage), combinePlaybackRequests(emptyList(), emptyList(), localPage))
    }

    @Test fun catalogKeepsHubBadgesAndSourceKindsThroughNativeOrderingAndWebDeduplication() {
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
            fallbackUrl = requireNotNull(SupportedWebLivePage.from(official)).url,
        )

        assertEquals(listOf("native", "custom", official), requests.map { it.uri })
        assertEquals(listOf("4K · 50fps", null, null), requests.map { it.mediaLabel })
        assertEquals("key", requests.first().hubUrlKey)
        assertEquals(
            listOf(RouteSourceKind.HUB, RouteSourceKind.M3U, RouteSourceKind.OFFICIAL_WEB),
            requests.map { it.routeSourceKind },
        )
    }

    @Test fun blockedPagesAreLastEvenWhenTheyUseAnOfficialPlayer() {
        val official = requireNotNull(SupportedWebLivePage.from("https://www.yangshipin.cn/tv/home#kantv-cctv1"))
        val resolved = official.copy(officialPlayer = false)
        val blocked = official.copy(playbackBlockedMessage = "Unavailable")
        val blockedResolved = resolved.copy(playbackBlockedMessage = "Unavailable")
        assertEquals(
            listOf(2, 1, 0, 2, 0),
            listOf(blocked, official, null, blockedResolved, resolved).map(CatalogSourceOrdering::sourceTier),
        )
    }

    @Test fun canonicalOfficialPagePreservesHubMetadataAndDistinctNativeHeaders() {
        val hub = request("https://www.yangshipin.cn/tv/home#kantv-cctv1").copy(
            hubRoute = "web-embed", hubUrlKey = "a".repeat(40),
        )
        val canonical = request(requireNotNull(SupportedWebLivePage.from(hub.uri)).url)
        assertNotEquals(hub.uri, canonical.uri)
        val native = request("https://example.invalid/live")
        val other = native.copy(requestHeaders = mapOf("X-Fixture" to "other"))
        assertEquals(
            listOf(native, other, hub),
            combinePlaybackRequests(listOf(hub), listOf(canonical, native, other), canonical),
        )
        val variant = request(hub.uri)
        assertEquals(listOf(variant), combinePlaybackRequests(emptyList(), listOf(variant), canonical))
        assertEquals(listOf(hub), combinePlaybackRequests(listOf(hub, canonical), emptyList(), null))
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
