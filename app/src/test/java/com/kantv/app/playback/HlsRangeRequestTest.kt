package com.kantv.app.playback

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection

class HlsRangeRequestTest {
    private fun plan(
        response: Map<String, List<String>> = fullHeaders,
        status: Int = 200,
        target: String = TEST_TS,
    ) = HlsRangeRequest.from(TEST_TS, target, mapOf("Cookie" to "test"), status, response)

    @Test fun boundedLengthsStatusEncodingRangeSupportAndValidatorsAreMandatory() {
        for (n in listOf(1_048_576, 16_777_216)) {
            assertEquals(n / 2, plan(fullHeaders + ("Content-Length" to listOf("$n")))!!.mid)
        }
        for (n in listOf("1048575", "16777217", "unknown", "999999999999999999999")) {
            assertNull(plan(fullHeaders + ("Content-Length" to listOf(n))))
        }
        assertNull(plan(status = 206))
        assertNull(plan(target = "file:///live.ts"))
        assertNull(plan(fullHeaders - "Content-Length"))
        assertNull(plan(fullHeaders + ("Content-Encoding" to listOf("gzip"))))
        assertNull(plan(fullHeaders + ("Accept-Ranges" to listOf("notbytes"))))
        assertNull(plan(fullHeaders - "Accept-Ranges"))
        assertNull(plan(fullHeaders - "ETag" - "Last-Modified"))
        assertNull(plan(fullHeaders - "Last-Modified" + ("ETag" to listOf("W/$TAG"))))
        assertNull(plan(fullHeaders + ("content-length" to listOf("1"))))
    }

    @Test fun weakTagUsesDateAndSameOriginKeepsHeaders() {
        val request = plan(fullHeaders + ("ETag" to listOf("W/$TAG")), target = "https://example.invalid:443/final.ts")!!
        val connection = object : HttpURLConnection(request.url) {
            override fun getResponseCode() = 206
            override fun getHeaderFields() = partialHeaders - "ETag" - "Last-Modified"
            override fun getInputStream() = ByteArrayInputStream(segmentBytes, MID, SIZE - MID)
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
        }
        assertArrayEquals(segmentBytes.copyOfRange(MID, SIZE), request.download(connection))
        assertEquals(DATE, connection.getRequestProperty("If-Range"))
        assertEquals("test", connection.getRequestProperty("Cookie"))
        assertTrue(connection.getRequestProperty("Range").startsWith("bytes="))
    }

    @Test fun retryAfterAcceptsDeltaSecondsAndHttpDateAndBoundsUntrustedDelays() {
        val atDate = 1_445_412_480_000L
        assertEquals(600_000L, retryAfterMs(DATE, atDate - 600_000))
        assertEquals(600_000L, retryAfterMs(" 600 "))
        assertEquals(86_400_000L, retryAfterMs("999999999999999999999999"))
        assertEquals(86_400_000L, retryAfterMs(DATE, atDate - 100_000_000))
        for (value in listOf(null, "", "-10", "0", "10", "299", "1.5", "tomorrow", DATE)) {
            assertEquals(300_000L, retryAfterMs(value, atDate + 1_000))
        }
    }
}
