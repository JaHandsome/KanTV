package com.kantv.app.catalog

import com.kantv.app.playback.HubRouteSelector
import com.kantv.app.playback.RouteSourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HubSubscriptionParserMediaTest {
    private fun channel(routes: String): HubChannel {
        val body = """{"hub_schema":2,"channels":[{"channel_id":"test","routes":[$routes]}]}"""
        val parsed = HubSubscriptionParser.parse(body) as HubParseOutcome.Parsed
        assertEquals(2, parsed.subscription.hubSchema)
        return parsed.subscription.channels.single()
    }

    @Test fun allFieldsReachThePlanWithoutConfusingRouteAndMediaTimestamps() {
        val channel = channel(
            """{"route":"hls-ts","url":"a","verified_at":"route-time","media":{
                "width":3840,"height":2160,"fps":50,"bitrate_kbps":14000,"video_codec":"hevc",
                "has_audio":false,"label":"4K","verified_at":"media-time","future_field":1
            }}""",
        )
        val media = HubRouteMedia(3840, 2160, 50, 14000, "hevc", false, "4K", "media-time")
        assertEquals("route-time", channel.routes.single().verifiedAt)
        assertEquals(media, channel.routes.single().media)
        assertEquals(media, HubRouteSelector.plans(channel).single().media)
        assertEquals("4K · 50fps", media.badgeLabel())
    }

    @Test fun missingNullOrMalformedMetadataCannotBreakAnOtherwisePlayableRoute() {
        val routes = channel(
            """{"route":"hls-ts","url":"a","quality":"4k"},
                {"route":"hls-ts","url":"b","media":null},
                {"route":"hls-ts","url":"c","media":"invalid"},
                {"route":"hls-ts","url":"d","media":{"width":null,"fps":29.97,"label":"1080p","has_audio":null}},
                {"route":"hls-ts","url":"e","media":{"fps":50.0,"has_audio":true,"label":"4K"}},
                {"route":"hls-ts","url":"f","media":{"fps":"50","width":-1,"has_audio":true,"label":"720p"}}""",
        )
        val plans = HubRouteSelector.plans(routes)
        assertEquals(6, plans.size)
        assertEquals(listOf(null, null, null), plans.take(3).map { it.media })
        assertEquals(HubRouteMedia(fps = 30, label = "1080p"), plans[3].media)
        assertEquals("1080p · 30fps", plans[3].media?.badgeLabel())
        assertEquals(HubRouteMedia(fps = 50, hasAudio = true, label = "4K"), plans[4].media)
        assertEquals("4K · 50fps", plans[4].media?.badgeLabel())
        assertEquals(HubRouteMedia(hasAudio = true, label = "720p"), plans[5].media)
    }

    @Test fun badgeUsesOnlyDeclaredLabelsAndPositiveIntegerFps() {
        listOf("4K", "1080p", "720p", "SD").forEach { label ->
            assertEquals(label, HubRouteMedia(label = label).badgeLabel())
            assertEquals(label, HubRouteMedia(label = label, fps = 0).badgeLabel())
            assertEquals("$label · 50fps", HubRouteMedia(label = label, fps = 50).badgeLabel())
        }
        assertNull(HubRouteMedia(height = 2160, fps = 60).badgeLabel())
        assertNull(HubRouteMedia(label = "4K · example.invalid", fps = 50).badgeLabel())
        assertEquals("SD", HubRouteMedia(label = "SD", fps = -1, videoCodec = "secret").badgeLabel())
    }

    @Test fun catalogKeepsScoredRouteMetadataWhenOrderingNativeSourcesBeforeOfficialFallback() {
        val channel = channel(
            """{"route":"hls-ts","url":"slower","score":50,"quality":"4k","media":{"label":"4K","fps":50}},
                {"route":"hls-ts","url":"fast","score":90,"url_key":"key","quality":"1080p","media":{"label":"1080p"}},
                {"route":"hls-ts","url":"tie","score":90,"quality":"720p"}""",
        )
        val official = "https://www.yicai.com/tv"
        val plans = HubRouteSelector.plans(channel)
        assertEquals(listOf("fast", "tie", "slower"), plans.map { it.uri })
        val requests = buildCatalogPlaybackRequests(
            ChannelEntity("test", 0, null, "test", null, null, ""),
            listOf(
                CatalogSource("fast", emptyMap(), false),
                CatalogSource("local", mapOf("X-Test" to "opaque"), false),
                CatalogSource("cached", emptyMap(), false, owners = setOf("hub-subscription")),
            ),
            plans,
            official,
        )
        assertEquals(listOf("slower", "fast", "tie", "local", "cached", official), requests.map { it.uri })
        assertEquals(listOf("4K · 50fps", "1080p", null, null, null, null), requests.map { it.mediaLabel })
        assertEquals("key", requests[1].hubUrlKey)
        assertEquals(mapOf("X-Test" to "opaque"), requests[3].requestHeaders)
        assertEquals(
            listOf(
                RouteSourceKind.HUB, RouteSourceKind.HUB, RouteSourceKind.HUB,
                RouteSourceKind.M3U, RouteSourceKind.HUB, RouteSourceKind.OFFICIAL_WEB,
            ),
            requests.map { it.routeSourceKind },
        )
    }
}
