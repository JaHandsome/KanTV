package com.kantv.app.playback

import android.net.FixtureUri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.kantv.app.playback.HlsRangePolicy.Mode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URL
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Real loopback HTTP on both paths. The JVM primary adapts the stream to Media3 without Android. */
@OptIn(UnstableApi::class)
class HlsRangeHttpServerTest {
    private enum class Reply {
        STRONG, DATE_ONLY, IGNORE, FORBIDDEN, UNSATISFIABLE, BAD_RANGE, SHORT, CHANGED, LATE, SLIDING,
    }

    @Test fun exactOverlapWithStrongValidator() = exercise(Reply.STRONG)
    @Test fun exactOverlapWithLastModifiedAlone() = exercise(Reply.DATE_ONLY)
    @Test fun ignoredRangeKeepsFullGet() = exercise(Reply.IGNORE)
    @Test fun forbiddenRangeKeepsFullGet() = exercise(Reply.FORBIDDEN)
    @Test fun unsatisfiableRangeKeepsFullGet() = exercise(Reply.UNSATISFIABLE)
    @Test fun fakeContentRangeKeepsFullGet() = exercise(Reply.BAD_RANGE)
    @Test fun truncatedBodyKeepsFullGet() = exercise(Reply.SHORT)
    @Test fun changedEntityKeepsFullGet() = exercise(Reply.CHANGED)
    @Test fun mainWinsAndCancelsLateRange() = exercise(Reply.LATE)
    @Test fun closeInterruptsPendingRange() = exercise(Reply.LATE, closeEarly = true)
    @Test fun validatedRangeTakesOverAfterMainPassesMidpoint() = exercise(Reply.SLIDING)

    private fun exercise(reply: Reply, closeEarly: Boolean = false) {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val pool = Executors.newFixedThreadPool(2)
            val release = CountDownLatch(1)
            val received = CompletableFuture<Map<String, String>>()
            val requests = List(2) {
                pool.submit {
                    server.accept().use { socket ->
                        val headers = socket.requestHeaders()
                        val range = "range" in headers
                        if (range) {
                            received.complete(headers)
                            if (reply == Reply.LATE || reply == Reply.SLIDING) {
                                check(release.await(5, TimeUnit.SECONDS))
                            }
                        }
                        try {
                            respond(socket.getOutputStream(), reply, range)
                        } catch (failure: SocketException) {
                            // Either connection may be discarded once the client has all needed bytes.
                            if (range && reply != Reply.LATE && reply != Reply.BAD_RANGE && reply != Reply.CHANGED) {
                                throw failure
                            }
                        }
                    }
                }
            }
            val uri = "http://127.0.0.1:${server.localPort}/live.ts"
            val main = URL(uri).openConnection() as HttpURLConnection
            val worker = HlsRangeWorker()
            try {
                main.connectTimeout = 3_000
                main.readTimeout = 5_000
                assertEquals(200, main.responseCode)
                val fields: Map<String?, List<String>> = main.headerFields
                val headers = fields.mapNotNull { (key, values) -> key?.let { it to values } }.toMap()
                val primary = PrimaryGet(main.inputStream, headers, main.url.toString())
                var now = 100L
                val session = PlaybackHttpSession(emptyMap(), worker, { _, _ -> primary }, { now })
                val source = session.probe(uri)
                try {
                    source.open(DataSpec.Builder().setUri(FixtureUri.of(uri)).build())
                    val task = checkNotNull(source.secondary())
                    val request = received.get(3, TimeUnit.SECONDS)
                    assertEquals("bytes=$MID-${SIZE - 1}", request["range"])
                    assertEquals(if (reply == Reply.DATE_ONLY) DATE else TAG, request["if-range"])
                    if (closeEarly) {
                        source.close()
                        assertTrue(task.job.isCancelled)
                    } else {
                        val cut = SIZE * 3 / 5
                        val prefix = when (reply) {
                            Reply.SLIDING, Reply.LATE -> source.readPrefix(cut)
                            else -> byteArrayOf()
                        }
                        assertFalse(task.job.isCancelled)
                        if (reply != Reply.LATE) {
                            release.countDown()
                            task.job.get(3, TimeUnit.SECONDS)
                        }
                        now += 3_000
                        assertArrayEquals(segmentBytes, prefix + source.readRemaining())
                        val mainBytes = when (reply) {
                            Reply.STRONG, Reply.DATE_ONLY -> MID
                            Reply.SLIDING -> cut
                            else -> SIZE
                        }
                        assertEquals(mainBytes, primary.delivered)
                        if (mainBytes < SIZE) {
                            assertEquals(0L, primary.closed.count)
                            assertEquals(Mode.PROBING, session.policy?.modeAt(now))
                        } else {
                            assertEquals(Mode.COOLDOWN, session.policy?.modeAt(now))
                        }
                        if (reply == Reply.LATE) assertTrue(task.job.isCancelled)
                    }
                } finally {
                    release.countDown()
                    source.close()
                    session.close()
                }
                requests.forEach { it.get(3, TimeUnit.SECONDS) }
            } finally {
                release.countDown()
                main.disconnect()
                worker.release()
                pool.shutdownNow()
            }
        }
    }

    private fun DataSource.readPrefix(size: Int): ByteArray {
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val count = read(bytes, offset, size - offset)
            assertTrue(count > 0)
            offset += count
        }
        return bytes
    }

    private fun Socket.requestHeaders(): Map<String, String> {
        soTimeout = 5_000
        val reader = getInputStream().bufferedReader(Charsets.ISO_8859_1)
        check(reader.readLine().startsWith("GET /live.ts HTTP/"))
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = checkNotNull(reader.readLine())
            if (line.isEmpty()) return headers
            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
        }
    }

    private fun respond(output: OutputStream, reply: Reply, range: Boolean) {
        val status = when {
            !range || reply == Reply.IGNORE -> "200 OK"
            reply == Reply.FORBIDDEN -> "403 Forbidden"
            reply == Reply.UNSATISFIABLE -> "416 Range Not Satisfiable"
            else -> "206 Partial Content"
        }
        val partial = status.startsWith("206")
        val offset = if (partial) MID else 0
        val size = when {
            range && !partial -> 0
            partial && reply == Reply.SHORT -> SIZE - MID - 1
            else -> SIZE - offset
        }
        // HTTP/1.0 close-delimits the short reply, so EOF tests the actual byte count.
        val head = buildString {
            append("HTTP/1.0 $status\r\n")
            if (!partial || reply != Reply.SHORT) append("Content-Length: $size\r\n")
            if (!range) append("Accept-Ranges: Bytes\r\n")
            if (partial) {
                val start = if (reply == Reply.BAD_RANGE) MID - 1 else MID
                append("Content-Range: bytes $start-${SIZE - 1}/$SIZE\r\n")
            }
            append("Last-Modified: $DATE\r\n")
            val tag = if (partial && reply == Reply.CHANGED) "\"v2\"" else TAG
            if (reply != Reply.DATE_ONLY) append("ETag: $tag\r\n")
            append("\r\n")
        }
        output.write(head.toByteArray(Charsets.ISO_8859_1))
        output.write(segmentBytes, offset, size)
        output.flush()
    }
}
