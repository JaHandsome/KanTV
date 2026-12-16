package com.kantv.app.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.MalformedURLException
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Random
import java.util.zip.GZIPOutputStream

class PlaylistResponseTest {
    private val limit = 5 * 1024 * 1024

    private fun read(length: Long? = null, encoding: String? = null, body: () -> InputStream): String {
        val connection = object : HttpURLConnection(URI("https://fixture.invalid").toURL()) {
            override fun getResponseCode() = 200
            override fun getHeaderField(name: String?) = when (name) {
                "Content-Length" -> length?.toString()
                "Content-Encoding" -> encoding
                else -> null
            }
            override fun getInputStream() = body()
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
        }
        return PlaylistLoader().readResponse(connection)
    }

    private fun gzip(bytes: ByteArray) = ByteArrayOutputStream().also { output ->
        GZIPOutputStream(output).use { it.write(bytes) }
    }.toByteArray()

    @Test fun declaredOversizeNeverOpensTheBody() {
        assertThrows(PlaylistLoadException.TooLarge::class.java) {
            read(Long.MAX_VALUE, "gzip") { error("unexpected read") }
        }
    }

    @Test fun gzipMatchesWholeTokensIgnoringWhitespaceAndCase() {
        val text = "#EXTM3U\n"
        assertEquals(text, read(encoding = "identity, GZip ") { gzip(text.toByteArray()).inputStream() })
        assertEquals(text, read(encoding = "x-gzip") { text.byteInputStream() })
    }

    @Test fun compressedWireLimitAppliesEvenWhenTheExpandedBodyFits() {
        val bytes = gzip(ByteArray(limit).also { Random(1).nextBytes(it) })
        assertThrows(PlaylistLoadException.TooLarge::class.java) {
            read(encoding = "gzip") { bytes.inputStream() }
        }
    }

    @Test fun expandedAndPlainBodiesAreBoundedEvenWithIncorrectLength() {
        val bytes = ByteArray(limit + 1)
        assertEquals(limit, read { bytes.inputStream(0, limit) }.length)
        assertThrows(PlaylistLoadException.TooLarge::class.java) { read(1) { bytes.inputStream() } }
        assertThrows(PlaylistLoadException.TooLarge::class.java) {
            read(1, "gzip") { gzip(bytes).inputStream() }
        }
    }
}

class PlaylistLoaderTest {
    @Test fun readsAnHttpPlaylist() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val thread = Thread {
                server.accept().use { socket ->
                    readUntilHeaders(socket)
                    val body = "#EXTM3U\n"
                    val response = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                    socket.getOutputStream().write(response.toByteArray(Charsets.ISO_8859_1))
                    socket.getOutputStream().flush()
                }
            }
            thread.start()
            try {
                val text = PlaylistLoader().fromUrl("http://127.0.0.1:${server.localPort}/list.m3u")
                assertEquals("#EXTM3U\n", text)
            } finally {
                thread.join(5_000)
            }
        }
    }

    @Test fun controlCharactersAndLocalSchemesNeverOpenAConnection() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 300
            val hostile = "http://127.0.0.1:${server.localPort}/list.m3u?x=1\nX-Injected: yes"
            assertThrows(MalformedURLException::class.java) { PlaylistLoader().fromUrl(hostile) }
            assertThrows(MalformedURLException::class.java) { PlaylistLoader().fromUrl("file:///etc/passwd") }
            assertThrows(MalformedURLException::class.java) { PlaylistLoader().fromUrl("javascript:alert(1)") }
            assertThrows(SocketTimeoutException::class.java) { server.accept() }
        }
        assertEquals(
            PlaylistRefreshStatus.URL_INVALID,
            PlaylistRefreshStatus.from(MalformedURLException("invalid url")),
        )
    }

    private fun readUntilHeaders(socket: java.net.Socket) {
        val input = socket.getInputStream()
        var matched = 0
        while (matched < 4) {
            val value = input.read()
            if (value < 0) break
            val expected = if (matched % 2 == 0) '\r'.code else '\n'.code
            matched = if (value == expected) matched + 1 else 0
        }
    }
}
