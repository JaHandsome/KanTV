package com.kantv.app.diagnostics

import androidx.work.ExistingWorkPolicy
import com.kantv.app.catalog.FeedbackEngine
import com.kantv.app.catalog.FeedbackFailReason
import com.kantv.app.catalog.FeedbackOutcome
import com.kantv.app.catalog.FakeSharedPreferences
import com.kantv.app.catalog.HubClientIdentity
import com.kantv.app.catalog.HubNotice
import com.kantv.app.playback.FakeEngine
import com.kantv.app.playback.FakeScheduler
import com.kantv.app.playback.HlsRangePolicy
import com.kantv.app.playback.PlaybackAttemptMetrics
import com.kantv.app.playback.PlaybackCoordinator
import com.kantv.app.playback.PlaybackSwitchReason
import com.kantv.app.playback.PlaybackTechnicalUpdate
import com.kantv.app.playback.RecoveryPolicy
import com.kantv.app.playback.weakHlsLiveConfiguration
import com.kantv.app.playback.PlaybackErrorKind
import com.kantv.app.playback.PlaybackEvent
import com.kantv.app.playback.PlaybackRequest
import com.kantv.app.playback.PlaybackUiState
import com.kantv.app.playback.PlaybackRoute
import com.kantv.app.recordNativeFailure
import com.kantv.app.startedFeedbackRequest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 契约 §4 的回流：序列化正确性、节流、以及**脱敏**（上报体不含原始 URL）。
 */
class PlaybackFeedbackTest {
    private val queue = PlaybackFeedbackQueue(InMemoryFeedbackQueuePersistence())

    private fun playing(firstFrameMs: Long = 1_000L) = PlaybackFeedbackCollector(nowMs = { 0L }).apply {
        begin(session(), nowMs = 0L)
        onFirstFrame(nowMs = firstFrameMs)
    }

    private val identity = HubClientIdentity(client = "kantv", app = "0.1.8", device = "tcl-q10m-pro")
    private val urlKey = "0123456789abcdef0123456789abcdef01234567"

    @Test fun feedbackFromAnOldHubCannotBeDrainedByANewlyPairedEndpoint() {
        val bundled = "http://default.lan"
        val first = "https://first.example.invalid"
        val second = "https://second.example.invalid"
        val firstQueue = HubFeedbackQueues.preferencesName(first, bundled)
        assertEquals("hub_feedback", HubFeedbackQueues.preferencesName(bundled, bundled))
        assertEquals(firstQueue, HubFeedbackQueues.preferencesName("$first/", bundled))
        assertFalse(firstQueue.contains("first.example.invalid"))
        assertFalse(firstQueue == HubFeedbackQueues.preferencesName(second, bundled))
        assertFalse(firstQueue == HubFeedbackQueues.preferencesName(bundled, bundled))
    }

    // ---------- 采集 ----------

    @Test fun attemptMetricsRoundTripWithIdenticalOmissionAndPrivacyRules() {
        val item = result().copy(
            rebuffers = 3, rebufferMs = 2_700, rangeMode = "dual", rangeRateLimited = true,
            weakLiveOffsetMs = 15_000, droppedFrames = 12, switchReason = "stall_backup_timeout",
        )
        val expected = mapOf(
            "rebuffers" to 3, "rebuffer_ms" to 2700, "range_mode" to "dual", "range_rate_limited" to true,
            "weak_live_offset_ms" to 15000, "dropped_frames" to 12, "switch_reason" to "stall_backup_timeout",
        )
        fun rows(value: PlaybackFeedbackResult) = listOf(
            org.json.JSONArray(FeedbackQueueCodec.encode(listOf(value))).getJSONObject(0),
            org.json.JSONObject(encodeResult(value)).getJSONArray("results").getJSONObject(0),
        )
        for (row in rows(item)) {
            expected.forEach { (name, value) -> assertEquals(name, value, row.get(name)) }
            assertTrue(row.toString().length < 4000)
        }
        assertEquals(listOf(item), FeedbackQueueCodec.decode(FeedbackQueueCodec.encode(listOf(item))))
        val invalid = result().copy(
            rebuffers = 0, rebufferMs = 0, weakLiveOffsetMs = 0, droppedFrames = 0,
            rangeMode = "https://stream.invalid/path?q=secret", switchReason = "Authorization: Bearer private",
        )
        for (row in rows(result()) + rows(invalid)) expected.keys.forEach { assertFalse(it, row.has(it)) }
        for (json in listOf(encodeResult(invalid), FeedbackQueueCodec.encode(listOf(invalid)))) {
            for (text in listOf("http", "stream.invalid", "?q", "secret", "Authorization", "Bearer", "private")) {
                assertFalse(text, json.contains(text, ignoreCase = true))
            }
        }
    }

    @Test fun legacyQueueEntriesWithoutAttemptKeysSurviveMixedBatches() {
        val old = """{"channel_id":"old","url_key":"$urlKey","outcome":"ok","route":"hls-ts","engine":"media3"}"""
        val batch = FeedbackQueueCodec.decode("""[$old,$old]""")
        assertEquals(2, batch.size)
        assertEquals("old", batch.first().channelId)
        val modern = result().copy(droppedFrames = 8)
        val mixed = batch + modern
        assertEquals(mixed, FeedbackQueueCodec.decode(FeedbackQueueCodec.encode(mixed)))
        for (row in batch) {
            assertNull(row.rangeMode)
            assertFalse(row.rangeRateLimited)
            assertNull(row.switchReason)
            assertNull(row.droppedFrames)
            assertNull(row.rebuffers)
            assertNull(row.rebufferMs)
            assertNull(row.weakLiveOffsetMs)
        }
    }

    @Test fun opensIsolateLateCallbacksButLeaveSessionOutcomeIntact() {
        val collector = playing()
        val old = PlaybackAttemptMetrics(7, 1, 12_000)
        collector.onAttemptStarted(old)
        repeat(5) { collector.onRebufferCounted(800) }
        collector.onSwitchReason(PlaybackSwitchReason.PLAYER_ERROR)
        val current = PlaybackAttemptMetrics(7, 2)
        collector.onAttemptStarted(current)
        old.onRangeMode(HlsRangePolicy.Mode.DUAL)
        old.onRateLimited()
        old.onDroppedFrames(7, 1, 32)
        current.onDroppedFrames(6, 2, 21)
        current.onDroppedFrames(7, 1, 43)
        val row = checkNotNull(collector.finish(30_000))
        assertEquals(FeedbackOutcome.PARTIAL, row.outcome)
        assertNull(row.rangeMode)
        assertNull(row.weakLiveOffsetMs)
        assertNull(row.rebuffers)
        assertNull(row.rebufferMs)
        assertNull(row.droppedFrames)
        assertFalse(row.rangeRateLimited)
        assertNull(row.switchReason)
    }

    @Test fun activeAttemptReportsPeakRangeModeWeakTargetAndDroppedFrameBatches() {
        val collector = playing()
        val offset = checkNotNull(weakHlsLiveConfiguration(20_000, 6_000)).targetOffsetMs
        val metrics = PlaybackAttemptMetrics(4, 2, offset)
        collector.onAttemptStarted(metrics)
        val policy = HlsRangePolicy(metrics)
        assertEquals("single", metrics.rangeMode)
        repeat(2) { policy.complete(HlsRangePolicy.Mode.SINGLE, 5000, 5000, 4500, 0) }
        assertEquals("probing", metrics.rangeMode)
        repeat(2) { policy.complete(HlsRangePolicy.Mode.PROBING, 5000, 3500, 3000, 0) }
        assertEquals("dual", metrics.rangeMode)
        policy.coolDownUntil(100)
        policy.modeAt(101)
        assertFalse(metrics.rangeRateLimited)
        metrics.onRateLimited()
        metrics.onDroppedFrames(4, 2, 3)
        metrics.onDroppedFrames(4, 2, 5)
        collector.onRebufferCounted(700)
        collector.onRebufferCounted(900)
        val row = checkNotNull(collector.finish(30_000))
        assertEquals("dual", row.rangeMode)
        assertTrue(row.rangeRateLimited)
        assertEquals(12_000L, row.weakLiveOffsetMs)
        assertEquals(8, row.droppedFrames)
        assertEquals(2, row.rebuffers)
        assertEquals(1_600L, row.rebufferMs)
        assertNull(row.switchReason)
    }

