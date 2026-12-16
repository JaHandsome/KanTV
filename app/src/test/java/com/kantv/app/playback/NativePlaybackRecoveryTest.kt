package com.kantv.app.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class NativePlaybackRecoveryTest {
    private class DeliverySelected(val strategy: StreamDeliveryStrategy) : RuntimeException()

    @Test
    fun reopenKeepsTheSelectedCachedPlaylistAlive() {
        HlsPrefetchProxy().use { proxy ->
            // Stop at delivery selection, before Android's player or a socket is needed.
            val engine = withoutAndroidConstructor(Media3PlaybackEngine::class.java)
            val request = PlaybackRequest("one", "https://example.invalid/live", "application/x-mpegURL")
            engine.field("nativeLoadTracker").set(engine, NativeMediaLoadTracker())
            engine.field("activeRequest").set(engine, request)
            engine.field("activeSessionId").setLong(engine, 42L)
            engine.field("hlsPrefetchProxy").set(engine, proxy)
            engine.field("activePrefetchOriginalUri").set(engine, request.uri)
            engine.field("activePrefetchLocalPlaylistUri").set(engine, "http://127.0.0.1:1234/test/playlist.m3u8")
            proxy.field("running").setBoolean(proxy, true)
            engine.setEventListener { event ->
                val update = (event as? PlaybackEvent.Technical)?.update
                if (update is PlaybackTechnicalUpdate.StreamDeliverySelected) throw DeliverySelected(update.strategy)
            }
            val selected = assertThrows(DeliverySelected::class.java) { engine.reopen(42) }
            assertEquals(StreamDeliveryStrategy.HLS_CACHED_PLAYLIST, selected.strategy)
            assertTrue("cached playlist selected after proxy abort", proxy.field("running").getBoolean(proxy))
        }
    }

    private val engine = FakeEngine()
    private val scheduler = FakeScheduler()
    private val states = mutableListOf<PlaybackUiState>()
    private val facts = mutableListOf<PlaybackDiagnosticFact>()
    private var now = 100_000L
    private val diagnostics = PlaybackDiagnostics { now }
    private val coordinator = PlaybackCoordinator(
        engineFactory = PlaybackEngineFactory { engine },
        scheduler = scheduler,
        diagnostics = diagnostics,
        elapsedRealtimeMs = { now },
        onStateChanged = states::add,
        onFirstFrame = {},
        onDiagnostic = facts::add,
    )
    private val primary = PlaybackRequest("one", "https://example.invalid/first")
    private val backup = primary.copy(uri = "https://example.invalid/second")

    private fun longRebuffer() {
        val session = engine.lastSession
        engine.emit(PlaybackEvent.FirstFrame(session))
        now += 20_000
        engine.emit(PlaybackEvent.Loading(session))
        now += 26_000
        engine.emit(PlaybackEvent.Ready(session))
    }

    @Test
    fun unstableReadyCannotOverwriteRecovery() {
        coordinator.select(listOf(primary, backup))
        longRebuffer()
        assertEquals(PlaybackUiState.Recovering("one", 1), states.last())
        engine.emit(PlaybackEvent.Ready(engine.lastSession))
        assertEquals(PlaybackUiState.Recovering("one", 1), states.last())
    }

    @Test
    fun eachUnstableReopenIsReportedOnceInANewGeneration() {
        coordinator.select(listOf(primary, backup))
        longRebuffer()
        val reopens = facts.filter { it.reason == PlaybackDiagnosticReason.AUTO_REOPEN }
        assertEquals(1, reopens.size)
        assertTrue(reopens.single().sourceGeneration > facts.first().sourceGeneration)
        coordinator.pause()
        coordinator.resume()
        assertEquals(1, engine.reopenCount)
        assertEquals(1, facts.count { it.reason == PlaybackDiagnosticReason.AUTO_REOPEN })
    }

    @Test
    fun instabilityAfterReopenCanReachTheBackup() {
        coordinator.select(listOf(primary, backup))
        longRebuffer()
        scheduler.runNext()
        assertEquals(1, engine.reopenCount)
        longRebuffer() // The second stall crosses the 30 s active recovery budget.
        assertEquals(listOf(primary, backup), engine.playedRequests)
        assertEquals(2, facts.count { it.reason == PlaybackDiagnosticReason.REBUFFER_UNSTABLE })
    }

    @Test
    fun publishedPlaylistAdvancesAcrossDiscontinuity() {
        HlsPrefetchProxy(initialStreamSegments = 1, playlistWaitMs = 0).use { proxy ->
            proxy.loadReadyPlaylist(
                """
                #EXTM3U
                #EXT-X-MEDIA-SEQUENCE:40
                #EXTINF:6,
                a.ts
                #EXT-X-DISCONTINUITY
                #EXTINF:6,
                b.ts
                #EXTINF:6,
                c.ts
                """.trimIndent(),
            )
            val first = proxy.render()
            assertTrue(first.contains("/segment/40"))
            assertFalse(first.contains("/segment/41"))
            val next = proxy.render()
            assertTrue("playlist still pinned to segment 40", next.contains("/segment/42"))
            assertTrue(next.indexOf("#EXT-X-DISCONTINUITY\n") in 0 until next.indexOf("/segment/41"))
        }
    }

    @Test
    fun startupReserveCannotSpanADiscontinuity() {
        HlsPrefetchProxy(initialStreamSegments = 2, playlistWaitMs = 0).use { proxy ->
            proxy.loadReadyPlaylist("#EXTM3U\n#EXTINF:6,\na.ts\n#EXT-X-DISCONTINUITY\n#EXTINF:6,\nb.ts")
            assertEquals(null, proxy.renderOrNull())
        }
    }

    @Test
    fun firstFrameStartsAFullFreezeWindowEvenWithLongDeviceUptime() {
        coordinator.select(primary)
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        verifyFreezeWindow()
    }

    @Test
    fun resumeExcludesThePauseFromTheFreezeWindow() {
        coordinator.select(primary)
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        engine.emit(PlaybackEvent.VideoProgress(engine.lastSession, 1))
        coordinator.pause()
        now += 90_000
        coordinator.resume()
        verifyFreezeWindow()
    }

    private fun verifyFreezeWindow() {
        now += 6_000
        scheduler.runNextWithDelay(6_000)
        assertEquals(0, engine.alternativeAttempts)
        now += 9_000
        scheduler.runNextWithDelay(9_000)
        assertEquals(1, engine.alternativeAttempts)
        assertTrue(facts.any { it.errorKind == PlaybackErrorKind.DECODER })
    }

    @Test
    fun webFallbackEndsNativeStateBeforeLaunchingAndCannotResumeIt() {
        var launched: RouteSession? = null
        lateinit var player: PlaybackCoordinator
        player = PlaybackCoordinator(
            engineFactory = PlaybackEngineFactory { engine },
            scheduler = scheduler,
            diagnostics = diagnostics,
            elapsedRealtimeMs = { now },
            onStateChanged = states::add,
            onFirstFrame = {},
            onDiagnostic = facts::add,
            onOfficialWeb = { session, _ ->
                launched = session
                assertEquals(PlaybackUiState.Idle, states.last())
                assertEquals(PlaybackDiagnosticReason.SESSION_ENDED, facts.last().reason)
                assertEquals(engine.lastSession, facts.last().sessionId)
                assertEquals(1, facts.last().sourceOrdinal)
                assertEquals(0, player.sourceCount)
                assertEquals(0, player.sourceIndex)
                assertEquals(null, player.activeRequest())
                assertEquals(null, diagnostics.currentSnapshot())
            },
        )
        player.select(listOf(primary, primary.copy(uri = "https://www.yangshipin.cn/tv/home#kantv-cctv1")))
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.AUTHORIZATION, 403))
        val web = requireNotNull(launched)
        assertTrue(player.acceptsOfficialWebResult(web.sessionId, web.routeGeneration))
        assertFalse(player.acceptsNativeDiagnostics(engine.lastSession))
        player.pause()
        player.resume()
        now += 30_000
        player.sampleGreyScreenEvidence()
        engine.emit(PlaybackEvent.Ready(engine.lastSession))
        assertTrue(scheduler.tasks.isEmpty())
        assertEquals(0, engine.resumeCount)
        assertEquals(PlaybackUiState.Idle, states.last())
        assertEquals(PlaybackDiagnosticReason.SESSION_ENDED, facts.last().reason)
    }

    @Test
    fun refreshingSameUriReplacesAllBackupParametersWithoutInterruptingPlayback() {
        coordinator.select(listOf(primary, backup))
        val changes = listOf(
            backup.copy(requestHeaders = mapOf("X-Test" to "one")),
            backup.copy(drm = DrmRequest(ClearKeyPlaybackSupport.FALLBACK_UUID, "{}")),
            backup.copy(mimeType = "application/x-mpegURL"),
            backup.copy(hubRoute = "hls-ts"),
            backup.copy(hubUrlKey = "one"),
        )
        for (fresh in changes) {
            assertTrue(coordinator.updateCandidates(listOf(primary, fresh)))
            assertFalse(coordinator.updateCandidates(listOf(primary, fresh)))
            assertEquals(primary, coordinator.activeRequest())
            assertEquals(listOf(primary), engine.playedRequests)
        }
        assertTrue(coordinator.switchToNextSource())
        assertEquals(changes.last(), engine.playedRequests.last())
    }

    @Test
    fun rotatedHeadersOnPlayingUriAreAvailableForTheNextAttempt() {
        coordinator.select(primary)
        val rotated = primary.copy(requestHeaders = mapOf("X-Test" to "new"))
        assertTrue(coordinator.updateCandidates(listOf(rotated)))
        assertEquals(primary, coordinator.activeRequest())
        engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.AUTHORIZATION, 403))
        assertEquals(rotated, engine.playedRequests.last())
    }

    @Test
    fun manualSwitchClearsTerminalFailure() {
        coordinator.select(primary)
        engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.AUTHORIZATION, 403))
        assertTrue(states.last() is PlaybackUiState.Failed)
        assertTrue(coordinator.updateCandidates(listOf(primary, backup)))
        assertTrue(coordinator.switchToNextSource())
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        assertEquals(PlaybackUiState.Ready("one"), states.last())
    }

    @Test
    fun manualSwitchCancelsCooldownEvenAcrossPauseAndResume() {
        coordinator.select(primary)
        repeat(3) { attempt ->
            engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.TEMPORARY_NETWORK, 503))
            if (attempt < 2) scheduler.runNext()
        }
        val oldCooldown = scheduler.tasks.single().action
        assertTrue(coordinator.updateCandidates(listOf(primary, backup)))
        assertTrue(coordinator.switchToNextSource())
        coordinator.pause()
        coordinator.resume()
        oldCooldown()
        engine.emit(PlaybackEvent.FirstFrame(engine.lastSession))
        assertEquals(PlaybackUiState.Ready("one"), states.last())
        assertEquals(backup, engine.playedRequests.last())
        assertEquals(1, engine.resumeCount)
    }

    @Test
    fun soundOnlyRequiresAnActualSinkAdvanceAfterTheFirstSample() {
        coordinator.select(primary)
        val session = engine.lastSession
        fun sample(position: Long) {
            engine.emit(PlaybackEvent.Technical(session,
                PlaybackTechnicalUpdate.AudioSinkPosition(position, ObservationAvailability.AVAILABLE)))
            coordinator.sampleGreyScreenEvidence()
        }
        engine.emit(PlaybackEvent.Ready(session))
        now += GreyScreenEvidenceTracker.SOUND_ONLY_AFTER_MS
        sample(0)
        sample(0)
        assertFalse(facts.any { it.greyScreenReason == GreyScreenEvidence.SOUND_ONLY })
        sample(50_000)
        assertEquals(GreyScreenEvidence.SOUND_ONLY, facts.last().greyScreenReason)
    }

}

