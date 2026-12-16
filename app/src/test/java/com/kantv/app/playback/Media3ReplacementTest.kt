package com.kantv.app.playback

import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class Media3ReplacementTest {
    private class Prepared(val generation: Long) : RuntimeException()

    @Test
    fun everyExplicitHlsOpenIsDirectAndHasADistinctOwner() {
        val engine = withoutAndroidConstructor(Media3PlaybackEngine::class.java)
        val gate = RenderedFirstFrameSessionGate()
        gate.begin(7, 0)
        engine.field("activeSessionId").setLong(engine, 7)
        engine.field("firstFrameSessionGate").set(engine, gate)
        engine.field("nativeLoadTracker").set(engine, NativeMediaLoadTracker())
        engine.field("loadErrorPolicy").set(engine, StartupLoadErrorPolicy())
        val deliveries = mutableListOf<PlaybackTechnicalUpdate.StreamDeliverySelected>()
        // Intercept the actual open at the runtime change, before Android constructs a player.
        engine.setEventListener { event ->
            when (val update = (event as? PlaybackEvent.Technical)?.update) {
                is PlaybackTechnicalUpdate.StreamDeliverySelected -> deliveries += update
                is PlaybackTechnicalUpdate.RuntimeGeneration -> throw Prepared(update.generation)
                else -> Unit
            }
        }
        val direct = PlaybackRequest("one", "https://example.invalid/live.m3u8?version=1")
        val expected = PlaybackTechnicalUpdate.StreamDeliverySelected(
            StreamDeliveryStrategy.DIRECT, StreamDeliveryReason.DEFAULT,
        )
        var previous = 0L
        for (request in listOf(direct, direct.copy(uri = "https://example.invalid/live", mimeType = "application/x-mpegURL"))) {
            assertTrue(request.isHls())
            engine.field("activeRequest").set(engine, request)
            val generation = assertThrows(Prepared::class.java) { engine.reopen(7) }.generation
            assertEquals(expected, deliveries.single())
            deliveries.clear()
            assertSame(request, engine.field("activeRequest").get(engine))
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
    fun oneDirectPrepareNoProxyAndStandardAudioOutputAreWiredIntoThePlayer() {
        val source = File("src/main/java/com/kantv/app/playback/Media3PlaybackEngine.kt").readText()
        val open = source.substringAfter("private fun open(").substringBefore("private fun clearKeySessionManager")
        assertEquals(1, open.split("player.prepare()").size - 1)
        assertTrue(open.contains("HlsMediaSource.Factory(dataSourceFactory)"))
        assertTrue(open.contains(".setUri(request.uri)"))
        assertEquals(3, source.split(".setLoadErrorHandlingPolicy(loadErrorPolicy)").size - 1)
        assertFalse(source.contains("HlsPrefetchProxy"))
        assertFalse(source.contains("cachedHlsPlaybackRequest"))
        assertTrue(source.contains("AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED"))
        assertFalse(source.contains("AUDIO_OFFLOAD_MODE_ENABLED"))
        assertTrue(source.contains("AudioOnlyExtensionRenderersFactory("))
        assertTrue(source.contains("EXTENSION_RENDERER_MODE_ON"))
        val profile = BufferProfile.UPSTREAM_BASELINE
        assertEquals(25_000, profile.minBufferMs)
        assertEquals(45_000, profile.maxBufferMs)
        assertEquals(1_000, profile.playbackBufferMs)
        assertEquals(3_000, profile.rebufferMs)
    }

    @Test
    fun hlsDetectsAccessUnitsWithoutOptingIntoNonIdrKeyframes() {
        val source = File("src/main/java/com/kantv/app/playback/Media3PlaybackEngine.kt").readText()
        assertTrue(source.contains("DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS"))
        assertFalse(source.contains("FLAG_ALLOW_NON_IDR_KEYFRAMES"))
        assertTrue(source.contains("setExtractorFactory(DefaultHlsExtractorFactory(tsFlags, true))"))
    }

    @Test
    fun playerResetNeverKeepsThePreviousChannelsPicture() {
        val source = File("src/main/java/com/kantv/app/MainActivity.kt").readText()
        val settings = source.lineSequence().filter { "setKeepContentOnPlayerReset(" in it }.toList()
        assertTrue(settings.isNotEmpty())
        assertTrue(settings.all { it.trim().endsWith("setKeepContentOnPlayerReset(false)") })
    }

    @Test
    fun seekToLiveKeepsTheItemAndSelectionChangeSilencesItWithoutStopping() {
        val engine = withoutAndroidConstructor(Media3PlaybackEngine::class.java)
        val policy = StartupLoadErrorPolicy().apply {
            hasBackupSource = true
            renderedFirstFrame = true
        }
        engine.field("loadErrorPolicy").set(engine, policy)
        val calls = mutableListOf<String>()
        val player = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(ExoPlayer::class.java),
        ) { _, method, args ->
            if (method.name == "seekToDefaultPosition") {
                assertEquals(0, policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA))
            }
            calls += method.name + args.orEmpty().joinToString()
            null
        }
        engine.field("player").set(engine, player)
        engine.field("activeSessionId").setLong(engine, 7)
        engine.field("playbackRequested").setBoolean(engine, true)
        engine.recoverToLive(6)
        assertTrue(calls.isEmpty())
        assertTrue(policy.renderedFirstFrame)
        engine.recoverToLive(7)
        assertFalse(policy.renderedFirstFrame)
        assertEquals(0, policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MANIFEST))
        assertEquals(listOf("seekToDefaultPosition", "prepare", "setPlayWhenReadytrue"), calls)
        calls.clear()
        engine.field("nativeLoadTracker").set(engine, NativeMediaLoadTracker())
        engine.field("firstFrameSessionGate").set(engine, RenderedFirstFrameSessionGate())
        engine.stopForSelectionChange()
        assertEquals(listOf("setPlayWhenReadyfalse"), calls.filterNot { it == "getCurrentMediaItem" })
        assertEquals(0L, engine.field("activeSessionId").getLong(engine))
    }

    @Test
    fun retriesFailFastOnlyBeforeFirstFrameWithAnotherCandidate() {
        val policy = StartupLoadErrorPolicy()
        val failure = LoadErrorHandlingPolicy.LoadErrorInfo(
            withoutAndroidConstructor(LoadEventInfo::class.java),
            withoutAndroidConstructor(MediaLoadData::class.java),
            IOException("network"), 2,
        )
        for (hasBackup in listOf(true, false)) {
            policy.hasBackupSource = hasBackup
            for (rendered in listOf(false, true)) {
                policy.renderedFirstFrame = rendered
                val fast = hasBackup && !rendered
                for (type in listOf(C.DATA_TYPE_MANIFEST, C.DATA_TYPE_MEDIA, C.DATA_TYPE_MEDIA_PROGRESSIVE_LIVE)) {
                    assertEquals(if (fast) 0 else 3, policy.getMinimumLoadableRetryCount(type))
                }
                assertEquals(if (fast) C.TIME_UNSET else 1_000L, policy.getRetryDelayMsFor(failure))
            }
        }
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
        assertEquals(3_500, factory.field("connectTimeoutMs").getInt(factory))
        assertEquals(5_000, factory.field("readTimeoutMs").getInt(factory))
        assertTrue(factory.field("allowCrossProtocolRedirects").getBoolean(factory))
        repeat(8) { cache.forHeaders(mapOf("X-Test" to (it + 1).toString())) }
        val replacement = cache.forHeaders(first)
        assertNotSame(factory, replacement)
        cache.clear()
        assertNotSame(replacement, cache.forHeaders(first))
    }
}