    @Test fun coordinatorReportsTheTriggerBeforeBackupOrTerminalSettlement() {
        for (reason in PlaybackSwitchReason.entries) {
            val engine = FakeEngine()
            val scheduler = FakeScheduler()
            var now = 0L
            val collector = PlaybackFeedbackCollector(nowMs = { now })
            var settled: PlaybackFeedbackResult? = null
            fun settle(kind: PlaybackErrorKind) {
                collector.recordNativeFailure(kind)
                settled = collector.finish()
            }
            val coordinator = PlaybackCoordinator(
                engineFactory = { engine }, scheduler = scheduler, elapsedRealtimeMs = { now },
                policy = RecoveryPolicy(maxAutomaticReopens = 0),
                onStateChanged = { if (it is PlaybackUiState.Failed) settle(it.kind) },
                onFirstFrame = { collector.onFirstFrame() },
                onRebufferCounted = collector::onRebufferCounted,
                onFeedbackAttempt = { _, metrics -> collector.onAttemptStarted(metrics) },
                onSwitchReason = collector::onSwitchReason,
                onNativeSourceFailed = { _, kind -> settle(kind) },
                onActiveSourceChanged = { if (settled == null) settled = collector.finish() },
            )
            val primary = PlaybackRequest("ch", "https://fixture.invalid/live")
            val last = reason == PlaybackSwitchReason.STALL_LAST_TIMEOUT || reason == PlaybackSwitchReason.PLAYER_ERROR
            coordinator.select(if (last) listOf(primary) else listOf(primary, primary.copy(uri = "backup")))
            val id = engine.lastSession
            collector.begin(session())
            val metrics = PlaybackAttemptMetrics(id, 1)
            engine.emit(PlaybackEvent.Technical(id, PlaybackTechnicalUpdate.AttemptStarted(metrics)))
            engine.emit(PlaybackEvent.Technical(id + 1, PlaybackTechnicalUpdate.AttemptStarted(PlaybackAttemptMetrics(id + 1, 2))))
            metrics.onDroppedFrames(id, 1, 2)
            if (reason != PlaybackSwitchReason.FIRST_FRAME_TIMEOUT) engine.emit(PlaybackEvent.FirstFrame(id))
            when (reason) {
                PlaybackSwitchReason.STALL_BACKUP_TIMEOUT, PlaybackSwitchReason.STALL_LAST_TIMEOUT -> {
                    engine.emit(PlaybackEvent.Loading(id))
                    now = if (last) 25_000 else 12_000
                    scheduler.runNextWithDelay(now)
                }
                PlaybackSwitchReason.FIRST_FRAME_TIMEOUT -> scheduler.runNextWithDelay(5_500)
                PlaybackSwitchReason.FRAME_FREEZE -> {
                    now = 15_000
                    scheduler.runNextWithDelay(6_000)
                }
                PlaybackSwitchReason.REBUFFER_UNSTABLE -> {
                    now = 10_000
                    engine.emit(PlaybackEvent.Loading(id))
                    now += 12_000
                    engine.emit(PlaybackEvent.Ready(id))
                }
                PlaybackSwitchReason.ENDED -> engine.emit(PlaybackEvent.Ended(id))
                PlaybackSwitchReason.BEHIND_LIVE_WINDOW ->
                    engine.emit(PlaybackEvent.Error(id, PlaybackErrorKind.BEHIND_LIVE_WINDOW, 1002))
                PlaybackSwitchReason.PLAYER_ERROR ->
                    engine.emit(PlaybackEvent.Error(id, PlaybackErrorKind.AUTHORIZATION, 403))
                PlaybackSwitchReason.MANUAL_SWITCH -> assertTrue(coordinator.switchToNextSource())
            }
            assertEquals(reason.code, reason.code, settled?.switchReason)
            assertEquals(2, settled?.droppedFrames)
            if (reason == PlaybackSwitchReason.REBUFFER_UNSTABLE) assertEquals(12_000L, settled?.rebufferMs)
        }
    }

    @Test fun nullIdentifiersInPersistedFeedbackAreNotUploadedAsStrings() {
        val missing = org.json.JSONObject.NULL
        val result = org.json.JSONObject().put("channel_id", missing).put("url_key", urlKey).put("outcome", "ok")
        val notice = org.json.JSONObject().put("code", missing)
        assertTrue(FeedbackQueueCodec.decode(org.json.JSONArray().put(result).toString()).isEmpty())
        assertTrue(FeedbackNoticeCodec.decode(org.json.JSONArray().put(notice).toString()).isEmpty())
    }

    @Test fun permanentlyRejectedHeadDoesNotDelayThePartialTail() {
        val queues = HubFeedbackQueues(FakeSharedPreferences())
        repeat(FeedbackThrottlePolicy.BATCH_MAX_RESULTS + 1) { queues.results.enqueue(result()) }
        val transport = object : FeedbackTransport {
            var calls = 0
            override fun post(uri: String, token: String, body: String) =
                FeedbackHttpResponse(if (++calls == 1) 422 else 202, "")
        }
        val outcome = uploader(transport, VALID_TOKEN).drain(queues.results, queues.notices)
        assertEquals(FeedbackFlushOutcome.Uploaded(1, 0), outcome)
        assertEquals(2, transport.calls)
        assertEquals(0, queues.results.size())
    }

