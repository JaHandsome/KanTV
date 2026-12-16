package com.kantv.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticSchemaV4Test {
    @Test fun reportAbiRemovesWhitespaceAndRejectsSensitiveValues() {
        val device = DeviceDiagnosticIdentity(
            installId = "", label = "", appName = "", firstInstallTimeMs = -1, lastUpdateTimeMs = -1,
            manufacturer = "", model = "", product = "", board = "", hardware = "", socManufacturer = "",
            socModel = "", androidRelease = "", securityPatch = "", cpuAbi = " arm64 -v8a ",
            cpuAbis = emptyList(), cpuCoreCount = 1, totalRamMb = -1, availableRamMb = -1,
            lowRamDevice = null, lowMemory = null, displayWidth = -1, displayHeight = -1,
            displayRefreshRate = -1f, displayModeId = -1, displayModes = emptyList(), hdrTypes = emptyList(),
            networkTransports = emptyList(), networkMetered = null, thermalStatus = -1,
            decoderCapabilities = emptyList(),
        )
        assertEquals("arm64-v8a", device.reportCpuAbi)
        assertEquals("unknown", device.copy(cpuAbi = "  ").reportCpuAbi)
        assertEquals("unknown", device.copy(cpuAbi = "abi?x=1").reportCpuAbi)
    }

    @Test
    fun readableDeviceBuildValuesBecomeOpaqueDigests() {
        val raw = "TCL Smart TV Pro"
        val digest = diagnosticOpaqueDeviceValue(raw)
        assertTrue(digest.matches(Regex("[0-9a-f]{64}")))
        assertFalse(digest.contains("TCL", ignoreCase = true))
        assertEquals("unknown", diagnosticOpaqueDeviceValue("unknown"))
    }

    @Test
    fun actualSerializerEmitsExactCurrentV22SampleContract() {
        val fields = DiagnosticLogEntry(
            DiagnosticEntryKind.SAMPLE,
            1,
            DiagnosticPlaybackValues(),
        ).toSerializableFields()
        val expected = setOf(
            "kind", "elapsedMs", "timeMs", "frames", "width", "height", "readyState",
            "paused", "buffering", "errorCode", "droppedFrames", "presentedFrames",
            "jsSampleAgeMs", "processPssKb", "rendererState", "kernelCode", "deliveryCode",
            "videoProgressCount", "decodedFrames", "displayedFrames", "readBytes",
            "demuxReadBytes", "inputKbps", "demuxKbps", "demuxCorrupted",
            "demuxDiscontinuity", "decodedAudio", "playedAudioBuffers", "lostAudioBuffers",
            "selectedAudioTrackId", "configuredAudioDelayUs", "sourceAudioPid1",
            "sourceAudioMinusVideoMs1", "sourceAudioPid2", "sourceAudioMinusVideoMs2",
            "videoDecoderName", "audioDecoderName", "audioMimeType", "audioCodec",
            "audioChannelCount", "audioSampleRate", "bufferedPositionMs", "bufferDurationMs",
            "videoPtsUs", "audioPtsUs", "playbackStateCode", "generation", "pictureModeCode",
            "audioInputPtsUs", "audioSinkPositionUs", "audioSinkPositionAvailable",
            "audioOutputEncoding", "audioOutputSampleRate", "audioOutputChannelConfig",
            "audioOutputBufferSize", "audioOutputMode", "audioOutputRoute",
            "audioOutputTunneling", "audioOutputOffload", "audioTrackTimestampAvailability",
            "audioTrackPlaybackHeadPosition", "underrunBufferSize", "underrunBufferSizeMs",
            "underrunElapsedSinceLastFeedMs", "audioSinkDiscontinuityCount",
            "audioTrackReleased", "videoPlannedReleaseTimeNs", "videoCallbackNanoTime",
            "videoTimingSource", "videoProcessingOffsetUs", "videoProcessingOffsetAvailable",
            "videoProcessingFrameCount", "videoFirstFrameRenderTimeMs", "droppedFramesElapsedMs",
            "videoFirstFrameSource",
            "actualPresentedAvailability", "tsInputSource", "tsPcrAvailable", "tsPcrPid", "tsPcrSpanUs",
            "tsPcrMaxJumpUs", "tsPcrBackwardJumpCount", "tsAdaptationDiscontinuityCount",
            "tsFirstAudioMinusVideoUs", "tsFirstAudioMinusVideoAvailable",
            "tsHlsDiscontinuity", "tsHlsDiscontinuitySequence", "tsWouldRepair",
            "tsRepairCorrectionSeconds", "tsRepairHeaderCount",
            "nodeCount", "nodeGeneration", "webRuntimeGeneration", "webState", "webRecoveryStage",
            "mirrorWorkerSwitches", "mirrorInstanceSwitches", "mirrorAcceptedFragments", "mirrorRejectedFragments",
            "mirrorWatchdogRebuilds", "mirrorWatchdogReason",
            "routeGeneration", "mirrorStage", "mirrorNavigationState", "mirrorExtensionState",
            "mirrorBridgeReady", "mirrorHookRequested", "mirrorServerStarts", "mirrorVideoInitCount",
            "mirrorAudioInitCount", "mirrorAcceptedVideoFragments", "mirrorAcceptedAudioFragments",
            "mirrorRejectedVideoFragments", "mirrorRejectedAudioFragments", "mirrorFirstVideoInitElapsedMs",
            "mirrorFirstAudioInitElapsedMs", "mirrorFirstAcceptedFragmentElapsedMs", "mirrorPlayerCreated",
            "mirrorFirstFrameRendered", "mirrorOutputUpdates",
            "geckoPlaybackStrategy",
            "geckoPresentationMode", "geckoFullscreenRequestCount", "geckoFullscreenRequestAccepted",
            "geckoFullscreenActive", "geckoFullscreenEnterCount", "geckoFullscreenExitCount",
            "geckoCssFitApplied", "geckoPresentationRebindCount", "geckoPresentationTargetWidth",
            "geckoPresentationTargetHeight", "geckoPresentationViewportWidth",
            "geckoPresentationViewportHeight", "geckoPresentationCoveragePermille",
            // v13：央视频选台点击的落地事实（仅布尔，不含页面文本）。
            "labelFound", "labelClicked",
            "sourceOrdinal", "sourceCount", "sourceHash", "sourceGeneration", "media3Generation",
            "deliveryStrategyCode", "deliveryReasonCode", "prefetchQueued", "prefetchReady",
            "prefetchFailed", "prefetchCancelled", "prefetchWaitMs", "prefetchCapMs",
            "prefetchSegmentCount", "prefetchTargetDurationMs", "prefetchOutcome",
            "rebufferDurationMs", "rebufferCountWindow", "rebufferTotalMsWindow", "rebufferReason",
            "rebufferUnstableReason", "sourceHealthScore", "recoveryReason", "greyScreenReason",
            "firstFrameLatencyMs", "videoPtsMs", "audioAdvancedWithoutVideo",
            "videoAdvancedWithoutAudio",
            // v11：合成层 / 决策层 / 上下文层证据
            "visualSampleOutcome", "visualSampleCallbackMs", "millisSincePictureVerified",
            "wedgeActive", "watchdogDecision", "watchdogReason",
            "watchdogRecoveries", "watchdogRecoveryLimit", "sampleSkipReason", "probeTimedOut",
            "networkTransport", "networkMetered", "millisSinceHeartbeat",
            "samplingSuspended", "samplingSuspendedMs",
            // v12：源的上游身份 + 用户可见状态。接收端对字段集合要求严格相等，所以这一条测试
            // 就是客户端侧的契约闸门：改了字段而没同步接收端，会在这里先失败，而不是在电视上静默被拒。
            "nativeLiveContextAgeMs", "nativeLiveOffsetMs", "nativeLiveWindowDurationMs", "nativeLiveMediaSequence", "nativeLastMediaLoadDurationMs", "nativeLastMediaLoadBytes", "nativeLastLoadErrorCode",
            "nativeAudioClockStatus", "nativeAvGeneration", "nativeAudioStreamOffsetUs", "nativeAudioClockUs",
            "nativeAudioClockAgeMs", "nativePairedVideoPtsUs", "nativeAudioMinusVideoUs",
            "nativeAvPairSpanUs", "nativeVideoReleaseDelayUs",
            "geckoAudioClockStatus", "geckoAudioClockUs", "geckoAudioClockAgeMs",
            "geckoAudioClockCallDurationMs", "geckoPairedVideoPtsUs", "geckoAudioMinusVideoUs", "geckoAvPairSpanMs",
            "probeObservationStatus", "avSyncAssessment", "videoCallbackAgeMs",
            "videoPresentationAgeMs", "videoExpectedDisplayDelayUs",
            "sourceRoute", "sourceQuality", "sourceUrlKey", "sourceScoreUpstream",
            "userVisibleState", "userVisibleStateMs",
            "nativeLoadActiveStatus",
            "nativeLoadActiveTrackType",
            "nativeLoadActiveStartElapsedMs",
            "nativeLoadActiveMediaStartMs",
            "nativeLoadActiveMediaEndMs",
            "nativeLoadActiveRetryCount",
            "nativeLoadLastOutcome",
            "nativeLoadLastTrackType",
            "nativeLoadLastStartElapsedMs",
            "nativeLoadLastEndElapsedMs",
            "nativeLoadLastMediaStartMs",
            "nativeLoadLastMediaEndMs",
            "nativeLoadLastRetryCount",
            "nativeLoadLastBytes",
            "nativeLoadLastHttpStatus",
            "nativeLoadPositionStatus",
            "nativeLoadWindowStartInPeriodMs",
            "nativeTransferActiveCount",
            "nativeTransferSequence",
            "nativeTransferOutcome",
            "nativeTransferTaskMatchStatus",
            "nativeTransferStartElapsedMs",
            "nativeTransferEndElapsedMs",
            "nativeTransferOpenDurationUs",
            "nativeTransferReadDurationUs",
            "nativeTransferCloseDurationUs",
            "nativeTransferReadCallCount",
            "nativeTransferBytes",
            "nativeTransferEofSeen",
            "geckoNodeBoundMs",
            "geckoLoadedMetadataMs",
            "geckoPlayMs",
            "geckoPlayingMs",
            "geckoWaitingMs",
            "geckoCanPlayMs",
            "geckoFirstRvfcMs",
            "geckoFirstRvfcPtsUs",
            "geckoJsTickGapMs",
            "geckoAudioQuerySeq",
            "geckoAudioQueryEpoch",
            "geckoAudioQueryNode",
            "geckoAudioQueryStartMs",
            "geckoAudioSyncCallMs",
            "geckoAudioReactionElapsedMs",
            "geckoAudioTimeoutLateMs",
            "geckoAttachLate",
            "geckoAudioInFlight",
            "geckoAudioQueryState",
            "geckoAudioQueryDisposition",
            "nativeMediaRequestMatchStatus",
            "nativeMediaRequestCoverage",
            "nativeMediaRequestOutcome",
            "nativeMediaRequestOpenDurationUs",
            "nativeMediaRequestReadDurationUs",
            "nativeMediaRequestCloseDurationUs",
            "nativeMediaRequestReadCallCount",
            "nativeMediaRequestBytes",
            "nativeMediaRequestEofSeen",
            "geckoDocumentNowMs",
            "geckoDocumentTimeOriginMs",
            "geckoStateReceivedEpochMs",
            "geckoAudioQueryRvfcCount",
            "geckoAudioQueryMaxRvfcGapMs",
            "geckoBridgeLastTickDurationMs",
            "geckoBridgeLastTickMaxPhaseCode",
            "geckoBridgeLastTickMaxPhaseDurationMs",
            "geckoBridgeLastTickScanNodes",
            "geckoAudioQueryTickDurationMs",
            "geckoAudioQueryTickTailDurationMs",
            "geckoAudioQueryTickMaxPhaseCode",
            "geckoAudioQueryTickMaxPhaseDurationMs",
            "geckoAudioQueryTickScanNodes",
            "geckoStartupObserverTickCount",
            "geckoStartupObserverTotalDurationMs",
            "geckoStartupObserverMaxTickDurationMs",
            "geckoStartupResourceObservationStatus",
            "geckoStartupResourceCount",
            "geckoStartupResourceMaxDurationMs",
            "geckoStartupResourceMaxResponseWaitMs",
            "geckoStartupResourceMaxDownloadMs",
            "geckoStartupResourceDetailedCount",
            "geckoAudioQueryObservedWorkCount",
            "geckoAudioQueryObservedWorkTotalMs",
            "geckoAudioQueryObservedWorkMaxMs",
            "geckoAudioQueryObservedWorkMaxPhaseCode",
            "geckoAudioQueryObservedWorkMaxPhaseMs",
            "geckoAudioQueryObservedWorkMaxScanNodes",
            "geckoStartupResourceScannedCount",
            "geckoStartupResourceFilteredCount",
            "geckoStartupResourceMaxStartMs",
            "geckoStartupResourceMaxEndMs",
            "geckoStartupResourceMaxInitiatorCode",
        )

        assertEquals(22, DIAGNOSTIC_SCHEMA_VERSION)
        val currentExpected = expected + setOf(
            "geckoAudioQueryJsTickCount",
            "geckoAudioQueryMaxJsTickGapMs",
            "geckoAudioRecoveryCount",
            "geckoAudioRetryRemainingMs",
            "geckoAudioFirstFaultSeq",
            "geckoAudioFirstFaultEpoch",
            "geckoAudioFirstFaultNode",
            "geckoAudioFirstFaultStartMs",
            "geckoAudioFirstFaultSyncCallMs",
            "geckoAudioFirstFaultReactionElapsedMs",
            "geckoAudioFirstFaultTimeoutLateMs",
            "geckoAudioFirstFaultJsTickCount",
            "geckoAudioFirstFaultMaxJsTickGapMs",
            "geckoCaptureSequence",
            "geckoCaptureApiCallMs",
            "geckoCaptureIssueToListenerMs",
            "geckoCaptureClassifyMs",
            "geckoCapturePostLagMs",
            "geckoBridgePostLagMs",
            "geckoAudioFirstFaultState",
            "geckoAudioFirstFaultDisposition",
            "geckoAudioFirstFaultClockStatus",
        ) + "visualSampleBlockedReason"
        assertEquals(currentExpected, fields.keys)
        assertEquals(currentExpected + setOf(
            "schemaVersion", "reportId", "reason", "capturedAtMs", "appVersionName", "appVersionCode",
            "deviceManufacturer", "deviceModel", "deviceApiLevel", "deviceInstallId", "deviceLabel",
            "deviceCpuAbi", "deviceTotalRamMb", "displayWidth", "displayHeight", "channelId", "provider",
            "sessionId", "lifecycle", "closedAtMs", "fragmentSequence", "fragmentStartedElapsedMs",
            "fragmentEndedElapsedMs", "app", "device", "display", "runtime", "libraries",
            "decoderCapabilities", "samples", "audioEncodingMode", "audioTunneling",
            "audioTrackPositionFrames", "audioTimestampAvailable", "audioOutputChannelCount",
        ), DIAGNOSTIC_SERIALIZED_KEYS)
        val serialized = fields.toString().lowercase()
        for (forbidden in listOf("https://", "token", "cookie", "ssid", "bssid", "macaddress", "rawlog")) {
            assertFalse(forbidden, serialized.contains(forbidden))
        }

        assertEquals("NOT_APPLICABLE", fields["geckoAudioClockStatus"])
        assertEquals(-1L, fields["geckoAudioClockUs"])
        assertEquals(false, fields["mirrorPlayerCreated"])
        assertThrows(IllegalArgumentException::class.java) {
            DiagnosticPlaybackValues(sourceHash = "https://private.example/live")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DiagnosticPlaybackValues(recoveryReason = "writer free text")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DiagnosticPlaybackValues(prefetchOutcome = "MAYBE")
        }
    }

    @Test
    fun playerErrorIsSerializableWithoutFreeText() {
        val fields = DiagnosticLogEntry(
            DiagnosticEntryKind.PLAYBACK_FAULT,
            3,
            DiagnosticPlaybackValues(errorCode = 2_004),
        ).toSerializableFields()

        assertEquals(2_004, fields["errorCode"])
        assertFalse(fields.keys.any { it.contains("message", ignoreCase = true) ||
            it.contains("cause", ignoreCase = true) })
    }
}
