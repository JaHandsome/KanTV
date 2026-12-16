package com.kantv.app.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HubEndpointPolicyTest {
    @Test fun normalizesOnlyKnownPastedPathsAndAddsScheme() {
        val paths = listOf("", "/", "/live.m3u", "/live.media3.json", "/healthz", "/status", "/api/hub/v1/subscription")
        paths.forEach { path ->
            assertEquals("http://tv.lan:8420", HubEndpointPolicy.normalizeRuntimeEndpoint(" tv.lan:8420$path// "))
            assertEquals("https://example.com", HubEndpointPolicy.normalizeRuntimeEndpoint("https://example.com$path "))
        }
        assertEquals("http://localhost", HubEndpointPolicy.normalizeRuntimeEndpoint("localhost"))
        assertNull(HubEndpointPolicy.normalizeRuntimeEndpoint("tv.lan/extra/live.m3u"))
    }

    @Test fun invalidInputIsDistinguishedFromPublicCleartext() {
        assertEquals(HubEndpointError.EMPTY, HubEndpointPolicy.runtimeEndpointError("  "))
        assertFalse(HubEndpointPolicy.validRuntimeEndpoint(null))
        listOf(
            "http://", "http://bad host", "file://nas", "http://user@nas", "nas:0", "nas:99999", "nas:",
            "nas/live.m3u?q=1", "nas#fragment", "https://example.com/sub", "nas/status?x=/status",
        ).forEach { raw ->
            assertEquals(raw, HubEndpointError.INVALID_FORMAT, HubEndpointPolicy.runtimeEndpointError(raw))
            assertNull(HubEndpointPolicy.normalizeRuntimeEndpoint(raw))
        }
        listOf("http://example.com:8420", "example.com", "nas.local.example.com", "tv.ts.net.example.com").forEach {
            assertEquals(HubEndpointError.CLEARTEXT_PUBLIC_HOST, HubEndpointPolicy.runtimeEndpointError(it))
            assertNull(HubEndpointPolicy.normalizeRuntimeEndpoint(it))
        }
        assertTrue(HubEndpointPolicy.validEndpoint("http://example.com:8420"))
        assertFalse(HubEndpointPolicy.validRuntimeEndpoint("http://example.com:8420"))
        assertTrue(HubEndpointPolicy.validRuntimeEndpoint("https://example.com:8420"))
    }

    @Test fun acceptsLanTailnetAndSingleLabelHosts() {
        listOf("10.0.2.2", "192.168.1.10", "localhost", "tv", "NAS.LOCAL", "tv.lan", "box.home.arpa", "nas.family.ts.net")
            .forEach { assertTrue(it, HubEndpointPolicy.validRuntimeEndpoint("http://$it:8420")) }
    }

    @Test fun numericOctetBoundariesExcludeAdjacentPublicRanges() {
        for (second in 0..255) {
            assertTrue(HubEndpointPolicy.isPrivateIpv4(127, second))
            assertTrue(HubEndpointPolicy.isPrivateIpv4(10, second))
            assertEquals(second in 16..31, HubEndpointPolicy.isPrivateIpv4(172, second))
            assertEquals(second == 168, HubEndpointPolicy.isPrivateIpv4(192, second))
            assertEquals(second == 254, HubEndpointPolicy.isPrivateIpv4(169, second))
            assertEquals(second in 64..127, HubEndpointPolicy.isPrivateIpv4(100, second))
        }
    }
}
