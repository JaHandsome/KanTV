package com.kantv.app.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException

class Media3ReplacementTest {
    private class Prepared(val generation: Long) : RuntimeException()

    @Test
    fun directPrefetchAndExtractorRetryHaveDistinctOwners() {
        val engine = withoutAndroidConstructor(Media3PlaybackEngine::class.java)
        val gate = RenderedFirstFrameSessionGate()
        gate.begin(7, 0)
        engine.field("activeSessionId").setLong(engine, 7)
        engine.field("firstFrameSessionGate").set(engine, gate)
        engine.field("nativeLoadTracker").set(engine, NativeMediaLoadTracker())
        // Intercept the actual prepare path at the runtime change, before Android constructs a player.
        engine.setEventListener { event ->
            val runtime = (event as? PlaybackEvent.Technical)?.update as? PlaybackTechnicalUpdate.RuntimeGeneration
            if (runtime != null) throw Prepared(runtime.generation)
        }
        val prepare = engine.javaClass.getDeclaredMethod("prepare", PlaybackRequest::class.java, Boolean::class.javaPrimitiveType)
        prepare.isAccessible = true
        val direct = PlaybackRequest("one", "https://example.invalid/live")
        val cached = cachedHlsPlaybackRequest(direct, "http://127.0.0.1:1234/test/playlist.m3u8")
        var previous = 0L
        for (request in listOf(direct, cached, direct)) {
            val thrown = assertThrows(InvocationTargetException::class.java) { prepare.invoke(engine, request, true) }
            val generation = (thrown.cause as Prepared).generation
            assertTrue(generation > previous)
            assertNull(gate.sessionFor("current"))
            gate.recordTimelinePeriod("stale", "7:$previous", generation)
            gate.recordTimelinePeriod("current", "7:$generation", generation)
            assertNull(gate.sessionFor("stale"))
            assertEquals(7L, gate.sessionFor("current"))
            assertNull(Media3EventOwnership.owningSessionId("7:$previous", "7:$generation", 7))
            previous = generation
        }
    }

    @Test
    fun unsupportedCodecOnOneChannelDoesNotDisableItsEntireHost() {
        val engine = withoutAndroidConstructor(Media3PlaybackEngine::class.java)
        val remembered = hashMapOf<String, HlsPrefetchProxy.Reason>()
        engine.field("prefetchUnsupportedHosts").set(engine, remembered)
        val remember = engine.javaClass.getDeclaredMethod(
            "rememberPrefetchUnsupported", String::class.java, HlsPrefetchProxy.Reason::class.java,
        ).apply { isAccessible = true }
        remember.invoke(engine, "example.invalid", HlsPrefetchProxy.Reason.UNSUPPORTED_CODEC)
        assertTrue(remembered.isEmpty())
        remember.invoke(engine, "example.invalid", HlsPrefetchProxy.Reason.MASTER_PLAYLIST)
        assertEquals(HlsPrefetchProxy.Reason.MASTER_PLAYLIST, remembered["example.invalid"])
    }

    @Test
    fun concurrentPictureProgressNeverMovesBackwardAndNewItemsStartFresh() {
        val signals = MediaProgressSignals()
        val writers = List(4) { lane ->
            Thread { repeat(1000) { signals.advancePts(4L * it + lane) } }.apply { start() }
        }
        writers.forEach { it.join() }
        assertFalse(signals.advancePts(3999))
        assertTrue(signals.advancePts(4000))
        signals.lastProgressSignalMs.set(1234)
        val next = MediaProgressSignals()
        assertEquals(0L, next.lastProgressSignalMs.get())
        assertTrue(next.advancePts(0))
    }

    @Test
    fun headerFactoriesAreReusedEvictedAndCleared() {
        val cache = RequestHttpFactoryCache()
        val first = mapOf("X-Test" to "0")
        val factory = cache.forHeaders(first)
        assertSame(factory, cache.forHeaders(first))
        repeat(8) { cache.forHeaders(mapOf("X-Test" to (it + 1).toString())) }
        val replacement = cache.forHeaders(first)
        assertNotSame(factory, replacement)
        cache.clear()
        assertNotSame(replacement, cache.forHeaders(first))
    }
}