internal fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }

internal fun <T> withoutAndroidConstructor(type: Class<T>): T {
    val allocator = Class.forName("sun.misc.Unsafe")
    val instance = allocator.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    return type.cast(allocator.getMethod("allocateInstance", Class::class.java).invoke(instance, type))
}

// Feed the real parser and publication logic from memory, with every listed segment already cached.
@Suppress("UNCHECKED_CAST")
internal fun HlsPrefetchProxy.loadReadyPlaylist(text: String) {
    val parse = javaClass.getDeclaredMethod("parseMediaPlaylist", ByteArray::class.java, URI::class.java)
    parse.isAccessible = true
    val parsed = parse.invoke(this, text.toByteArray(), URI("https://example.invalid/live"))
    field("playlist").set(this, parsed)
    field("running").setBoolean(this, true)
    field("pathToken").set(this, "12345678-1234-4567-8123-123456789abc")
    val entries = field("entries").get(this) as MutableMap<Long, Any>
    val known = field("knownSegments").get(this) as MutableMap<Long, Any>
    val status = javaClass.declaredClasses.single { it.simpleName == "SegmentStatus" }
    val ready = status.enumConstants.single { it.toString() == "READY" }
    val entry = javaClass.declaredClasses.single { it.simpleName == "SegmentEntry" }
        .declaredConstructors.single { it.parameterCount == 4 }.apply { isAccessible = true }
    for (segment in parsed.field("segments").get(parsed) as List<Any>) {
        val sequence = segment.field("sequence").getLong(segment)
        known[sequence] = segment
        entries[sequence] = entry.newInstance(ready, byteArrayOf(1), 1L, null)
    }
}

internal fun HlsPrefetchProxy.render(): String = requireNotNull(renderOrNull())

private fun HlsPrefetchProxy.renderOrNull(): String? {
    val render = javaClass.getDeclaredMethod("renderPlaylistWaitingForReadySegments", Long::class.javaPrimitiveType)
    render.isAccessible = true
    return render.invoke(this, 0L) as String?
}
