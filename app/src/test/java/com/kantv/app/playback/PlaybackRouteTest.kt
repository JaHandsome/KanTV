package com.kantv.app.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRouteTest {
    @Test
    fun nativeDiagnosticGateRejectsOldStoppedAndSelectingRoutes() {
        val coordinator = coordinator(factory = PlaybackEngineFactory { RouteRecordingEngine() })
        val first = coordinator.selectRoute(PlaybackRoute("one", listOf(request("one"))))
        assertTrue(coordinator.acceptsNativeDiagnostics(first.sessionId))
        assertFalse(coordinator.acceptsNativeDiagnostics(first.sessionId + 999))
        val selecting = coordinator.beginSelection("two")
        assertFalse(coordinator.acceptsNativeDiagnostics(first.sessionId))
        val second = coordinator.selectRequests(selecting, listOf(request("two")))!!
        assertTrue(coordinator.acceptsNativeDiagnostics(second.sessionId))
        assertFalse(coordinator.acceptsNativeDiagnostics(first.sessionId))
        val third = coordinator.selectRoute(PlaybackRoute("three", listOf(request("three"))))
        assertTrue(coordinator.acceptsNativeDiagnostics(third.sessionId))
        coordinator.stop()
        assertFalse(coordinator.acceptsNativeDiagnostics(third.sessionId))
        assertFalse(coordinator.acceptsNativeDiagnostics(0))
    }

    @Test fun emptyOrMixedRoutesCannotStartAPlayer() {
        val coordinator = coordinator(factory = PlaybackEngineFactory { error("unexpected engine") })
        val selecting = coordinator.beginSelection("one")
        assertNull(coordinator.selectRequests(selecting, emptyList()))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            PlaybackRoute("one", listOf(request("one"), request("two")))
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            PlaybackRoute("one", listOf(request("one", "https://tv.cctv.com/live/cctv1/")))
        }
    }

    @Test
    fun newerNativeSelectionRejectsOldCoroutineAndEngineCallback() {
        val runtimes = mutableListOf<RouteRecordingEngine>()
        val saved = mutableListOf<String>()
        val states = mutableListOf<PlaybackUiState>()
        val coordinator = coordinator(
            factory = PlaybackEngineFactory { RouteRecordingEngine().also(runtimes::add) },
            states = states,
            onFirstFrame = saved::add,
        )
        val firstSelection = coordinator.beginSelection("a")
        val first = requireNotNull(coordinator.selectRequests(firstSelection, listOf(request("a"))))
        val oldRuntime = runtimes.single()
        val secondSelection = coordinator.beginSelection("b")
        requireNotNull(coordinator.selectRequests(secondSelection, listOf(request("b"))))
        val stateCount = states.size

        oldRuntime.emit(PlaybackEvent.FirstFrame(first.sessionId))

        assertTrue(saved.isEmpty())
        assertEquals(stateCount, states.size)
        assertNull(coordinator.selectRequests(firstSelection, listOf(request("a"))))
        // 引擎跨换台保留:第二次选择复用同一实例,靠会话号拒绝旧回调。
        assertEquals(1, runtimes.size)
    }

    @Test
    fun repeatedReleaseReleasesOneRuntimeOnce() {
        val runtime = RouteRecordingEngine()
        val coordinator = coordinator(factory = PlaybackEngineFactory { runtime })
        coordinator.selectRoute(PlaybackRoute("one", listOf(request("one"))))

        coordinator.release()
        coordinator.release()

        assertEquals(1, runtime.releaseCount)
        assertEquals(1, runtime.stopCount)
    }

    private fun coordinator(
        factory: PlaybackEngineFactory,
        states: MutableList<PlaybackUiState> = mutableListOf(),
        onFirstFrame: (String) -> Unit = {},
    ) = PlaybackCoordinator(
        engineFactory = factory,
        scheduler = RouteScheduler(),
        diagnostics = PlaybackDiagnostics(),
        elapsedRealtimeMs = { 0L },
        onStateChanged = states::add,
        onFirstFrame = onFirstFrame,
    )

    private fun request(channelId: String, uri: String = "https://media.example.invalid/live.m3u8") =
        PlaybackRequest(channelId, uri)
}

private class RouteRecordingEngine(private val order: MutableList<String>? = null) : PlaybackEngine {
    private var listener: (PlaybackEvent) -> Unit = {}
    var stopCount = 0
    var releaseCount = 0
    override fun setEventListener(listener: (PlaybackEvent) -> Unit) { this.listener = listener }
    override fun play(sessionId: Long, request: PlaybackRequest) = Unit
    override fun reopen(sessionId: Long) = Unit
    override fun recoverToLive(sessionId: Long) = Unit
    override fun pause() = Unit
    override fun resume() = Unit
    override fun stop() { stopCount++; order?.add("stop") }
    override fun release() { releaseCount++; order?.add("release") }
    fun emit(event: PlaybackEvent) = listener(event)
}

private class RouteScheduler : RetryScheduler {
    override fun schedule(delayMs: Long, action: () -> Unit) = Unit
    override fun cancelAll() = Unit
}
