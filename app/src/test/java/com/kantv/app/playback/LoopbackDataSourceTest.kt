package com.kantv.app.playback

import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopbackDataSourceTest {
    @Test
    fun bypassesSystemProxyOnlyForNumericLoopbackHttp() {
        assertTrue(LoopbackDataSource.shouldBypassSystemProxy("http://127.0.0.1:8312/playlist.m3u8"))
        assertTrue(LoopbackDataSource.shouldBypassSystemProxy("http://127.0.0.1:8312/segment/41"))

        listOf(
            "http://127.0.0.1/playlist.m3u8",
            "http://user@127.0.0.1:8312/playlist.m3u8",
            "http://127.0.0.1:8312/stream.ts",
            "https://127.0.0.1/playlist.m3u8",
            "http://localhost/playlist.m3u8",
            "http://[::1]/playlist.m3u8",
            "http://192.168.1.10/playlist.m3u8",
            "https://media.example/live.m3u8",
        ).forEach { uri ->
            assertFalse(uri, LoopbackDataSource.shouldBypassSystemProxy(uri))
        }
    }
}

class LoopbackHttpReaderTest {
    private class Response(
        private val status: Int,
        private val bytes: ByteArray,
    ) : java.net.HttpURLConnection(java.net.URL("http://127.0.0.1:1234/test")) {
        var disconnected = false
        override fun disconnect() { disconnected = true }
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getResponseMessage() = "fixture"
        override fun getContentLengthLong() = bytes.size.toLong()
        override fun getInputStream() = bytes.inputStream()
        override fun getErrorStream() = bytes.inputStream()
        override fun getHeaderFields() = emptyMap<String, List<String>>()
    }

    private fun spec(position: Long, length: Long = -1L): DataSpec {
        val spec = withoutAndroidConstructor(DataSpec::class.java)
        spec.field("httpRequestHeaders").set(spec, emptyMap<String, String>())
        spec.field("httpMethod").setInt(spec, DataSpec.HTTP_METHOD_GET)
        spec.field("position").setLong(spec, position)
        spec.field("length").setLong(spec, length)
        return spec
    }

    @Test fun responseStatusSurvivesCleanupAndTheConnectionIsDisconnected() {
        val http = Response(503, byteArrayOf(1))
        val reader = NoProxyHttpDataSource { http }
        val failure = assertThrows(HttpDataSource.InvalidResponseCodeException::class.java) {
            reader.open(spec(0))
        }
        assertEquals(503, failure.responseCode)
        assertTrue(http.disconnected)
        reader.close()
    }

    @Test fun retrySkipsOnlyForFullResponsesAndWaitsLongerThanTheProxy() {
        for (code in listOf(200, 206)) {
            val bytes = if (code == 200) byteArrayOf(1, 2, 3, 4) else byteArrayOf(3, 4)
            val http = Response(code, bytes)
            val reader = NoProxyHttpDataSource { http }
            assertEquals(2L, reader.open(spec(2)))
            assertTrue(http.readTimeout > 35_000)
            assertEquals("bytes=2-", http.getRequestProperty("Range"))
            val buffer = ByteArray(4)
            assertEquals(2, reader.read(buffer, 0, 4))
            assertArrayEquals(byteArrayOf(3, 4), buffer.copyOf(2))
            assertEquals(-1, reader.read(buffer, 0, 1))
            reader.close()
            assertTrue(http.disconnected)
        }
    }

    @Test fun fullResponseCannotReadPastRequestedLength() {
        val reader = NoProxyHttpDataSource { Response(200, byteArrayOf(1, 2, 3, 4)) }
        assertEquals(1L, reader.open(spec(1, 1)))
        val buffer = ByteArray(4)
        assertEquals(1, reader.read(buffer, 0, 4))
        assertEquals(2, buffer[0].toInt())
        assertEquals(-1, reader.read(buffer, 0, 4))
        reader.close()
    }

    @Test fun shortResponseDisconnectsWhenTheOffsetCannotBeReached() {
        val http = Response(200, byteArrayOf(1))
        val reader = NoProxyHttpDataSource { http }
        assertThrows(HttpDataSource.HttpDataSourceException::class.java) { reader.open(spec(2)) }
        assertTrue(http.disconnected)
    }
}