    @Test fun onlyActiveNativeRoutesStartFeedback() {
        val coordinator = PlaybackCoordinator(
            engineFactory = { FakeEngine() },
            scheduler = FakeScheduler(),
            elapsedRealtimeMs = { 0L },
            onStateChanged = {},
            onFirstFrame = {},
        )
        val native = PlaybackRequest("ch", "https://fixture.invalid/a", hubUrlKey = urlKey)
        val started = coordinator.selectRoute(PlaybackRoute("ch", listOf(native)))
        assertEquals(native, coordinator.startedFeedbackRequest(started))
        val pending = coordinator.beginSelection("ch")
        val retired = native.copy(uri = "https://www.yangshipin.cn/tv/home")
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            coordinator.selectRequests(pending, listOf(retired))
        }
        assertNull(coordinator.activeRequest())
        assertNull(coordinator.startedFeedbackRequest(started))
        val newer = requireNotNull(coordinator.selectRequests(pending, listOf(native)))
        assertNull(coordinator.startedFeedbackRequest(started))
        assertEquals(native, coordinator.startedFeedbackRequest(newer))
        coordinator.stop()
        assertNull(coordinator.startedFeedbackRequest(newer))
    }

    @Test fun clockCorrectionChangesNeitherDurationsNorTheStartTimestamp() {
        var elapsed = 200L
        var wall = 86_400_000L
        val collector = PlaybackFeedbackCollector(
            nowMs = { elapsed },
            zoneOffsetMinutes = { 0 },
            wallClockMs = { wall },
        )
        collector.begin(session())
        wall = 0L
        elapsed += 1_500L
        collector.onFirstFrame()
        collector.onStallStarted()
        elapsed += 7_000L
        collector.onStallEnded()
        collector.onWatchingStopped()
        elapsed += 3_000L
        val result = requireNotNull(collector.finish())
        assertEquals("1970-01-02T00:00:00+00:00", result.observedAt)
        assertEquals(1_500L, result.firstFrameMs)
        assertEquals(7L, result.stallSeconds)
        assertEquals(7L, result.freezeSeconds)
        assertEquals(8L, result.activeSeconds)
        assertEquals(11L, result.playSeconds)
    }

    @Test fun tokenlessBuildNeverOpensTheFeedbackQueuesForWriting() {
        for (token in listOf("", "short")) {
            assertNull(HubFeedbackQueues.configured(token) { error("must not open preferences") })
        }
        val queues = HubFeedbackQueues(FakeSharedPreferences())
        assertEquals(queues, HubFeedbackQueues.configured(VALID_TOKEN) { queues })
    }

    @Test fun offlineTokenClearRemovesBothQueuesWithoutAcknowledgingLaterItems() {
        val prefs = FakeSharedPreferences()
        val queues = HubFeedbackQueues(prefs)
        queues.results.enqueue(result())
        queues.notices.enqueue(HubNotice("old", "first"))
        val sentResults = queues.results.batch()
        val sentNotices = queues.notices.batch()
        queues.results.clear()
        queues.notices.clear()
        val empty = HubFeedbackQueues(prefs)
        assertEquals(0, empty.results.size())
        assertEquals(0, empty.notices.size())
        queues.results.enqueue(result())
        queues.notices.enqueue(HubNotice("new", "second"))
        queues.results.acknowledge(sentResults)
        queues.notices.acknowledge(sentNotices)
        val restored = HubFeedbackQueues(prefs)
        assertEquals(listOf(result()), restored.results.pending())
        assertEquals(listOf(HubNotice("new", "second")), restored.notices.pending())
    }

    @Test fun overflowDuringPostDoesNotAcknowledgeNewArrivals() {
        val prefs = FakeSharedPreferences()
        val results = List(PlaybackFeedbackQueue.CAPACITY + 1) { result().copy(channelId = "$it") }
        val notices = List(FeedbackNoticeQueue.CAPACITY + 1) { HubNotice("test", "$it") }
        prefs.edit().putString("pending_results", FeedbackQueueCodec.encode(results))
            .putString("pending_notices", FeedbackNoticeCodec.encode(notices)).apply()
        val queues = HubFeedbackQueues(prefs)
        assertEquals(results.drop(1), queues.results.pending())
        assertEquals(notices.drop(1), queues.notices.pending())
        val transport = object : FeedbackTransport {
            override fun post(uri: String, token: String, body: String): FeedbackHttpResponse {
                queues.results.enqueue(results[1])
                queues.notices.enqueue(notices[0])
                return FeedbackHttpResponse(202, "")
            }
        }
        uploader(transport, VALID_TOKEN).flush(queues.results, queues.notices)
        val restored = HubFeedbackQueues(prefs)
        assertEquals(results.drop(1 + FeedbackThrottlePolicy.BATCH_MAX_RESULTS) + results[1], restored.results.pending())
        assertEquals(notices.drop(1 + FeedbackThrottlePolicy.BATCH_MAX_NOTICES) + notices[0], restored.notices.pending())
    }

    @Test fun onlyPermanentPayloadErrorsDiscardBothSentPrefixes() {
        for (code in listOf(400, 413, 422, 401, 403, 408, 429, 500)) {
            val queues = HubFeedbackQueues(FakeSharedPreferences())
            repeat(FeedbackThrottlePolicy.BATCH_MAX_RESULTS) { queues.results.enqueue(result()) }
            queues.results.enqueue(result().copy(channelId = "tail"))
            queues.notices.enqueue(HubNotice("test", "notice"))
            val outcome = uploader(RecordingTransport(code), VALID_TOKEN).flush(queues.results, queues.notices)
            if (code in listOf(400, 413, 422)) {
                assertEquals(FeedbackFlushOutcome.Dropped("HTTP_$code"), outcome)
                assertEquals("tail", queues.results.pending().single().channelId)
                assertEquals(0, queues.notices.size())
            } else {
                assertEquals(FeedbackFlushOutcome.Rejected("HTTP_$code"), outcome)
                assertEquals(FeedbackThrottlePolicy.BATCH_MAX_RESULTS + 1, queues.results.size())
                assertEquals(1, queues.notices.size())
            }
        }
    }

    @Test fun backupFirstFrameCannotTurnFailedHubNativeSourceIntoSuccess() {
        val engine = FakeEngine()
        val collector = PlaybackFeedbackCollector(nowMs = { 1_000L })
        val records = mutableListOf<PlaybackFeedbackResult>()
        val key = session()
        val channel = requireNotNull(key.channelId)
        val native = PlaybackRequest(channel, "https://example.invalid/live", hubUrlKey = urlKey, hubRoute = key.route)
        val backup = PlaybackRequest(channel, "https://example.invalid/backup")
        fun finish() {
            collector.finish()?.let(records::add)
        }
        val coordinator = PlaybackCoordinator(
            engineFactory = { engine }, scheduler = FakeScheduler(),
            elapsedRealtimeMs = { 0L },
            onStateChanged = { if (it == PlaybackUiState.Idle) finish() },
            onFirstFrame = { collector.onFirstFrame() },
            onNativeSourceFailed = { request, kind ->
                assertEquals(native, request)
                collector.recordNativeFailure(kind)
                finish()
            },
        )
        coordinator.select(listOf(native, backup))
        collector.begin(key)
        engine.emit(PlaybackEvent.Error(engine.lastSession, PlaybackErrorKind.AUTHORIZATION, 403))
        assertEquals(FeedbackFailReason.HTTP_403, records.single().failReason)
        collector.onFirstFrame()
        coordinator.stop()

        val result = records.single()
        assertEquals(urlKey, result.urlKey)
        assertEquals(FeedbackEngine.MEDIA3, result.engine)
        assertEquals(FeedbackOutcome.FAIL, result.outcome)
        assertEquals(FeedbackFailReason.HTTP_403, result.failReason)
        assertNull(result.firstFrameMs)
    }

    @Test fun `attributed session with a first frame is reported as ok`() {
        val collector = PlaybackFeedbackCollector(nowMs = { 0L }, zoneOffsetMinutes = { 480 })
        collector.begin(session(), nowMs = 1_000L)
        collector.onFirstFrame(nowMs = 2_820L)
        val result = requireNotNull(collector.finish(nowMs = 301_000L))
        assertEquals(FeedbackOutcome.OK, result.outcome)
        assertEquals(1_820L, result.firstFrameMs)
        assertEquals(300L, result.playSeconds)
        assertEquals(0, result.stalls)
        assertNull(result.failReason)
        assertEquals("無線新聞台", result.channelId)
    }

    @Test fun `stalls without failure are reported as partial`() {
        val collector = playing()
        collector.onStallStarted(nowMs = 10_000L)
        collector.onStallEnded(nowMs = 13_000L)
        val result = requireNotNull(collector.finish(nowMs = 60_000L))
        assertEquals(FeedbackOutcome.PARTIAL, result.outcome)
        assertEquals(1, result.stalls)
        assertEquals(3L, result.stallSeconds)
    }

    // ---------- 反复短缓冲（2026-09-24 极光盒子实例：报成 ok 的盲区） ----------
    // 现场节奏：每 15~20 秒缓冲一次、每次 1.5~2.5 秒；每次都能自行恢复，
    // 因此既没有恢复动作（stalls=0），单段也够不到 6 秒冻结阈值。

    @Test fun `repeated short rebuffers are never reported as ok`() {
        val collector = playing(firstFrameMs = 2_000L)
        var t = 2_000L
        while (t < 600_000L) {            // 10 分钟：约 35 次 2 秒级缓冲
            collector.onRebufferCounted(2_000L)
            t += 17_000L
        }
        val result = requireNotNull(collector.finish(nowMs = t))
        assertEquals(FeedbackOutcome.PARTIAL, result.outcome)
        assertNull(result.failReason)
        assertEquals(2_000L, result.firstFrameMs)
    }

    @Test fun `rebuffer count alone can make the outcome partial`() {
        val collector = playing()
        repeat(PlaybackFeedbackCollector.REBUFFER_COUNT_LIMIT - 1) { collector.onRebufferCounted(1_000L) }
        assertEquals(
            "第 5 次之前不该改判",
            FeedbackOutcome.OK,
            requireNotNull(collector.finish(nowMs = 60_000L)).outcome,
        )

        val collector2 = PlaybackFeedbackCollector(nowMs = { 0L })
        collector2.begin(session(), nowMs = 0L)
        collector2.onFirstFrame(nowMs = 1_000L)
        repeat(PlaybackFeedbackCollector.REBUFFER_COUNT_LIMIT) { collector2.onRebufferCounted(1_000L) }
        assertEquals(FeedbackOutcome.PARTIAL, requireNotNull(collector2.finish(nowMs = 60_000L)).outcome)
    }

    @Test fun `rebuffer duration alone can make the outcome partial`() {
        val collector = playing()
        // 次数没到门槛，累计时长到了：4 × 6 秒 = 24 秒 ≥ 20 秒
        repeat(4) { collector.onRebufferCounted(6_000L) }
        val result = requireNotNull(collector.finish(nowMs = 300_000L))
        assertEquals(FeedbackOutcome.PARTIAL, result.outcome)
    }

    @Test fun `a few isolated rebuffers stay ok`() {
        val collector = playing()
        repeat(3) { collector.onRebufferCounted(2_000L) }     // 3 次、共 6 秒
        val result = requireNotNull(collector.finish(nowMs = 1_800_000L))
        assertEquals(FeedbackOutcome.OK, result.outcome)
    }

    @Test fun `repeated rebuffers add exactly two wire fields and leave the stall counters alone`() {
        val collector = playing()
        repeat(9) { collector.onRebufferCounted(2_000L) }
        val result = requireNotNull(collector.finish(nowMs = 200_000L))
        assertEquals(FeedbackOutcome.PARTIAL, result.outcome)
        // 契约 §4 仅增加短缓冲次数与总时长，不改写既有停帧字段。
        assertEquals(0, result.stalls)
        assertEquals(0L, result.stallSeconds)
        val body = FeedbackPayloadEncoder.encode(
            session = "s", client = "kantv", app = "0.2.21", deviceModel = "tcl",
            androidApi = 34, abi = "arm64-v8a", reportedAt = "now", results = listOf(result),
        )
        assertTrue(body.contains("\"outcome\":\"partial\""))
        assertTrue(body.contains("\"stalls\":0"))
        val row = org.json.JSONObject(body).getJSONArray("results").getJSONObject(0)
        assertEquals(9, row.getInt("rebuffers"))
        assertEquals(18_000L, row.getLong("rebuffer_ms"))
        assertEquals(0L, row.getLong("stall_seconds"))
        val allowed = setOf("rebuffers", "rebuffer_ms")
        assertFalse(row.keys().asSequence().any { "rebuffer" in it && it !in allowed })
        val original = org.json.JSONObject(encodeResult(result.copy(rebuffers = null, rebufferMs = null)))
            .getJSONArray("results").getJSONObject(0)
        assertFalse(original.toString().contains("rebuffer"))
        assertEquals(original.keys().asSequence().toSet() + allowed, row.keys().asSequence().toSet())
    }

    @Test fun `a failure outranks a rebuffering session`() {
        val collector = playing()
        repeat(8) { collector.onRebufferCounted(2_000L) }
        collector.onFailure(FeedbackFailReason.NETWORK, nowMs = 100_000L)
        val result = requireNotNull(collector.finish(nowMs = 100_000L))
        assertEquals(FeedbackOutcome.FAIL, result.outcome)
        assertEquals(FeedbackFailReason.NETWORK, result.failReason)
    }

    @Test fun `rebuffer counters belong to one attachment only`() {
        val collector = playing(firstFrameMs = 0L)
        repeat(5) { collector.onRebufferCounted(4_000L) }      // 5 次、共 20 秒 → 两条门槛都到
        assertEquals(FeedbackOutcome.PARTIAL, requireNotNull(collector.finish(nowMs = 60_000L)).outcome)

        // 换线：上一条线的缓冲不能把新线路判成 partial。
        collector.begin(session().copy(urlKey = "aa" + urlKey.drop(2)), nowMs = 60_000L)
        collector.onFirstFrame(nowMs = 61_000L)
        val second = requireNotNull(collector.finish(nowMs = 120_000L))
        assertEquals(FeedbackOutcome.OK, second.outcome)
    }

    @Test fun `a failure is reported with a fixed reason`() {
        val collector = PlaybackFeedbackCollector(nowMs = { 0L })
        collector.begin(session(), nowMs = 0L)
        collector.onFailure(FeedbackFailReason.DRM_ERROR, nowMs = 5_000L)
        val result = requireNotNull(collector.finish(nowMs = 5_000L))
        assertEquals(FeedbackOutcome.FAIL, result.outcome)
        assertEquals(FeedbackFailReason.DRM_ERROR, result.failReason)
    }

    @Test fun `unattributed channel is never reported`() {
        val collector = PlaybackFeedbackCollector(nowMs = { 0L })
        collector.begin(session().copy(channelId = null), nowMs = 0L)
        collector.onFirstFrame(nowMs = 1_000L)
        assertNull(collector.finish(nowMs = 2_000L))
        collector.begin(session().copy(channelId = "  "), nowMs = 0L)
        assertNull(collector.finish(nowMs = 1_000L))
    }

    @Test fun `session without url key is never reported`() {
        val collector = PlaybackFeedbackCollector(nowMs = { 0L })
        collector.begin(session().copy(urlKey = ""), nowMs = 0L)
        assertNull(collector.finish(nowMs = 1_000L))
    }

    @Test fun `finish is idempotent`() {
        val collector = playing(firstFrameMs = 500L)
        assertEquals(1, listOfNotNull(collector.finish(nowMs = 1_000L)).size)
        assertNull(collector.finish(nowMs = 2_000L))
    }

    // ---------- 序列化与脱敏 ----------

    @Test fun `collector schema constant tracks the build config value`() {
        // 纯模块常量必须与 BuildConfig.HUB_SCHEMA 保持一致（hub_schema 2 = v1.1 语义）
        assertEquals(com.kantv.app.BuildConfig.HUB_SCHEMA, FeedbackPayloadEncoder.HUB_SCHEMA)
        assertEquals(2, FeedbackPayloadEncoder.HUB_SCHEMA)
    }

    @Test fun `payload matches the contract field names`() {
        val body = encodeResult(session = "11111111-2222-3333-4444-555555555555", reportedAt = "2026-09-11T19:05:00+08:00")
        listOf(
            "\"hub_schema\":${FeedbackPayloadEncoder.HUB_SCHEMA}", "\"client\":\"kantv\"", "\"app\":\"0.1.8\"",
            "\"model\":\"tcl-q10m-pro\"", "\"android_api\":30", "\"abi\":\"arm64-v8a\"",
            "\"session\":\"11111111-2222-3333-4444-555555555555\"",
            "\"reported_at\":\"2026-09-11T19:05:00+08:00\"",
            "\"channel_id\":\"無線新聞台\"", "\"url_key\":\"$urlKey\"",
            "\"route\":\"hls-ts\"", "\"outcome\":\"ok\"", "\"engine\":\"media3\"",
            "\"first_frame_ms\":1820", "\"stalls\":0", "\"stall_seconds\":0", "\"play_seconds\":300",
            "\"fail_reason\":null", "\"observed_at\":\"2026-09-11T19:00:00+08:00\"",
        ).forEach { fragment -> assertTrue("缺少 $fragment", body.contains(fragment)) }
    }

    @Test fun `payload never contains a raw url, headers or credentials`() {
        val body = encodeResult(reportedAt = "2026-09-11T19:05:00+08:00")
        for (forbidden in listOf(
            "http://", "https://", ".m3u8", ".mpd", "token", "Authorization", "Bearer", "Referer", "User-Agent",
        )) {
            assertFalse(forbidden, body.contains(forbidden))
        }
        // url_key 是唯一与线路有关的字段，且必须是 40 位小写十六进制哈希
        assertTrue(body.contains(urlKey))
    }

    @Test fun `fail reason uses the contract vocabulary`() {
        val body = encodeResult(result().copy(outcome = FeedbackOutcome.FAIL, failReason = FeedbackFailReason.HTTP_403))
        assertTrue(body.contains("\"outcome\":\"fail\""))
        assertTrue(body.contains("\"fail_reason\":\"http_403\""))
    }

    @Test fun `timestamps are rendered with an explicit offset`() {
        assertEquals("1970-01-01T00:00:00+00:00", HubTimestamps.iso8601(0L, 0))
        assertEquals("1970-01-01T08:00:00+08:00", HubTimestamps.iso8601(0L, 480))
        assertEquals("1969-12-31T16:00:00-08:00", HubTimestamps.iso8601(0L, -480))
    }

    // ---------- 节流 ----------

    @Test fun `failure is flushed immediately`() {
        assertTrue(FeedbackThrottlePolicy.shouldFlushNow(immediate = true, pendingCount = 1, lastFlushAtMs = 0L, nowMs = 1L))
        // 只有 notice、没有 result 时同样必须立即发
        assertTrue(FeedbackThrottlePolicy.shouldFlushNow(immediate = true, pendingCount = 0, lastFlushAtMs = 0L, nowMs = 1L))
    }

    @Test fun `successful results are aggregated until the batch limit or interval`() {
        assertTrue(FeedbackThrottlePolicy.shouldFlushNow(false, FeedbackThrottlePolicy.BATCH_MAX_RESULTS, 1L, 2L))
        assertFalse(FeedbackThrottlePolicy.shouldFlushNow(false, 1, lastFlushAtMs = 1_000L, nowMs = 2_000L))
        assertTrue(
            FeedbackThrottlePolicy.shouldFlushNow(
                false,
                1,
                lastFlushAtMs = 1_000L,
                nowMs = 1_000L + FeedbackThrottlePolicy.BATCH_INTERVAL_MS,
            ),
        )
        assertFalse(FeedbackThrottlePolicy.shouldFlushNow(false, 0, 0L, 0L))
    }

    // ---------- 队列与上报 ----------

    @Test fun `queue round trips and flags failures`() {
        queue.enqueue(result())
        queue.enqueue(result().copy(outcome = FeedbackOutcome.FAIL, failReason = FeedbackFailReason.NETWORK))
        assertEquals(2, queue.size())
        assertTrue(queue.hasPendingFailure())
        queue.acknowledge(queue.batch())
        assertEquals(0, queue.size())
        assertFalse(queue.hasPendingFailure())
    }

    @Test fun `queue persists across instances`() {
        val persistence = InMemoryFeedbackQueuePersistence()
        PlaybackFeedbackQueue(persistence).enqueue(result())
        val reloaded = PlaybackFeedbackQueue(persistence)
        assertEquals(1, reloaded.size())
        assertEquals(urlKey, reloaded.pending().single().urlKey)
        assertEquals(FeedbackOutcome.OK, reloaded.pending().single().outcome)
    }

    @Test fun `invalid token skips the upload and keeps the queue`() {
        queue.enqueue(result())
        val transport = RecordingTransport(202)
        val outcome = uploader(transport, token = "short").flush(queue, force = true)
        assertTrue(outcome is FeedbackFlushOutcome.Skipped)
        assertEquals(1, queue.size())
        assertEquals(0, transport.calls)
    }

    @Test fun `accepted response drains the batch`() {
        queue.enqueue(result())
        queue.enqueue(result())
        val transport = RecordingTransport(202)
        val outcome = uploader(transport, token = VALID_TOKEN).flush(queue, force = true)
        assertEquals(FeedbackFlushOutcome.Uploaded(2, 0), outcome)
        assertEquals(0, queue.size())
    }

    @Test fun `rejected response keeps the batch for retry`() {
        queue.enqueue(result())
        val transport = RecordingTransport(500)
        val outcome = uploader(transport, token = VALID_TOKEN).flush(queue, force = true)
        assertEquals(FeedbackFlushOutcome.Rejected("HTTP_500"), outcome)
        assertEquals(1, queue.size())
    }

    @Test fun `throttled upload does not touch the network`() {
        queue.enqueue(result())
        val transport = RecordingTransport(202)
        val outcome = uploader(transport, token = VALID_TOKEN, lastFlushAtMs = { 1_000L })
            .flush(queue, force = false)
        assertTrue(outcome is FeedbackFlushOutcome.Skipped)
        assertEquals(0, transport.calls)
        assertEquals(1, queue.size())
    }

    @Test fun `batch never exceeds the configured maximum`() {
        repeat(FeedbackThrottlePolicy.BATCH_MAX_RESULTS + 3) { queue.enqueue(result()) }
        val transport = RecordingTransport(202)
        val outcome = uploader(transport, token = VALID_TOKEN).flush(queue, force = true)
        assertEquals(FeedbackFlushOutcome.Uploaded(FeedbackThrottlePolicy.BATCH_MAX_RESULTS, 0), outcome)
        assertEquals(3, queue.size())
    }

    // ---------- notices（v1.1 §4 加法字段） ----------

    @Test fun `notices are serialised with the contract shape`() {
        val body = FeedbackPayloadEncoder.encode(
            session = "s",
            client = identity.client,
            app = identity.app,
            deviceModel = identity.device,
            androidApi = 30,
            abi = "arm64-v8a",
            reportedAt = "now",
            results = emptyList(),
            notices = listOf(com.kantv.app.catalog.HubNotice(
                com.kantv.app.catalog.HubNotice.CODE_SCHEMA_UNSUPPORTED,
                "client supports 1, server sent 2",
            )),
        )
        assertTrue(body.contains("\"notices\":[{\"code\":\"schema_unsupported\",\"detail\":\"client supports 1, server sent 2\"}]"))
        assertTrue(body.contains("\"results\":[]"))
        assertFalse(body.contains("https://"))
    }

    @Test fun `notices are omitted when there are none so v1 servers stay compatible`() {
        val body = encodeResult()
        assertFalse(body.contains("notices"))
    }

    @Test fun `a notice alone is uploaded even without any result`() {
        val notices = FeedbackNoticeQueue(InMemoryFeedbackNoticePersistence())
        notices.enqueue(
            com.kantv.app.catalog.HubNotice(com.kantv.app.catalog.HubNotice.CODE_SCHEMA_UNSUPPORTED, "1 vs 2"),
        )
        val transport = RecordingTransport(202)
        val outcome = uploader(transport, token = VALID_TOKEN).flush(queue, notices, force = false)
        assertEquals(FeedbackFlushOutcome.Uploaded(0, 1), outcome)
        assertEquals(0, notices.size())
        assertTrue(requireNotNull(transport.lastBody).contains("schema_unsupported"))
    }

    @Test fun `notices flush immediately without waiting for the batch interval`() {
        val notices = FeedbackNoticeQueue(InMemoryFeedbackNoticePersistence())
        notices.enqueue(com.kantv.app.catalog.HubNotice(com.kantv.app.catalog.HubNotice.CODE_OTHER, "x"))
        val transport = RecordingTransport(202)
        // lastFlushAtMs 刚刚发生过：普通成功结果会被限流，但 notice 必须立即上报。
        val outcome = uploader(transport, token = VALID_TOKEN, lastFlushAtMs = { 1_000L })
            .flush(queue, notices, force = false)
        assertEquals(FeedbackFlushOutcome.Uploaded(0, 1), outcome)
        assertEquals(1, transport.calls)
    }

    @Test fun `duplicate notices are collapsed and unknown codes are kept verbatim`() {
        val persistence = InMemoryFeedbackNoticePersistence()
        val notices = FeedbackNoticeQueue(persistence)
        repeat(3) { notices.enqueue(com.kantv.app.catalog.HubNotice(com.kantv.app.catalog.HubNotice.CODE_OTHER, "same")) }
        assertEquals(1, notices.size())
        notices.enqueue(com.kantv.app.catalog.HubNotice("future_code", "unknown but must be forwarded"))
        assertEquals(2, notices.size())
        // 重启后仍能恢复（v1.1 §4：未知 code 服务端必须接受并计数）
        assertEquals(2, FeedbackNoticeQueue(persistence).size())
    }

    @Test fun concurrentAppendsSurviveAcknowledgementAndRestart() {
        val prefs = FakeSharedPreferences()
        val queues = HubFeedbackQueues(prefs)
        queues.results.enqueue(result())
        queues.notices.enqueue(HubNotice("old", "first"))
        val snapshot = queues.results.pending()
        val pool = Executors.newSingleThreadExecutor()
        val transport = object : FeedbackTransport {
            override fun post(uri: String, token: String, body: String): FeedbackHttpResponse {
                pool.submit {
                    queues.results.enqueue(result())
                    queues.notices.enqueue(HubNotice("new", "second"))
                }.get(5, TimeUnit.SECONDS)
                assertEquals(1, snapshot.size)
                val competing = uploader(RecordingTransport(202), VALID_TOKEN)
                assertEquals(FeedbackFlushOutcome.Skipped("BUSY"), competing.flush(queues.results, queues.notices))
                return FeedbackHttpResponse(202)
            }
        }
        try {
            val uploaded = uploader(transport, VALID_TOKEN).flush(queues.results, queues.notices)
            assertEquals(FeedbackFlushOutcome.Uploaded(1, 1), uploaded)
            val restored = HubFeedbackQueues(prefs)
            assertEquals(listOf(result()), restored.results.pending())
            assertEquals(listOf(HubNotice("new", "second")), restored.notices.pending())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun successfulFlushPersistsThrottleAcrossWorkerInstances() {
        val prefs = FakeSharedPreferences()
        fun drain(transport: FeedbackTransport): FeedbackFlushOutcome {
            val queues = HubFeedbackQueues(prefs)
            return uploader(transport, VALID_TOKEN, queues::lastFlushAtMs, queues::recordFlush)
                .drain(queues.results, queues.notices)
        }
        HubFeedbackQueues(prefs).results.enqueue(result())
        assertTrue(drain(RecordingTransport(500)) is FeedbackFlushOutcome.Rejected)
        assertEquals(0L, HubFeedbackQueues(prefs).lastFlushAtMs())
        val transport = RecordingTransport(202)
        assertTrue(drain(transport) is FeedbackFlushOutcome.Uploaded)
        assertEquals(1_000L, HubFeedbackQueues(prefs).lastFlushAtMs())
        HubFeedbackQueues(prefs).results.enqueue(result())
        assertEquals(FeedbackFlushOutcome.Skipped("THROTTLED"), drain(transport))
        assertEquals(1, transport.calls)
    }

    @Test fun drainRechecksFailuresNoticesAndFullBatchesDuringPostButThrottlesNewSuccess() {
        val queues = HubFeedbackQueues(FakeSharedPreferences())
        queues.results.enqueue(result())
        val transport = object : FeedbackTransport {
            var calls = 0
            override fun post(uri: String, token: String, body: String): FeedbackHttpResponse {
                when (++calls) {
                    1 -> queues.results.enqueue(result().copy(outcome = FeedbackOutcome.FAIL, failReason = FeedbackFailReason.NETWORK))
                    2 -> queues.notices.enqueue(HubNotice("new", "during post"))
                    3 -> repeat(FeedbackThrottlePolicy.BATCH_MAX_RESULTS) { queues.results.enqueue(result()) }
                    4 -> queues.results.enqueue(result())
                }
                return FeedbackHttpResponse(202)
            }
        }
        val sender = uploader(transport, VALID_TOKEN, queues::lastFlushAtMs, queues::recordFlush)
        val batches = mutableListOf<Pair<Int, Int>>()
        val outcome = sender.drain(queues.results, queues.notices) { batches += it.accepted to it.notices }
        assertEquals(listOf(1 to 0, 1 to 0, 0 to 1, FeedbackThrottlePolicy.BATCH_MAX_RESULTS to 0), batches)
        assertEquals(listOf(result()), queues.results.pending())
        assertEquals(0, queues.notices.size())
        assertFalse(sender.needsFollowUp(outcome, queues.results, queues.notices))
        queues.notices.enqueue(HubNotice("late", "worker handoff"))
        assertTrue(sender.needsFollowUp(outcome, queues.results, queues.notices))
    }

    @Test fun lateProducerOrWorkerCanScheduleOneSuccessorWithoutCancellingTheCurrentJob() {
        val handoff = FeedbackWorkHandoff()
        assertEquals(ExistingWorkPolicy.KEEP, handoff.nextPolicy())
        repeat(2) {
            handoff.beginHandoff()
            assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, handoff.nextPolicy())
            assertEquals(ExistingWorkPolicy.KEEP, handoff.nextPolicy())
        }
    }

    @Test fun failureDuringTenthPostRequiresFollowUpEvenWithoutAFullBatch() {
        val queues = HubFeedbackQueues(FakeSharedPreferences())
        queues.results.enqueue(result())
        val failure = result().copy(outcome = FeedbackOutcome.FAIL, failReason = FeedbackFailReason.NETWORK)
        val transport = object : FeedbackTransport {
            override fun post(uri: String, token: String, body: String): FeedbackHttpResponse {
                queues.results.enqueue(failure)
                return FeedbackHttpResponse(202)
            }
        }
        val sender = uploader(transport, VALID_TOKEN, queues::lastFlushAtMs, queues::recordFlush)
        var uploads = 0
        val outcome = sender.drain(queues.results, queues.notices) { uploads++ }
        assertEquals(10, uploads)
        assertEquals(listOf(failure), queues.results.pending())
        assertTrue(sender.needsFollowUp(outcome, queues.results, queues.notices))
        assertFalse(sender.needsFollowUp(FeedbackFlushOutcome.Rejected("HTTP_500"), queues.results, queues.notices))
    }

    @Test fun drainStopsAtTenBatchesAndThenIncludesThePartialTail() {
        val queues = HubFeedbackQueues(FakeSharedPreferences())
        val transport = RecordingTransport(202)
        val sender = uploader(transport, VALID_TOKEN, queues::lastFlushAtMs, queues::recordFlush)
        repeat(11 * FeedbackThrottlePolicy.BATCH_MAX_RESULTS + 1) { queues.results.enqueue(result()) }
        repeat(9) { queues.notices.enqueue(HubNotice("test", it.toString())) }
        val first = sender.drain(queues.results, queues.notices)
        assertTrue(sender.needsFollowUp(first, queues.results, queues.notices))
        assertEquals(10, transport.calls)
        assertEquals(FeedbackThrottlePolicy.BATCH_MAX_RESULTS + 1, queues.results.size())
        assertEquals(0, queues.notices.size())
        val second = sender.drain(queues.results, queues.notices)
        assertFalse(sender.needsFollowUp(second, queues.results, queues.notices))
        assertEquals(12, transport.calls)
        assertEquals(0, queues.results.size())
    }

    @Test fun missingTokenEndsDrainWithoutPosting() {
        val queue = PlaybackFeedbackQueue()
        queue.enqueue(result())
        val transport = RecordingTransport(202)
        val outcome = uploader(transport, "").drain(queue, FeedbackNoticeQueue())
        assertEquals(FeedbackFlushOutcome.Skipped("TOKEN_MISSING"), outcome)
        assertEquals(0, transport.calls)
        assertEquals(1, queue.size())
    }

    private fun uploader(
        transport: FeedbackTransport,
        token: String,
        lastFlushAtMs: () -> Long = { 0L },
        recordFlush: (Long) -> Unit = {},
    ) = PlaybackFeedbackUploader(
        endpoint = "http://192.168.1.10:8420",
        token = token,
        identity = identity,
        transport = transport,
        sessionId = "11111111-2222-3333-4444-555555555555",
        androidApi = 30,
        abi = "arm64-v8a",
        nowMs = { 1_000L },
        zoneOffsetMinutes = { 480 },
        lastFlushAtMs = lastFlushAtMs,
        recordFlush = recordFlush,
    )

    // ---------- 冻结口径（契约两端冻结：阈值 6 秒；段长按"画面恢复推进"计） ----------

    @Test fun `steady picture reports no freeze`() {
        val collector = playing(firstFrameMs = 0L)
        for (t in 0L..30_000L step 1_000L) collector.onPictureProgress(nowMs = t)
        val result = requireNotNull(collector.finish(nowMs = 30_000L))
        assertEquals(0L, result.freezeSeconds)
        assertEquals(0, result.freezeSegments)
        assertEquals(0L, result.freezeLongestSeconds)
        assertEquals(0, result.freezeLongSegments)
        assertEquals(31, result.pictureProgressEvents)
        assertEquals(30L, result.activeSeconds)
        assertTrue(result.freezeMeasured)
    }

    @Test fun `gap below the threshold is discarded entirely`() {
        val collector = playing(firstFrameMs = 0L)
        collector.onPictureProgress(nowMs = 1_000L)
        collector.onPictureProgress(nowMs = 5_500L)   // 4.5 秒 < 6 秒阈值 → 整段丢弃
        val result = requireNotNull(collector.finish(nowMs = 6_000L))
        assertEquals(0L, result.freezeSeconds)
        assertEquals(0, result.freezeSegments)
    }

    @Test fun `freeze segment is measured until the picture actually resumes`() {
        val collector = playing()
        collector.onPictureProgress(nowMs = 1_000L)
        // 约 13 分钟没有任何画面推进（期间恢复动作会不断触发，但都不结束这一段）。
        collector.onPictureProgress(nowMs = 793_000L)
        val result = requireNotNull(collector.finish(nowMs = 794_000L))
        assertEquals(792L, result.freezeSeconds)
        assertEquals(1, result.freezeSegments)
        assertEquals(792L, result.freezeLongestSeconds)
        assertEquals(1, result.freezeLongSegments)
    }

    @Test fun `freeze that never resumes counts up to the end of the attachment`() {
        val collector = playing(firstFrameMs = 10_000L)
        collector.onPictureProgress(nowMs = 10_000L)
        val result = requireNotNull(collector.finish(nowMs = 70_000L))
        assertEquals(60L, result.freezeSeconds)
        assertEquals(60L, result.freezeLongestSeconds)
        assertEquals(1, result.freezeSegments)
        assertEquals(1, result.freezeLongSegments)
    }

    @Test fun `startup wait before the first frame is not counted as freeze`() {
        val collector = PlaybackFeedbackCollector(nowMs = { 0L })
        collector.begin(session(), nowMs = 0L)
        // 起播 40 秒后才出画面：这段时间记为 first_frame_ms，不算冻结。
        collector.onPictureProgress(nowMs = 5_000L)
        collector.onFirstFrame(nowMs = 40_000L)
        collector.onPictureProgress(nowMs = 41_000L)
        val result = requireNotNull(collector.finish(nowMs = 42_000L))
        assertEquals(40_000L, result.firstFrameMs)
        assertEquals(0L, result.freezeSeconds)
        assertEquals(2, result.pictureProgressEvents)
    }

    @Test fun `time while nobody is watching is never counted as freeze`() {
        val collector = playing()
        collector.onPictureProgress(nowMs = 1_000L)
        collector.onWatchingStopped(nowMs = 3_000L)    // 熄屏/切后台
        collector.onWatchingStarted(nowMs = 60_000L)   // 回来继续看
        collector.onPictureProgress(nowMs = 61_000L)
        val result = requireNotNull(collector.finish(nowMs = 62_000L))
        assertEquals(0L, result.freezeSeconds)         // 那 57 秒不算冻结
        assertEquals(5L, result.activeSeconds)         // 3 秒 + 2 秒
        assertTrue(result.freezeSeconds <= result.activeSeconds)
    }

    private fun assertNoFreeze(result: PlaybackFeedbackResult) {
        assertEquals(0L, result.freezeSeconds)
        assertEquals(0, result.freezeSegments)
        assertEquals(0L, result.freezeLongestSeconds)
        assertEquals(0, result.freezeLongSegments)
    }

    @Test fun firstFrameAfterStopRecordsStartupWithoutOpeningAFreeze() {
        val collector = PlaybackFeedbackCollector()
        collector.begin(session(), 0L)
        collector.onWatchingStopped(900L)
        collector.onFirstFrame(2_000L)
        val result = requireNotNull(collector.finish(90_000L))
        assertEquals(2_000L, result.firstFrameMs)
        assertEquals(0L, result.activeSeconds)
        assertNoFreeze(result)
    }

    @Test fun backgroundProgressCountsEventsWithoutExtendingAClosedFreeze() {
        val collector = PlaybackFeedbackCollector()
        collector.begin(session(), 0L)
        collector.onFirstFrame(1_000L)
        collector.onWatchingStopped(7_000L)
        collector.onPictureProgress(8_000L)
        collector.onPictureProgress(60_000L)
        collector.onWatchingStopped(70_000L)
        val result = requireNotNull(collector.finish(120_000L))
        assertEquals(2, result.pictureProgressEvents)
        assertEquals(7L, result.activeSeconds)
        assertEquals(6L, result.freezeSeconds)
        assertEquals(6L, result.freezeLongestSeconds)
        assertEquals(1, result.freezeSegments)
        assertEquals(0, result.freezeLongSegments)
    }

    @Test fun resumedWatchingStartsFreshAfterBackgroundFirstFrameAndProgress() {
        val collector = PlaybackFeedbackCollector()
        collector.begin(session(), 0L)
        collector.onWatchingStopped(2_000L)
        collector.onFirstFrame(3_000L)
        collector.onWatchingStarted(80_000L)
        collector.onPictureProgress(85_999L)
        collector.onWatchingStopped(86_000L)
        collector.onPictureProgress(90_000L)
        collector.onWatchingStarted(160_000L)
        collector.onWatchingStarted(161_000L)
        collector.onPictureProgress(166_000L)
        val result = requireNotNull(collector.finish(211_000L))
        assertEquals(59L, result.activeSeconds)
        assertEquals(51L, result.freezeSeconds)
        assertEquals(2, result.freezeSegments)
        assertEquals(45L, result.freezeLongestSeconds)
        assertEquals(1, result.freezeLongSegments)
    }

    @Test fun clockRollbackBelowThresholdClearsTheWholeFreezeGroup() {
        val collector = PlaybackFeedbackCollector()
        collector.begin(session(), 0L)
        collector.onFirstFrame(0L)
        collector.onPictureProgress(50_000L)
        val result = requireNotNull(collector.finish(5_999L))
        assertEquals(5L, result.activeSeconds)
        assertNoFreeze(result)
    }

    @Test fun lateFirstFrameCannotMutateAnEndedSession() {
        val collector = PlaybackFeedbackCollector()
        collector.begin(session(), 0L)
        collector.finish(1_000L)
        val ended = collector.snapshot()
        collector.onFirstFrame(2_000L)
        collector.onPictureProgress(3_000L)
        assertEquals(ended, collector.snapshot())
        assertNull(collector.finish(10_000L))
    }

    @Test fun `each attachment carries its own freeze totals`() {
        val collector = playing()
        collector.onPictureProgress(nowMs = 1_000L)
        val first = requireNotNull(collector.finish(nowMs = 31_000L))
        collector.begin(session().copy(urlKey = "aa" + urlKey.drop(2)), nowMs = 31_000L)
        collector.onFirstFrame(nowMs = 32_000L)
        collector.onPictureProgress(nowMs = 32_000L)
        collector.onPictureProgress(nowMs = 40_000L)
        val second = requireNotNull(collector.finish(nowMs = 41_000L))
        assertEquals(30L, first.freezeSeconds)   // 第一条线：30 秒冻结
        assertEquals(8L, second.freezeSeconds)   // 第二条线：只算它自己的 8 秒
        assertEquals(urlKey, first.urlKey)
    }

    @Test fun `freeze invariants hold on a mixed session`() {
        val collector = playing()
        collector.onPictureProgress(nowMs = 1_000L)
        collector.onPictureProgress(nowMs = 2_000L)
        collector.onPictureProgress(nowMs = 60_000L)     // 58 秒冻结（达到 45 秒档）
        collector.onPictureProgress(nowMs = 64_000L)     // 4 秒抖动 → 丢弃
        collector.onPictureProgress(nowMs = 70_000L)     // 6 秒 → 计入
        val result = requireNotNull(collector.finish(nowMs = 71_000L))
        assertEquals(64L, result.freezeSeconds)
        assertEquals(2, result.freezeSegments)
        assertEquals(58L, result.freezeLongestSeconds)
        assertEquals(1, result.freezeLongSegments)
        assertTrue(result.freezeSeconds <= result.activeSeconds)
        assertTrue(result.freezeLongestSeconds <= result.freezeSeconds)
        assertEquals(result.freezeSegments == 0, result.freezeLongestSeconds == 0L)
        assertTrue(result.freezeSegments < 1 || result.freezeLongestSeconds >= 6L)
    }

    @Test fun `payload omits the freeze group for legacy queued results`() {
        val legacy = result()
        val encoded = FeedbackPayloadEncoder.encode(
            session = "s", client = "kantv", app = "0.2.21", deviceModel = "tcl",
            androidApi = 34, abi = "arm64-v8a", reportedAt = "2026-09-18T08:00:00+08:00",
            results = listOf(legacy),
        )
        assertFalse(encoded.contains("freeze_seconds"))
        assertFalse(encoded.contains("active_seconds"))

        val measured = legacy.copy(
            activeSeconds = 60,
            freezeSeconds = 13,
            freezeSegments = 2,
            freezeLongestSeconds = 13,
            freezeLongSegments = 0,
            pictureProgressEvents = 42,
            freezeMeasured = true,
        )
        val encoded2 = FeedbackPayloadEncoder.encode(
            session = "s", client = "kantv", app = "0.2.21", deviceModel = "tcl",
            androidApi = 34, abi = "arm64-v8a", reportedAt = "2026-09-18T08:00:00+08:00",
            results = listOf(measured),
        )
        listOf(
            "\"active_seconds\":60", "\"freeze_seconds\":13", "\"freeze_segments\":2",
            "\"freeze_longest_seconds\":13", "\"freeze_long_segments\":0",
            "\"picture_progress_events\":42",
        ).forEach { assertTrue(it, encoded2.contains(it)) }
    }

    // ---------- 服务端契约自检计数（202 响应体） ----------

    @Test fun `freeze counters are read defensively and never change the outcome`() {
        assertEquals(2, freezeCounter("""{"freeze_ok":5,"freeze_violation":2,"freeze_partial":1}""", "freeze_violation"))
        assertEquals(0, freezeCounter("""{"freeze_ok":5}""", "freeze_violation"))
        assertEquals(0, freezeCounter("not json at all", "freeze_violation"))
        assertEquals(0, freezeCounter("", "freeze_violation"))
        assertEquals(0, freezeCounter("""{"freeze_violation":-3}""", "freeze_violation"))
    }

    @Test fun `uploaded outcome carries the server freeze counters`() {
        queue.enqueue(result().copy(freezeMeasured = true))
        val transport = RecordingTransport(
            code = 202,
            responseBody = """{"accepted":1,"freeze_ok":1,"freeze_violation":0,"freeze_partial":0}""",
        )
        val outcome = uploader(transport, VALID_TOKEN).flush(
            queue = queue,
            notices = FeedbackNoticeQueue(InMemoryFeedbackNoticePersistence()),
            force = true,
        )
        assertTrue(outcome is FeedbackFlushOutcome.Uploaded)
        val uploaded = outcome as FeedbackFlushOutcome.Uploaded
        assertEquals(1, uploaded.accepted)
        assertEquals(1, uploaded.freezeOk)
        assertEquals(0, uploaded.freezeViolation)
        assertEquals(0, uploaded.freezePartial)
    }

    @Test fun `optional long-segment field never blocks the five-field group`() {
        val measured = result().copy(
            activeSeconds = 60,
            freezeSeconds = 13,
            freezeSegments = 1,
            freezeLongestSeconds = 13,
            freezeLongSegments = -1,     // 本次取不到 45 秒口径
            pictureProgressEvents = 40,
            freezeMeasured = true,
        )
        val encoded = FeedbackPayloadEncoder.encode(
            session = "s", client = "kantv", app = "0.2.21", deviceModel = "tcl",
            androidApi = 34, abi = "arm64-v8a", reportedAt = "2026-09-18T09:00:00+08:00",
            results = listOf(measured),
        )
        // 成组五个字段照发（否则这批冻结数据会被对端记成"未上报"而静默丢失）
        listOf(
            "\"active_seconds\":60", "\"freeze_seconds\":13", "\"freeze_segments\":1",
            "\"freeze_longest_seconds\":13", "\"picture_progress_events\":40",
        ).forEach { assertTrue(it, encoded.contains(it)) }
        assertFalse("取不到时只省这一个字段", encoded.contains("freeze_long_segments"))
    }

    private class RecordingTransport(
        private val code: Int,
        private val responseBody: String = "",
    ) : FeedbackTransport {
        var calls = 0
            private set
        var lastBody: String? = null
            private set

        override fun post(uri: String, token: String, body: String): FeedbackHttpResponse {
            calls++
            lastBody = body
            return FeedbackHttpResponse(code, responseBody)
        }
    }

    private fun encodeResult(
        item: PlaybackFeedbackResult = result(),
        session: String = "s",
        reportedAt: String = "now",
    ) = FeedbackPayloadEncoder.encode(
        session = session, client = identity.client, app = identity.app, deviceModel = identity.device,
        androidApi = 30, abi = "arm64-v8a", reportedAt = reportedAt, results = listOf(item),
    )

    private fun session() = FeedbackSessionKey(
        channelId = "無線新聞台",
        urlKey = urlKey,
        route = "hls-ts",
        engine = FeedbackEngine.MEDIA3,
    )

    private fun result() = PlaybackFeedbackResult(
        channelId = "無線新聞台",
        urlKey = urlKey,
        route = "hls-ts",
        outcome = FeedbackOutcome.OK,
        engine = FeedbackEngine.MEDIA3,
        firstFrameMs = 1820,
        stalls = 0,
        stallSeconds = 0,
        playSeconds = 300,
        failReason = null,
        observedAt = "2026-09-11T19:00:00+08:00",
    )

    private companion object {
        const val VALID_TOKEN = "0123456789abcdef0123456789abcdef01234567"
    }
}
