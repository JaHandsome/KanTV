package com.kantv.app.playback

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PlaybackActivityFlagTest {
    @After fun reset() = PlaybackActivityFlag.clearForTest()

    @Test fun lateGeckoStopCannotClearNativePlayback() {
        PlaybackActivityFlag.acquire("official_web:1")
        PlaybackActivityFlag.acquire("native_playback")
        PlaybackActivityFlag.acquire("native_playback")
        PlaybackActivityFlag.release("official_web:1")
        assertTrue(PlaybackActivityFlag.isActive())
        PlaybackActivityFlag.release("native_playback")
        assertFalse(PlaybackActivityFlag.isActive())
    }

    @Test fun concurrentOwnersOnlyReleaseTheirOwnToken() {
        val count = 8
        val barrier = CyclicBarrier(count)
        val pool = Executors.newFixedThreadPool(count)
        try {
            List(count) { index ->
                pool.submit {
                    val owner = "official_web:$index"
                    PlaybackActivityFlag.acquire(owner)
                    barrier.await(5, TimeUnit.SECONDS)
                    if (index != 0) PlaybackActivityFlag.release(owner)
                }
            }.forEach { it.get(10, TimeUnit.SECONDS) }
            assertTrue(PlaybackActivityFlag.isActive())
            PlaybackActivityFlag.release("official_web:0")
            assertFalse(PlaybackActivityFlag.isActive())
        } finally {
            pool.shutdownNow()
        }
    }
}
