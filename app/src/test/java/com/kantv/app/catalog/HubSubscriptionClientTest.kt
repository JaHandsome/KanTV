package com.kantv.app.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.zip.GZIPOutputStream

class HubSubscriptionClientTest {
    private val limit = HttpUrlConnectionHubTransport.MAX_PAYLOAD_BYTES

    private fun connection(
        code: Int = 200,
        contentType: String? = "application/json",
        headers: Map<String, String> = emptyMap(),
        bodyBytes: ByteArray = ByteArray(0),
    ): HttpURLConnection = object : HttpURLConnection(URI("https://fixture.invalid").toURL()) {
        override fun getResponseCode() = code
        override fun getContentType() = contentType
        override fun getHeaderField(name: String?): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        override fun getInputStream() = bodyBytes.inputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
    }

    private fun withoutLength(bytes: Int): HubHttpResponse =
        HttpUrlConnectionHubTransport().readResponse(connection(bodyBytes = ByteArray(bytes)))

    private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().also { out ->
        GZIPOutputStream(out).use { it.write(bytes) }
    }.toByteArray()

    @Test fun oversizedStreamWithoutContentLengthCannotBeParsedAsTruncatedJson() {
        val response = withoutLength(limit + 1)
        assertNull(response.body)
        val client = HubSubscriptionClient(
            endpoint = "https://fixture.invalid",
            identity = HubClientIdentity("kantv", "test", "fixture"),
            transport = object : HubHttpTransport {
                override fun get(uri: String, ifNoneMatch: String?) = response
            },
        )
        assertEquals(HubFetchOutcome.Failed(HubSubscriptionStatus.TOO_LARGE), client.fetch())
    }

    @Test fun exactLimitWithoutContentLengthIsAccepted() {
        assertEquals(limit, withoutLength(limit).body?.size)
    }

    @Test fun gzipResponseIsTransparentlyDecompressedIntoValidSubscription() {
        val json = """{"hub_schema":2,"seq":7,"channels":[]}"""
        val compressed = gzip(json.toByteArray(Charsets.UTF_8))
        val response = HttpUrlConnectionHubTransport().readResponse(
            connection(
                headers = mapOf("Content-Encoding" to "gzip", "ETag" to "\"gz-1\""),
                bodyBytes = compressed,
            ),
        )
        assertEquals(json, response.body?.toString(Charsets.UTF_8))
        assertEquals("\"gz-1\"", response.etag)

        val client = HubSubscriptionClient(
            endpoint = "https://fixture.invalid",
            identity = HubClientIdentity("kantv", "test", "fixture"),
            transport = object : HubHttpTransport {
                override fun get(uri: String, ifNoneMatch: String?) = response
            },
        )
        val outcome = client.fetch()
        assertTrue(outcome is HubFetchOutcome.Fetched)
        assertEquals(7L, (outcome as HubFetchOutcome.Fetched).subscription.seq)
    }

    @Test fun gzipBombExceedingMaxPayloadBytesIsRejectedAsTooLarge() {
        val oversized = gzip(ByteArray(limit + 1024))
        assertTrue("compressed fixture should be much smaller than limit", oversized.size < limit)
        val response = HttpUrlConnectionHubTransport().readResponse(
            connection(
                headers = mapOf("Content-Encoding" to "gzip"),
                bodyBytes = oversized,
            ),
        )
        assertNull(response.body)
    }

    @Test fun retryAfterHeaderOn503IsParsedAndPropagated() {
        val response = HttpUrlConnectionHubTransport().readResponse(
            connection(
                code = 503,
                headers = mapOf("Retry-After" to "60"),
            ),
        )
        assertEquals(503, response.code)
        assertEquals(60L, response.retryAfterSeconds)

        val client = HubSubscriptionClient(
            endpoint = "https://fixture.invalid",
            identity = HubClientIdentity("kantv", "test", "fixture"),
            transport = object : HubHttpTransport {
                override fun get(uri: String, ifNoneMatch: String?) = response
            },
        )
        assertEquals(
            HubFetchOutcome.Failed(HubSubscriptionStatus.http(503), retryAfterSeconds = 60L),
            client.fetch(),
        )
        assertFalse(HttpUrlConnectionHubTransport.isGzipEncoded("identity"))
        assertTrue(HttpUrlConnectionHubTransport.isGzipEncoded("GZIP"))
        assertNull(HttpUrlConnectionHubTransport.parseRetryAfterSeconds("-5"))
    }
}
