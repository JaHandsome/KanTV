package com.kantv.app.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HubRouteRegistryTest {
    private val store = HubSubscriptionStore()
    private val registry = HubRouteRegistry(store, localOfficialPages = emptyList())
    private val channel = HubChannelIdentity.internalId("news")

    @Test fun firstDeferredSubscriptionIsInvisibleToRouting() {
        store.recordSuccess(payload(1), "v1", 1L, 100L, applied = false)

        assertNull(registry.subscription())
        assertEquals(emptyList<String>(), registry.plansForInternal(channel).map { it.uri })
        assertNull(registry.fallbackRouteForInternal(channel))
    }

    @Test fun candidateAndFallbackLookupsStayOnAppliedSnapshotUntilPromotion() {
        store.recordSuccess(payload(1), "v1", 1L, 100L, applied = true)
        assertVersion(1)
        store.recordSuccess(payload(2), "v2", 2L, 200L, applied = false)
        store.recordNotModified(300L)
        assertVersion(1)
        assertEquals(1L, HubRouteRegistry(store).subscription()?.seq)

        store.recordSuccess(payload(2), "v2", 2L, 400L, applied = true)
        assertVersion(2)
    }

    private fun assertVersion(version: Int) {
        assertEquals(version.toLong(), registry.subscription()?.seq)
        assertEquals("https://example.invalid/$version.m3u8", registry.plansForInternal(channel).single().uri)
        assertEquals("official-ysp-cctv$version", registry.fallbackRouteForInternal(channel)?.page?.tvgId)
    }

    private fun payload(version: Int) = """
        {"hub_schema":2,"seq":$version,"channels":[{
          "channel_id":"news",
          "routes":[{"route":"hls-ts","url":"https://example.invalid/$version.m3u8"}],
          "fallback":{"route":"web-embed","url":"https://www.yangshipin.cn/tv/home#kantv-cctv$version"}
        }]}
    """.trimIndent()
}
