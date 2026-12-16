package com.kantv.app.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class HlsSessionIsolationTest {
    private val token = "12345678-1234-4567-8123-123456789abc"

    @Test
    fun abortDuringStartCannotBeLostWhenCancellationCallbackReturnsFalse() {
        HlsPrefetchProxy().use { proxy ->
            val entered = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val result = AtomicReference<HlsPrefetchProxy.StartResult>()
            val startup = Thread {
                // An invalid scheme is a fail-safe against any network access if cancellation regresses.
                result.set(proxy.start("invalid://example.invalid/live", emptyMap()) {
                    entered.countDown()
                    resume.await(2, TimeUnit.SECONDS)
                    false
                })
            }
            startup.start()
            try {
                assertTrue(entered.await(1, TimeUnit.SECONDS))
                proxy.abortPendingSession()
            } finally {
                resume.countDown()
                startup.join(3_000)
            }
            assertFalse(startup.isAlive)
            assertEquals(HlsPrefetchProxy.StartResult.Fallback(HlsPrefetchProxy.Reason.NETWORK), result.get())
            assertEquals(PrefetchStartupPolicy.StartupOutcome.CANCELLED, proxy.status().startupOutcome)
            assertFalse(proxy.canReuse(emptyMap()))
        }
    }

    @Test
    fun concurrentAbortsInvalidateEveryGenerationAndRejectOldStreamWriters() {
        HlsPrefetchProxy().use { proxy ->
            val epoch = proxy.field("generationCounter").get(proxy) as AtomicLong
            val workers = List(4) { Thread { repeat(50) { proxy.abortPendingSession() } }.apply { start() } }
            workers.forEach { it.join() }
            assertEquals(200L, epoch.get())
            load(proxy)
            val wait = proxy.javaClass.getDeclaredMethod(
                "waitForSegment", Long::class.javaPrimitiveType, Long::class.javaPrimitiveType, Socket::class.java,
            ).apply { isAccessible = true }
            Socket().use { old ->
                Socket().use { current ->
                    proxy.field("activeStreamSocket").set(proxy, current)
                    assertNull(wait.invoke(proxy, 0L, 0L, old))
                    assertNull(wait.invoke(proxy, 0L, epoch.get(), old))
                    assertNull(proxy.field("activeStreamSequence").get(proxy))
                    assertTrue(wait.invoke(proxy, 0L, epoch.get(), current) is ByteArray)
                    assertEquals(0L, proxy.field("activeStreamSequence").get(proxy))
                    proxy.abortPendingSession()
                    assertTrue(current.isClosed)
                    assertNull(proxy.field("activeStreamSequence").get(proxy))
                }
            }
        }
    }

    @Test
    fun onlyRunningSessionsWithMatchingHeadersCanBeReused() {
        HlsPrefetchProxy().use { proxy ->
            load(proxy)
            assertTrue(proxy.canReuse(emptyMap()))
            assertFalse(proxy.canReuse(mapOf("X-Test" to "new")))
            proxy.abortPendingSession()
            assertFalse(proxy.canReuse(emptyMap()))
        }
    }

    private fun load(proxy: HlsPrefetchProxy, duration: String = "6") {
        proxy.loadReadyPlaylist("#EXTM3U\n#EXT-X-TARGETDURATION:$duration\n#EXT-X-INDEPENDENT-SEGMENTS\n#EXTINF:6,\na.ts")
    }

    private class MemorySocket(request: String) : Socket() {
        private val input = request.byteInputStream()
        val response = ByteArrayOutputStream()
        override fun getLocalPort() = 1234
        override fun setSoTimeout(timeout: Int) = Unit
        override fun getInputStream() = input
        override fun getOutputStream() = response
    }

    private fun HlsPrefetchProxy.request(target: String, method: String = "GET", headers: String = ""): String {
        val client = MemorySocket("$method $target HTTP/1.1\r\nHost: localhost\r\n$headers\r\n")
        val handle = javaClass.getDeclaredMethod("handle", Socket::class.java, Long::class.javaPrimitiveType)
        handle.isAccessible = true
        handle.invoke(this, client, 0L)
        return client.response.toString("US-ASCII")
    }

    @Test
    fun onlyTheCurrentPathTokenCanReadThePlaylistAndSegments() {
        HlsPrefetchProxy().use { proxy ->
            load(proxy)
            val playlist = proxy.request("/$token/playlist.m3u8")
            assertTrue(playlist.startsWith("HTTP/1.1 200"))
            assertTrue(playlist.contains("/$token/segment/0"))
            assertTrue(proxy.request("/$token/segment/0").startsWith("HTTP/1.1 200"))
            for (name in listOf("playlist.m3u8", "segment/0", "stream.ts")) {
                assertTrue(proxy.request("/$name").startsWith("HTTP/1.1 404"))
                assertTrue(proxy.request("/stale/$name").startsWith("HTTP/1.1 404"))
            }
            for (name in listOf("playlist.m3u8", "segment/0")) {
                assertTrue(LoopbackDataSource.shouldBypassSystemProxy("http://127.0.0.1:1234/$token/$name"))
                assertFalse(LoopbackDataSource.shouldBypassSystemProxy("http://example.invalid:1234/$token/$name"))
            }
        }
    }

    @Test
    fun bracketedIpv6AbsoluteFormRequiresLoopbackAndTheRightPort() {
        HlsPrefetchProxy().use { proxy ->
            load(proxy)
            assertTrue(proxy.request("http://[::1]:1234/$token/playlist.m3u8").startsWith("HTTP/1.1 200"))
            assertTrue(proxy.request("http://[::1]:4321/$token/playlist.m3u8").startsWith("HTTP/1.1 404"))
            assertTrue(proxy.request("http://[::2]:1234/$token/playlist.m3u8").startsWith("HTTP/1.1 404"))
        }
    }

    @Test
    fun rejectsOtherMethodsAndOversizedRequestHeadersBeforePublishing() {
        HlsPrefetchProxy().use { proxy ->
            load(proxy)
            val target = "/$token/playlist.m3u8"
            assertTrue(proxy.request(target, "POST").startsWith("HTTP/1.1 405"))
            assertTrue(proxy.request(target, "HEAD").startsWith("HTTP/1.1 405"))
            assertTrue(proxy.request(target, headers = "X: " + "a".repeat(8192) + "\r\n").startsWith("HTTP/1.1 400"))
            val headers = ("X: " + "a".repeat(6000) + "\r\n").repeat(3)
            assertTrue(proxy.request(target, headers = headers).startsWith("HTTP/1.1 431"))
            assertTrue(proxy.request(target, headers = "X: a\r\n".repeat(65)).startsWith("HTTP/1.1 431"))
            assertNull(proxy.field("publishedEndSequence").get(proxy))
        }
    }

    @Test
    fun nonFiniteAndExtremeTargetsNeverCreateAnUnboundedPollInterval() {
        for ((target, expected) in mapOf("Infinity" to 6, "NaN" to 6, "-1" to 1, "1e300" to 60, "9" to 9)) {
            HlsPrefetchProxy().use { proxy ->
                load(proxy, target)
                assertTrue(proxy.render().contains("#EXT-X-TARGETDURATION:$expected\n"))
            }
        }
    }
}
