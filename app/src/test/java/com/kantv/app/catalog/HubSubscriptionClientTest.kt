package com.kantv.app.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URI

class HubSubscriptionClientTest {
    private val limit = HttpUrlConnectionHubTransport.MAX_PAYLOAD_BYTES

    private fun withoutLength(bytes: Int): HubHttpResponse {
        val connection = object : HttpURLConnection(URI("https://fixture.invalid").toURL()) {
            override fun getResponseCode() = 200
            override fun getContentType() = "application/json"
            override fun getHeaderField(name: String?) = null
            override fun getInputStream() = ByteArray(bytes).inputStream()
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
        }
        return HttpUrlConnectionHubTransport().readResponse(connection)
    }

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
}
