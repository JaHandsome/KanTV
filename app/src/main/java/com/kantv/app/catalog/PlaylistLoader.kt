package com.kantv.app.catalog

import com.kantv.app.util.openableHttpUrl
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.util.zip.GZIPInputStream

/** Errors which can safely be persisted as refresh state without retaining a URL or exception text. */
sealed class PlaylistLoadException : IOException() {
    data class HttpStatus(val status: Int) : PlaylistLoadException()
    data object TooLarge : PlaylistLoadException()
}

class PlaylistLoader {
    fun fromUrl(url: String): String {
        val target = openableHttpUrl(url) ?: throw MalformedURLException("invalid url")
        val connection = (target.openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 15_000
            instanceFollowRedirects = false
            setRequestProperty("Accept", "audio/x-mpegurl, application/x-mpegurl, text/plain, */*")
            // 公开清单常带 gzip；解压后的体积仍受 MAX_BYTES 上限约束。
            setRequestProperty("Accept-Encoding", "gzip")
        }
        return try {
            readResponse(connection)
        } finally {
            connection.disconnect()
        }
    }

    internal fun readResponse(connection: HttpURLConnection): String {
        val status = connection.responseCode
        if (status !in 200..299) throw PlaylistLoadException.HttpStatus(status)
        val length = connection.getHeaderField("Content-Length")?.trim()?.toLongOrNull()
        if (length != null && length > MAX_BYTES) throw PlaylistLoadException.TooLarge
        val gzip = HttpUrlConnectionHubTransport.isGzipEncoded(connection.getHeaderField("Content-Encoding"))
        return BoundedInputStream(connection.inputStream, MAX_BYTES).use { wire ->
            if (gzip) {
                BoundedInputStream(GZIPInputStream(wire), MAX_BYTES).use { it.readBytes() }
            } else {
                wire.readBytes()
            }
        }.toString(Charsets.UTF_8)
    }

    private class BoundedInputStream(input: InputStream, private var remaining: Int) : FilterInputStream(input) {
        override fun available(): Int = minOf(super.available(), remaining)

        override fun read(): Int {
            val value = super.read()
            if (value >= 0 && --remaining < 0) throw PlaylistLoadException.TooLarge
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val count = super.read(buffer, offset, minOf(length, remaining + 1))
            if (count > remaining) throw PlaylistLoadException.TooLarge
            if (count > 0) remaining -= count
            return count
        }
    }

    private companion object {
        const val MAX_BYTES = 5 * 1024 * 1024
    }
}
