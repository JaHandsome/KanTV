package com.kantv.app.playback

import com.kantv.app.playback.HlsRangePolicy.Mode
import org.junit.Assert.assertEquals
import org.junit.Test

class HlsRangePolicyTest {
    private val policy = HlsRangePolicy()
    private var now = 0L

    private fun sample(download: Long, body: Long = download, duration: Long = 5_000) {
        val mode = policy.modeAt(now)
        now += download
        policy.complete(mode, duration, download, body, now)
    }

    private fun expect(mode: Mode) = assertEquals(mode, policy.modeAt(now))

    private fun probe() {
        sample(4_500, 1_800)
        expect(Mode.SINGLE)
        sample(5_000)
        expect(Mode.PROBING)
    }

    private fun dual() {
        probe()
        sample(4_250)
        expect(Mode.PROBING)
        sample(4_250)
        expect(Mode.DUAL)
    }

    @Test fun onlyConsecutiveBodyLimitedKnownSegmentsTriggerProbes() {
        repeat(3) { sample(5_000, 100) }
        repeat(2) { sample(5_000, duration = 0) }
        sample(4_500)
        sample(4_499)
        sample(5_000)
        sample(5_000, 1_999)
        expect(Mode.SINGLE)
        probe()
    }

    @Test fun aBorderlineProbeCanBeConfirmedButTwoMissesEndTheTrial() {
        probe()
        sample(4_250)
        sample(4_251)
        expect(Mode.PROBING)
        sample(4_251)
        expect(Mode.COOLDOWN)
        now += 20_000
        probe()
        sample(4_251)
        sample(4_250)
        sample(4_250)
        expect(Mode.DUAL)
    }

    @Test fun nearRealtimeProbesWithLargeImprovementAreUseful() {
        repeat(2) { sample(7_500) }
        sample(4_750)
        expect(Mode.PROBING)
        sample(5_249)
        expect(Mode.DUAL)
    }

    @Test fun probesAtOrAboveOnePointZeroFiveStillNeedToBackOff() {
        repeat(2) { sample(7_500) }
        sample(5_250)
        expect(Mode.PROBING)
        sample(5_250)
        expect(Mode.COOLDOWN)
    }

    @Test fun twoConsecutiveSlowDualSegmentsCoolDownForExactlyTwentySeconds() {
        dual()
        sample(5_750)
        sample(5_749)
        sample(5_750)
        expect(Mode.DUAL)
        sample(5_750)
        expect(Mode.COOLDOWN)
        val retryAt = now + 20_000
        repeat(2) { sample(8_000) }
        policy.failed(now)
        now = retryAt - 1
        expect(Mode.COOLDOWN)
        now++
        expect(Mode.SINGLE)
        probe()
    }

    @Test fun networkFailureEndsAProbeButAnIsolatedFailureDoesNotEndDual() {
        probe()
        policy.failed(now)
        policy.complete(Mode.PROBING, 5_000, 2_000, 2_000, now)
        expect(Mode.COOLDOWN)
        now += 20_000
        dual()
        policy.failed(now)
        expect(Mode.DUAL)
        sample(4_000)
        policy.failed(now)
        expect(Mode.DUAL)
        policy.failed(now)
        expect(Mode.COOLDOWN)
        assertEquals(Mode.SINGLE, HlsRangePolicy().modeAt(now))
    }

    @Test fun hardFailuresStopDualImmediatelyAndLateReportsCannotShortenTheBan() {
        dual()
        val until = now + 500_000
        policy.coolDownUntil(until)
        policy.complete(Mode.DUAL, 5_000, 1_000, 900, now)
        policy.failed(now)
        policy.coolDownUntil(now + 300_000)
        assertEquals(Mode.COOLDOWN, policy.modeAt(until - 1))
        assertEquals(Mode.SINGLE, policy.modeAt(until))
    }
}
