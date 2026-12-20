package com.kantv.app.playback

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.SinglePeriodTimeline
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
            val previousSignals = engine.field("progress").get(engine) as MediaProgressSignals?
            val generation = assertThrows(Prepared::class.java) { engine.reopen(7) }.generation
            assertEquals(generation, engine.field("openGeneration").getLong(engine))
            val current = engine.field("progress").get(engine) as MediaProgressSignals
            assertNotSame(previousSignals, current)
            previousSignals?.lastProgressSignalMs?.set(1234)
            assertEquals(0L, current.lastProgressSignalMs.get())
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
        assertTrue(open.contains("val dataSourceFactory = DefaultDataSource.Factory(appContext, httpFactory)"))
        assertTrue(open.contains("HlsDataSourceFactory { type ->"))
        assertTrue(open.contains("DefaultDataSource(appContext, session.factory(type).createDataSource())"))
        assertTrue(open.contains("HlsMediaSource.Factory(hlsFactory)"))
        assertTrue(open.contains(".setPlaylistParserFactory(RegisteringHlsParserFactory(session.segments))"))
        assertTrue(source.contains("if (observedGeneration != openGeneration || signals !== progress) return@post"))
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
        assertEquals(1_500, profile.playbackBufferMs)
        assertEquals(5_500, profile.rebufferMs)
        assertFalse(open.contains("setLiveTargetOffsetMs"))
        assertTrue(open.contains("liveConfiguration: MediaItem.LiveConfiguration? = null"))
        assertTrue(open.contains("liveConfiguration?.let(::setLiveConfiguration)"))
        assertEquals(1, open.split("setLiveConfiguration").size - 1)
    }

    @Test
    fun weakLiveTargetLeavesRoomInsideThePlaylistAndNeverShortensALongerHoldback() {
        assertNull(weakHlsLiveConfiguration(C.TIME_UNSET, 6_000))
        assertNull(weakHlsLiveConfiguration(19_999, 6_000))
        assertNull(weakHlsLiveConfiguration(40_000, C.TIME_UNSET))
        assertNull(weakHlsLiveConfiguration(40_000, 18_000))
        val small = checkNotNull(weakHlsLiveConfiguration(20_000, 6_000))
        assertEquals(10_000L, small.minOffsetMs)
        assertEquals(12_000L, small.targetOffsetMs)
        assertEquals(14_000L, small.maxOffsetMs)
        assertNull(weakHlsLiveConfiguration(20_000, 15_000))
        assertEquals(15_000L, weakHlsLiveConfiguration(25_000, 15_000)?.targetOffsetMs)
        val big = checkNotNull(weakHlsLiveConfiguration(90_000, 12_000))
        assertEquals(15_000L, big.targetOffsetMs)
        assertEquals(30_000L, big.maxOffsetMs)
        assertTrue(big.maxOffsetMs < BufferProfile.UPSTREAM_BASELINE.maxBufferMs)
    }

    @Test
    fun onlyWeakRetriesOfTheCurrentHlsLiveItemGetExtraHeadroom() {
        val engine = withoutAndroidConstructor(Media3PlaybackEngine::class.java)
        val worker = HlsRangeWorker()
        val http = PlaybackHttpSession(emptyMap(), worker, { _, _ -> error("unused") }, { 123L })
        try {
            val request = PlaybackRequest("one", "https://example.invalid/live.m3u8")
            engine.field("activeRequest").set(engine, request)
            engine.field("activeSessionId").setLong(engine, 7)
            engine.field("openGeneration").setLong(engine, 3)
            engine.field("httpSession").set(engine, http)
            val method = engine.javaClass.getDeclaredMethod("recoveryLiveConfiguration", PlaybackRequest::class.java)
                .apply { isAccessible = true }
            fun recovery(candidate: PlaybackRequest = request) =
                method.invoke(engine, candidate) as MediaItem.LiveConfiguration?

            // Startup, a healthy retry and switching away must not even read the timeline.
            assertNull(recovery())
            http.firstFrame(123)
            assertNull(recovery())
            engine.field("rebuffered").setBoolean(engine, true)
            assertNull(recovery(request.copy()))
            for (other in listOf(
                request.copy(hubRoute = "flv"),
                request.copy(mimeType = "application/dash+xml"),
                request.copy(drm = DrmRequest("unused", "{}")),
            )) {
                engine.field("activeRequest").set(engine, other)
                assertNull(recovery(other))
            }
            engine.field("activeRequest").set(engine, request)
            var owner = "7:2"
            var live = true
            val player = Proxy.newProxyInstance(
                javaClass.classLoader, arrayOf(ExoPlayer::class.java),
            ) { _, call, _ ->
                assertEquals("getCurrentTimeline", call.name)
                val item = MediaItem.Builder().setMediaId(owner).build()
                val config = MediaItem.LiveConfiguration.Builder().setTargetOffsetMs(6_000).build()
                SinglePeriodTimeline(
                    C.TIME_UNSET, C.TIME_UNSET, C.TIME_UNSET, C.TIME_UNSET,
                    45_000_000, 0, 39_000_000, true, live, false, null, item, if (live) config else null,
                )
            }
            engine.field("player").set(engine, player)
            assertNull(recovery())
            owner = "7:3"
            live = false
            assertNull(recovery())
            live = true
            assertEquals(15_000L, recovery()?.targetOffsetMs)
            engine.field("rebuffered").setBoolean(engine, false)
            http.probe()
            assertEquals(15_000L, recovery()?.targetOffsetMs)
        } finally {
            http.close()
            worker.release()
        }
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
    fun inPlaceRecoveryClearsRebufferEvidenceBeforeTheSeekOnlyForTheActiveSession() {
        val engine = withoutAndroidConstructor(Media3PlaybackEngine::class.java)
        engine.field("activeSessionId").setLong(engine, 7)
        engine.field("activeRequest").set(engine, PlaybackRequest("one", "https://example.invalid/live.m3u8"))
        engine.field("loadErrorPolicy").set(engine, StartupLoadErrorPolicy())
        engine.field("rebuffered").setBoolean(engine, true)
        val calls = mutableListOf<String>()
        val player = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(ExoPlayer::class.java),
        ) { _, method, _ ->
            assertFalse(engine.field("rebuffered").getBoolean(engine))
            calls += method.name
            null
        }
        engine.field("player").set(engine, player)
        engine.recoverToLive(6)
        assertTrue(engine.field("rebuffered").getBoolean(engine))
        engine.recoverToLive(7)
        assertEquals(listOf("seekToDefaultPosition", "prepare", "setPlayWhenReady"), calls)
        assertFalse(engine.field("rebuffered").getBoolean(engine))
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
        val worker = HlsRangeWorker()
        val old = PlaybackAttemptMetrics(7, 0, 12_000)
        old.onDroppedFrames(7, 0, 4)
        val attempts = mutableListOf<PlaybackAttemptMetrics>()
        engine.setEventListener { event ->
            val update = (event as PlaybackEvent.Technical).update as PlaybackTechnicalUpdate.AttemptStarted
            assertEquals(7L, event.sessionId)
            attempts += update.metrics
        }
        val http = PlaybackHttpSession(emptyMap(), worker, { _, _ -> error("unused") }, { 123L }, old)
        http.firstFrame(123)
        assertNull(old.rangeMode)
        engine.field("httpSession").set(engine, http)
        engine.field("activeRequest").set(engine, PlaybackRequest("one", TEST_TS, mimeType = "video/x-flv"))
        engine.recoverToLive(7)
        assertTrue(calls.isEmpty())
        assertTrue(http.policy != null)
        engine.field("activeRequest").set(engine, PlaybackRequest("one", "https://example.invalid/one.m3u8"))
        engine.recoverToLive(6)
        assertTrue(calls.isEmpty())
        assertTrue(policy.renderedFirstFrame)
        assertTrue(attempts.isEmpty())
        engine.recoverToLive(7)
        val current = attempts.single()
        assertNotSame(old, current)
        assertSame(current, http.metrics)
        assertEquals(12_000L, current.weakLiveOffsetMs)
        assertEquals(0, current.droppedFrames)
        assertNull(http.policy)
        assertFalse(policy.renderedFirstFrame)
        assertEquals(0, policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MANIFEST))
        assertEquals(listOf("seekToDefaultPosition", "prepare", "setPlayWhenReadytrue"), calls)
        calls.clear()
        engine.field("firstFrameSessionGate").set(engine, RenderedFirstFrameSessionGate())
        engine.stopForSelectionChange()
        assertFalse(http.firstFrame(124))
        assertNull(engine.field("httpSession").get(engine))
        worker.release()
        assertEquals(listOf("setPlayWhenReadyfalse"), calls)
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
    fun headerFactoriesAreReusedEvictedAndCleared() {
        val cache = RequestHttpFactoryCache()
        val first = mapOf("X-Test" to "0")
        val factory = cache.forHeaders(first)
        assertSame(factory, cache.forHeaders(first))
        assertEquals(3_500, factory.field("connectTimeoutMs").getInt(factory))
        assertEquals(5_000, factory.field("readTimeoutMs").getInt(factory))
        assertTrue(factory.field("allowCrossProtocolRedirects").getBoolean(factory))
        val media = cache.forHeaders(first, HttpTimeouts.MEDIA)
        val manifest = cache.forHeaders(first, HttpTimeouts.OTHER)
        assertNotSame(factory, media)
        assertNotSame(media, manifest)
        assertEquals(5_000, media.field("connectTimeoutMs").getInt(media))
        assertEquals(12_000, media.field("readTimeoutMs").getInt(media))
        assertEquals(5_000, manifest.field("connectTimeoutMs").getInt(manifest))
        assertEquals(8_000, manifest.field("readTimeoutMs").getInt(manifest))
        assertSame(factory, cache.forHeaders(first))
        repeat(8) { cache.forHeaders(mapOf("X-Test" to (it + 1).toString())) }
        val replacement = cache.forHeaders(first)
        assertNotSame(factory, replacement)
        cache.clear()
        assertNotSame(replacement, cache.forHeaders(first))
    }
}
