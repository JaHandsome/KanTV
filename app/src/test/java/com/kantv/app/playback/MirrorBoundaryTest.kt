package com.kantv.app.playback

import java.nio.ByteBuffer
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorBoundaryTest {
    private val video = MseMirrorServer.MirrorTrack.VIDEO
    private fun int(value: Int) = ByteBuffer.allocate(4).putInt(value).array()
    private fun long(value: Long) = ByteBuffer.allocate(8).putLong(value).array()

    private fun box(type: String, payload: ByteArray, extended: Boolean = false): ByteArray {
        val typeBytes = type.toByteArray()
        return if (extended) int(1) + typeBytes + long(payload.size + 16L) + payload
        else int(payload.size + 8) + typeBytes + payload
    }

    private fun init(track: Int) = box("moov", box("trak",
        box("tkhd", int(1 shl 24) + ByteArray(16) + int(track), extended = true),
    ))

    private fun fragment(track: Int, flags: Int) = box("moof", box("traf",
        box("tfhd", int(flags) + int(track), extended = true), extended = true,
    ), extended = true)

    @Test
    fun cmafTrackIdDoesNotDependOnBaseDataOffset() {
        MseMirrorServer().use { server ->
            server.offerInit(video, init(3))
            for (flags in listOf(0, 0x020000)) {
                assertFalse(server.offerFragment(video, fragment(20, flags)))
                assertTrue(server.offerFragment(video, fragment(3, flags)))
            }
            assertEquals(2L, server.diagnosticsSnapshot().rejectedVideoFragments)
        }
    }

    @Test
    fun truncatedV1AndOverflowSizesCannotAbortNextOfferOrReadSibling() {
        fun line(kind: String, bytes: ByteArray) =
            "V|$kind|${bytes.size}|${Base64.getEncoder().encodeToString(bytes)}"
        MseMirrorServer().use { server ->
            val truncated = box("tkhd", int(1 shl 24) + ByteArray(16))
            server.offerInit(video, truncated)
            server.offerInit(video, truncated + box("free", ByteArray(0)))
            assertTrue(server.offerFragment(video, fragment(3, 0)))
            for (size in listOf(-1L, Long.MAX_VALUE, 0x1_0000_0010L, 12L)) {
                val bogus = int(1) + "moov".toByteArray() + long(size)
                val badFragment = box("moof", int(1) + "traf".toByteArray() + long(size))
                val batch = listOf(
                    line("I", bogus), line("F", badFragment), line("I", init(7)), line("F", fragment(7, 0)),
                )
                assertEquals(4, server.offer(batch.joinToString("\n")))
                assertTrue(server.ready)
                assertFalse(server.offerFragment(video, fragment(8, 0)))
            }
        }
    }

    @Test
    fun headerBudgetCoversAllLinesAndStopsBeforeBody() {
        MseMirrorServer().use { server ->
            val input = "GET / HTTP/1.1\r\nHost: local\r\n\r\nbody".byteInputStream()
            assertEquals(listOf("GET / HTTP/1.1", "Host: local"), server.readRequestHeader(input))
            assertEquals('b'.code, input.read())
            val longLine = "a".repeat(100_000).byteInputStream()
            assertNull(server.readRequestHeader(longLine))
            assertEquals(100_000 - 16 * 1024, longLine.available())
            assertNull(server.readRequestHeader((("a".repeat(1000) + "\n").repeat(17) + "\n").byteInputStream()))
            assertNull(server.readRequestHeader("GET / HTTP/1.1\r\n".byteInputStream()))
        }
    }

    @Test
    fun monotonicArrivalAndResumeGiveWatchdogAFreshWindow() {
        var now = 1_000L
        MseMirrorServer(elapsedMs = { now }).use { server ->
            server.noteFragmentArrived()
            now += 90_000L
            assertEquals(1_000L, server.lastFragmentArrivedAtMs)
            val policy = MirrorRecoveryPolicy()
            val resumed = now
            fun decide() = policy.decide(server.lastFragmentArrivedAtMs, resumed, now)
            assertEquals(MirrorRecoveryPolicy.Decision.NONE, decide())
            now += 29_999L
            assertEquals(MirrorRecoveryPolicy.Decision.NONE, decide())
            now++
            assertEquals(MirrorRecoveryPolicy.Decision.RECOVER, decide())
        }
    }

    @Test
    fun expiredOrReplacedCaptureCannotFinishNewProbe() {
        assertFalse(acceptsVisualCapture(1, 1, 1, 1, inFlight = false))
        assertFalse(acceptsVisualCapture(1, 1, 1, 2, inFlight = true))
        assertFalse(acceptsVisualCapture(1, 2, 2, 2, inFlight = true))
        assertTrue(acceptsVisualCapture(2, 2, 2, 2, inFlight = true))
    }
}
