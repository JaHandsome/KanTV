package com.kantv.app.diagnostics

import org.junit.Test
import java.io.File

class Schema18ProducerWireTest {
    private fun emit(name: String, values: DiagnosticPlaybackValues) {
        val output = File("build/outputs/schema18-wire-fixtures").apply { mkdirs() }
        File(output, "$name.json").writeText(
            DiagnosticLogEntry(DiagnosticEntryKind.SAMPLE, 1, values).toJson().toString(),
        )
    }

    @Test fun matchedRequestSurvivesActualAppSerialization() {
        val request = M3uLoadDiagnosticEvidence(
            nativeLoadLastOutcome = "COMPLETED", nativeLoadLastTrackType = "DEFAULT",
            nativeLoadLastStartElapsedMs = 100, nativeLoadLastEndElapsedMs = 800,
            nativeLoadLastMediaStartMs = 5_000, nativeLoadLastMediaEndMs = 10_000,
            nativeLoadLastRetryCount = 0, nativeLoadLastBytes = 4_000,
            nativeMediaRequestMatchStatus = "MATCHED", nativeMediaRequestCoverage = "REQUEST_ONLY",
            nativeMediaRequestOutcome = "CLOSED_EOF", nativeMediaRequestOpenDurationUs = 16_000,
            nativeMediaRequestReadDurationUs = 680_000, nativeMediaRequestCloseDurationUs = 180,
            nativeMediaRequestReadCallCount = 4, nativeMediaRequestBytes = 4_000,
            nativeMediaRequestEofSeen = true,
        )
        emit("matched-native", DiagnosticPlaybackValues(m3uLoad = request))
    }

}
