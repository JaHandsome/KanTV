package com.kantv.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StallDetectorTest {
    @Test
    fun reportsNoFirstFrameOnceAfterThirtyActiveSeconds() {
        val detector = StallDetector()
        detector.start(1, 0)

        assertNull(detector.sample(sample(1, 29_999)))
        assertEquals(DiagnosticReportReason.NO_FIRST_FRAME_30S, detector.sample(sample(1, 30_000)))
        assertNull(detector.sample(sample(1, 60_000)))
    }

    @Test
    fun stableFrameProgressDoesNotReport() {
        val detector = StallDetector()
        detector.start(1, 0)

        for (second in 0..60 step 3) {
            assertNull(detector.sample(sample(1, second * 1000L, frames = second + 1L, timeMs = second * 1000L)))
        }
    }

    @Test
    fun advancingClockCannotHideFrozenFrames() {
        val detector = StallDetector()
        detector.start(1, 0)
        assertNull(detector.sample(sample(1, 0, frames = 10, timeMs = 1_000)))

        for (second in 3..12 step 3) {
            assertNull(detector.sample(sample(1, second * 1000L, frames = 10, timeMs = (second + 1) * 1000L)))
        }
        assertEquals(
            DiagnosticReportReason.PLAYBACK_STALLED_15S,
            detector.sample(sample(1, 15_000, frames = 10, timeMs = 16_000)),
        )
        assertNull(detector.sample(sample(1, 18_000, frames = 10, timeMs = 19_000)))
    }

    @Test
    fun frameCounterResetUpdatesBaselineAndCanRecover() {
        val detector = StallDetector()
        detector.start(1, 0)
        assertNull(detector.sample(sample(1, 0, frames = 100, timeMs = 1_000)))
        assertNull(detector.sample(sample(1, 6_000, frames = 100, timeMs = 7_000)))
        assertNull(detector.sample(sample(1, 9_000, frames = 0, timeMs = 0)))
        assertNull(detector.sample(sample(1, 12_000, frames = 1, timeMs = 500)))
        assertNull(detector.sample(sample(1, 24_000, frames = 1, timeMs = 12_500)))
        assertEquals(
            DiagnosticReportReason.PLAYBACK_STALLED_15S,
            detector.sample(sample(1, 27_000, frames = 1, timeMs = 15_500)),
        )
    }

    @Test
    fun dimensionsAreRequiredBeforeFirstFrame() {
        val detector = StallDetector()
        detector.start(1, 0)

        assertEquals(
            DiagnosticReportReason.NO_FIRST_FRAME_30S,
            detector.sample(sample(1, 30_000, frames = 20, width = 0, height = 0)),
        )
    }

    @Test
    fun menuPauseBackgroundAndDisabledObservationDoNotConsumeTimeout() {
        val detector = StallDetector()
        detector.start(1, 0)
        detector.event(1, DiagnosticEntryKind.MENU_OPEN, 10_000)
        detector.event(1, DiagnosticEntryKind.MENU_CLOSE, 40_000)
        assertNull(detector.sample(sample(1, 45_000, observationEnabled = false)))
        detector.event(1, DiagnosticEntryKind.BACKGROUND, 50_000)
        detector.event(1, DiagnosticEntryKind.FOREGROUND, 80_000)
        detector.event(1, DiagnosticEntryKind.USER_PAUSE, 85_000)
        detector.event(1, DiagnosticEntryKind.USER_RESUME, 115_000)
        assertNull(detector.sample(sample(1, 115_000)))

        assertNull(detector.sample(sample(1, 144_999)))
        assertEquals(DiagnosticReportReason.NO_FIRST_FRAME_30S, detector.sample(sample(1, 145_000)))
    }

    @Test
    fun staleSamplesFromPreviousSessionAreIgnored() {
        val detector = StallDetector()
        detector.start(1, 0)
        assertNull(detector.sample(sample(1, 29_000)))
        detector.start(2, 100_000)

        assertNull(detector.sample(sample(1, 130_000)))
        assertNull(detector.sample(sample(2, 129_999)))
        assertEquals(DiagnosticReportReason.NO_FIRST_FRAME_30S, detector.sample(sample(2, 130_000)))
    }

    @Test
    fun decodedFrameProgressDoesNotReportNoFirstFrame() {
        val detector = StallDetector()
        detector.start(1, 0)

        for (second in 0..60 step 3) {
            assertNull(detector.sample(sample(
                1,
                second * 1000L,
                frames = second + 1L,
                timeMs = second * 1000L,
                presentedFrames = -1,
            )))
        }
    }

    @Test
    fun zeroFramesStillReportsNoFirstFrameAtThirtySeconds() {
        val detector = StallDetector()
        detector.start(1, 0)

        // 真实初始化失败：readyState=1 且 frames 恒 0，30 秒仍必须上报。
        assertNull(detector.sample(sample(1, 0, frames = 0, presentedFrames = -1)))
        assertNull(detector.sample(sample(1, 29_999, frames = 0, presentedFrames = -1)))
        assertEquals(
            DiagnosticReportReason.NO_FIRST_FRAME_30S,
            detector.sample(sample(1, 30_000, frames = 0, presentedFrames = -1)),
        )
    }

    @Test
    fun decodedProgressCannotMaskFrozenPresentation() {
        val detector = StallDetector()
        detector.start(1, 0)

        assertNull(detector.sample(sample(1, 0, frames = 1, presentedFrames = 10)))
        for (second in 3..12 step 3) {
            assertNull(detector.sample(sample(
                1,
                second * 1000L,
                frames = second + 1L,
                presentedFrames = 10,
            )))
        }
        assertEquals(
            DiagnosticReportReason.PLAYBACK_STALLED_15S,
            detector.sample(sample(1, 15_000, frames = 16, presentedFrames = 10)),
        )
    }

    @Test fun menuEventsCannotResumeSuppressedSamples() {
        val detector = StallDetector()
        detector.start(1, 0)
        detector.sample(sample(1, 0, 1))
        assertNull(detector.sample(sample(1, 1_000, 1, observationEnabled = false)))
        detector.event(1, DiagnosticEntryKind.MENU_OPEN, 2_000)
        detector.event(1, DiagnosticEntryKind.MENU_CLOSE, 3_000)
        assertNull(detector.sample(sample(1, 30_000, 1)))
        assertNull(detector.sample(sample(1, 44_999, 1)))
        assertEquals(DiagnosticReportReason.PLAYBACK_STALLED_15S, detector.sample(sample(1, 45_000, 1)))
    }

    private fun sample(
        sessionId: Long,
        elapsedMs: Long,
        frames: Long = -1,
        timeMs: Long = -1,
        presentedFrames: Long = -1,
        width: Int = 1280,
        height: Int = 720,
        observationEnabled: Boolean = true,
    ) = DiagnosticSample(
        sessionId = sessionId,
        elapsedMs = elapsedMs,
        values = DiagnosticPlaybackValues(
            timeMs = timeMs,
            frames = frames,
            presentedFrames = presentedFrames,
            width = width,
            height = height,
        ),
        observationEnabled = observationEnabled,
    )
}
