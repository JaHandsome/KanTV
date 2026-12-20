package com.kantv.app.diagnostics

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.kantv.app.BuildConfig
import com.kantv.app.catalog.FeedbackEngine
import com.kantv.app.catalog.FeedbackFailReason
import com.kantv.app.catalog.FeedbackOutcome
import com.kantv.app.catalog.HubClientIdentity
import com.kantv.app.catalog.HubConfig
import com.kantv.app.catalog.HubEndpointPolicy
import com.kantv.app.catalog.HubNotice
import com.kantv.app.catalog.HubSubscriptionStatus
import com.kantv.app.catalog.stringOrNull
import com.kantv.app.util.Hashing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

/** POST 的传输层端口；抽出便于单测节流与失败路径，不依赖真实网络。 */
interface FeedbackTransport {
    /** 返回状态码与响应体；网络异常直接抛出，由调用方归类为固定状态码。 */
    fun post(uri: String, token: String, body: String): FeedbackHttpResponse
}

/**
 * 一次 POST 的结果。
 *
 * [body] 只用于读取服务端在 202 里回的契约自检计数
 * （`freeze_ok` / `freeze_violation` / `freeze_partial`），有界读取、不参与判定成败。
 */
data class FeedbackHttpResponse(val code: Int, val body: String = "")

class HttpUrlConnectionFeedbackTransport(
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 10_000,
) : FeedbackTransport {
    override fun post(uri: String, token: String, body: String): FeedbackHttpResponse {
        // 连接配置共享于 PostJsonBearer；Accept/useCaches/字节数口径为本侧历史语义。
        val connection = openPostJsonBearerConnection(
            uri = uri,
            token = token,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
            sendAcceptJson = true,
            disableCaches = true,
            bodyLength = body.toByteArray(Charsets.UTF_8).size.toLong(),
        )
        try {
            connection.outputStream.use { output -> output.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            return FeedbackHttpResponse(code, readBounded(stream))
        } finally {
            connection.disconnect()
        }
    }

    /** 有界读取：响应体只用于自检计数，绝不因为服务端多说几句就把内存吃掉。 */
    private fun readBounded(stream: java.io.InputStream?): String {
        if (stream == null) return ""
        return try {
            stream.use { input ->
                val buffer = ByteArray(MAX_RESPONSE_BYTES)
                var filled = 0
                while (filled < buffer.size) {
                    val read = input.read(buffer, filled, buffer.size - filled)
                    if (read <= 0) break
                    filled += read
                }
                String(buffer, 0, filled, Charsets.UTF_8)
            }
        } catch (_: Exception) {
            ""
        }
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 8 * 1024
    }
}

/** 待上报队列的持久化端口。 */
interface FeedbackQueuePersistence {
    fun read(): String?
    fun write(value: String)
}

class InMemoryFeedbackQueuePersistence(private var value: String? = null) : FeedbackQueuePersistence {
    override fun read(): String? = value

    override fun write(value: String) {
        this.value = value
    }
}

private class SharedPreferencesFeedbackQueuePersistence(private val prefs: SharedPreferences) : FeedbackQueuePersistence {
    override fun read(): String? = prefs.getString(KEY, null)

    override fun write(value: String) {
        prefs.edit { putString(KEY, value) }
    }

    private companion object {
        const val KEY = "pending_results"
    }
}

/** 协议级 notices 的持久化端口（与 results 分开存放，互不影响）。 */
interface FeedbackNoticePersistence {
    fun read(): String?
    fun write(value: String)
}

class InMemoryFeedbackNoticePersistence(private var value: String? = null) : FeedbackNoticePersistence {
    override fun read(): String? = value

    override fun write(value: String) {
        this.value = value
    }
}

private class SharedPreferencesFeedbackNoticePersistence(private val prefs: SharedPreferences) : FeedbackNoticePersistence {
    override fun read(): String? = prefs.getString(KEY, null)

    override fun write(value: String) {
        prefs.edit { putString(KEY, value) }
    }

    private companion object {
        const val KEY = "pending_notices"
    }
}

internal data class FeedbackBatch<T>(val items: List<T>, val end: Long)

/** 用进程内序号确认已发送前缀，避免 POST 期间满队列淘汰旧项后误删新到的同值记录。 */
private class FeedbackBuffer<T>(
    private val capacity: Int,
    read: () -> List<T>,
    private val write: (List<T>) -> Unit,
) {
    private var head = 0L
    private val items by lazy {
        val restored = read()
        restored.takeLast(capacity).toMutableList().also {
            if (restored.size > capacity) write(it)
        }
    }

    @Synchronized
    fun batch(limit: Int): FeedbackBatch<T> {
        val prefix = items.take(limit)
        return FeedbackBatch(prefix, head + prefix.size)
    }

    @Synchronized
    fun enqueue(item: T, unique: Boolean = false) {
        if (unique && item in items) return
        if (items.size == capacity) {
            items.removeAt(0)
            head++
        }
        items.add(item)
        write(items)
    }

    @Synchronized
    fun acknowledge(end: Long) {
        if (end <= head) return
        items.subList(0, (end - head).toInt()).clear()
        head = end
        write(items)
    }

    @Synchronized
    fun any(predicate: (T) -> Boolean) = items.any(predicate)

    @Synchronized
    fun size() = items.size

    @Synchronized
    fun clear() = acknowledge(head + items.size)
}

/**
 * 待上报的协议级 notices（§4 / §5.2）。
 *
 * v1 的结构性矛盾是「§5.2 要求上报、§4 却没有字段承载且禁止 channel_id 为 null 的 results」；
 * v1.1 新增 `notices[]` 后，这类事件有了合法出口。
 */
class FeedbackNoticeQueue(
    private val persistence: FeedbackNoticePersistence = InMemoryFeedbackNoticePersistence(),
) {
    private val buffer = FeedbackBuffer(
        capacity = CAPACITY,
        read = { FeedbackNoticeCodec.decode(persistence.read()) },
        write = { persistence.write(FeedbackNoticeCodec.encode(it)) },
    )

    fun pending(limit: Int = Int.MAX_VALUE): List<HubNotice> = buffer.batch(limit).items
    fun enqueue(notice: HubNotice) = buffer.enqueue(notice, unique = true)
    fun size(): Int = buffer.size()
    internal fun clear() = buffer.clear()

    internal fun batch() = buffer.batch(FeedbackThrottlePolicy.BATCH_MAX_NOTICES)
    internal fun acknowledge(batch: FeedbackBatch<HubNotice>) = buffer.acknowledge(batch.end)

    internal companion object {
        const val CAPACITY = 64
    }
}

internal object FeedbackNoticeCodec {
    fun encode(notices: List<HubNotice>): String = JSONArray().also { array ->
        notices.forEach { notice ->
            array.put(JSONObject().put("code", notice.code).put("detail", notice.detail))
        }
    }.toString()

    fun decode(payload: String?): List<HubNotice> {
        if (payload.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(payload)
            (0 until array.length()).mapNotNull { index ->
                val row = array.optJSONObject(index) ?: return@mapNotNull null
                val code = row.stringOrNull("code") ?: return@mapNotNull null
                HubNotice(code, row.stringOrNull("detail").orEmpty())
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}

/**
 * 待上报结果队列：内存 + 持久化，进程重启后仍能上报。
 *
 * 只保存 `url_key`（哈希）与固定枚举字段，**不含原始 URL**（见 [PlaybackFeedbackResult]）。
 */
class PlaybackFeedbackQueue(
    private val persistence: FeedbackQueuePersistence = InMemoryFeedbackQueuePersistence(),
) {
    private val buffer = FeedbackBuffer(
        capacity = CAPACITY,
        read = { FeedbackQueueCodec.decode(persistence.read()) },
        write = { persistence.write(FeedbackQueueCodec.encode(it)) },
    )

    // One consumer per process queue, even if a cancelled WorkManager job is still in POST.
    internal val uploading = AtomicBoolean()

    fun pending(limit: Int = Int.MAX_VALUE): List<PlaybackFeedbackResult> = buffer.batch(limit).items
    fun enqueue(result: PlaybackFeedbackResult) = buffer.enqueue(result)
    fun hasPendingFailure(): Boolean = buffer.any { it.outcome == FeedbackOutcome.FAIL }
    fun size(): Int = buffer.size()
    internal fun clear() = buffer.clear()

    internal fun batch() = buffer.batch(FeedbackThrottlePolicy.BATCH_MAX_RESULTS)
    internal fun acknowledge(batch: FeedbackBatch<PlaybackFeedbackResult>) = buffer.acknowledge(batch.end)

    internal companion object {
        const val CAPACITY = 256
    }
}

internal class HubFeedbackQueues(private val prefs: SharedPreferences) {
    val results = PlaybackFeedbackQueue(SharedPreferencesFeedbackQueuePersistence(prefs))
    val notices = FeedbackNoticeQueue(SharedPreferencesFeedbackNoticePersistence(prefs))

    fun lastFlushAtMs(): Long = prefs.getLong(LAST_FLUSH, 0L)

    fun recordFlush(atMs: Long) {
        prefs.edit { putLong(LAST_FLUSH, atMs) }
    }

    companion object {
        private const val LAST_FLUSH = "last_flush_at_ms"
        private val queues = mutableMapOf<String, HubFeedbackQueues>()

        fun configured(token: String, open: () -> HubFeedbackQueues): HubFeedbackQueues? =
            if (HubEndpointPolicy.validToken(token)) open() else null

        // 旧家庭包继续使用原队列。手动配对的不同地址不能互相收到播放记录或协议通知。
        internal fun preferencesName(endpoint: String, bundled: String = BuildConfig.HUB_DEFAULT_ENDPOINT): String {
            val base = endpoint.trimEnd('/')
            if (base.isNotEmpty() && base == bundled.trimEnd('/')) return "hub_feedback"
            return "hub_feedback_" + Hashing.sha256Hex(base.toByteArray(Charsets.UTF_8))
        }

        @Synchronized
        fun get(context: Context, endpoint: String = HubConfig.read(context).endpoint): HubFeedbackQueues {
            val name = preferencesName(endpoint)
            return queues.getOrPut(name) {
                HubFeedbackQueues(context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE))
            }
        }
    }
}

internal object FeedbackQueueCodec {
    fun encode(results: List<PlaybackFeedbackResult>): String = JSONArray().also { array ->
        results.forEach { result ->
            array.put(
                JSONObject()
                    .put("channel_id", result.channelId)
                    .put("url_key", result.urlKey)
                    .put("route", result.route)
                    .put("outcome", result.outcome.wireName)
                    .put("engine", result.engine.wireName)
                    .put("first_frame_ms", result.firstFrameMs ?: JSONObject.NULL)
                    .put("stalls", result.stalls)
                    .put("stall_seconds", result.stallSeconds)
                    .put("play_seconds", result.playSeconds)
                    .put("fail_reason", result.failReason?.wireName ?: JSONObject.NULL)
                    .put("observed_at", result.observedAt)
                    .apply {
                        result.writeAttemptFields { key, value -> put(key, value) }
                        // 冻结口径：整组给齐或整组不给（旧版本写入的队列记录没有这一组）。
                        if (result.freezeMeasured) {
                            // 成组五个字段 + 独立可选的长冻结段数（-1 = 本次取不到，只省它一个）。
                            put("active_seconds", result.activeSeconds)
                            put("freeze_seconds", result.freezeSeconds)
                            put("freeze_segments", result.freezeSegments)
                            put("freeze_longest_seconds", result.freezeLongestSeconds)
                            put("picture_progress_events", result.pictureProgressEvents)
                            if (result.freezeLongSegments >= 0) {
                                put("freeze_long_segments", result.freezeLongSegments)
                            }
                        }
                    },
            )
        }
    }.toString()

    fun decode(payload: String?): List<PlaybackFeedbackResult> {
        if (payload.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(payload)
            (0 until array.length()).mapNotNull { index ->
                val row = array.optJSONObject(index) ?: return@mapNotNull null
                val channelId = row.stringOrNull("channel_id") ?: return@mapNotNull null
                val urlKey = row.stringOrNull("url_key") ?: return@mapNotNull null
                PlaybackFeedbackResult(
                    channelId = channelId,
                    urlKey = urlKey,
                    route = row.stringOrNull("route").orEmpty(),
                    outcome = row.stringOrNull("outcome").orEmpty().let { wire ->
                        FeedbackOutcome.entries.firstOrNull { it.wireName == wire }
                    } ?: return@mapNotNull null,
                    engine = row.stringOrNull("engine").orEmpty().let { wire ->
                        FeedbackEngine.entries.firstOrNull { it.wireName == wire }
                    } ?: FeedbackEngine.MEDIA3,
                    firstFrameMs = if (row.isNull("first_frame_ms")) null else row.optLong("first_frame_ms"),
                    stalls = row.optInt("stalls", 0),
                    stallSeconds = row.optLong("stall_seconds", 0L),
                    playSeconds = row.optLong("play_seconds", 0L),
                    failReason = row.stringOrNull("fail_reason")
                        ?.let { wire -> FeedbackFailReason.entries.firstOrNull { it.wireName == wire } },
                    observedAt = row.stringOrNull("observed_at").orEmpty(),
                    activeSeconds = row.optLong("active_seconds", 0L),
                    freezeSeconds = row.optLong("freeze_seconds", 0L),
                    freezeSegments = row.optInt("freeze_segments", 0),
                    freezeLongestSeconds = row.optLong("freeze_longest_seconds", 0L),
                    freezeLongSegments = row.optInt("freeze_long_segments", -1),
                    pictureProgressEvents = row.optInt("picture_progress_events", 0),
                    // 只有真的采到这一组才算"已采集"：旧队列记录缺键 → 整组不上报。
                    freezeMeasured = row.has("active_seconds"),
                    rebuffers = row.optInt("rebuffers", 0).takeIf { it > 0 },
                    rebufferMs = row.optLong("rebuffer_ms", 0L).takeIf { it > 0 },
                    rangeMode = row.stringOrNull("range_mode"),
                    rangeRateLimited = row.optBoolean("range_rate_limited", false),
                    weakLiveOffsetMs = row.optLong("weak_live_offset_ms", 0L).takeIf { it > 0 },
                    droppedFrames = row.optInt("dropped_frames", 0).takeIf { it > 0 },
                    switchReason = row.stringOrNull("switch_reason"),
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}

/**
 * 从 202 响应体里取一个自检计数。解析失败或字段缺失一律返回 0——
 * 这只是一条自检线索，绝不因为它改变"结果是否已上报成功"的判定。
 */
internal fun freezeCounter(body: String, key: String): Int {
    if (body.isBlank()) return 0
    return try {
        org.json.JSONObject(body).optInt(key, 0).coerceAtLeast(0)
    } catch (_: Exception) {
        0
    }
}

sealed interface FeedbackFlushOutcome {
    data class Uploaded(
        val accepted: Int,
        val notices: Int,
        /** 服务端契约自检计数（v9 起）：ok / 违反不变式 / 部分字段缺失。 */
        val freezeOk: Int = 0,
        val freezeViolation: Int = 0,
        val freezePartial: Int = 0,
    ) : FeedbackFlushOutcome

    /** 无需上报（无待发结果与 notices、未配对 token、地址非法或未到节流时点）。 */
    data class Skipped(val reason: String) : FeedbackFlushOutcome

    /** 请求体永久无效，只丢弃此次发送的前缀。 */
    data class Dropped(val status: String) : FeedbackFlushOutcome

    /** 鉴权、限流或网络失败等保留队列，等待下次。 */
    data class Rejected(val status: String) : FeedbackFlushOutcome
}

/**
 * 契约 §4 的回流上报。
 *
 * - 只上报 `url_key`，绝不上报原始 URL / 请求头 / 凭据。
 * - token 来自当前端点的 HubConfig，不硬编码、不落仓库。
 * - 失败立即上报；成功延迟聚合批量上报（[FeedbackThrottlePolicy]）。
 * - 本类不做线程调度：调用方（WorkManager Worker）负责「不占前台、不打断播放」。
 */
class PlaybackFeedbackUploader(
    private val endpoint: String,
    private val token: String,
    private val identity: HubClientIdentity,
    private val transport: FeedbackTransport,
    private val sessionId: String,
    private val androidApi: Int,
    private val abi: String,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val zoneOffsetMinutes: () -> Int = { TimeZone.getDefault().rawOffset / 60_000 },
    private val lastFlushAtMs: () -> Long = { 0L },
    private val recordFlush: (Long) -> Unit = {},
) {
    /** Finish an already due prefix, but apply normal throttling to new arrivals. */
    internal fun drain(
        queue: PlaybackFeedbackQueue,
        notices: FeedbackNoticeQueue,
        onUploaded: (FeedbackFlushOutcome.Uploaded) -> Unit = {},
    ): FeedbackFlushOutcome {
        var outcome: FeedbackFlushOutcome
        var batches = 0
        var finishTail = false
        do {
            val hasTail = queue.size() > FeedbackThrottlePolicy.BATCH_MAX_RESULTS
            outcome = flush(queue, notices, force = finishTail)
            when (outcome) {
                is FeedbackFlushOutcome.Uploaded -> onUploaded(outcome)
                is FeedbackFlushOutcome.Dropped -> Unit
                else -> return outcome
            }
            finishTail = hasTail
            batches++
        } while (batches < 10 && (finishTail || isDue(queue, notices)))
        return outcome
    }

    private fun isDue(queue: PlaybackFeedbackQueue, notices: FeedbackNoticeQueue): Boolean =
        FeedbackThrottlePolicy.shouldFlushNow(
            immediate = notices.size() > 0 || queue.hasPendingFailure(),
            pendingCount = queue.size(),
            lastFlushAtMs = lastFlushAtMs(),
            nowMs = nowMs(),
        )

    /** Check again at worker handoff, including arrivals after the final drain check. */
    internal fun needsFollowUp(
        outcome: FeedbackFlushOutcome,
        queue: PlaybackFeedbackQueue,
        notices: FeedbackNoticeQueue,
    ): Boolean = when (outcome) {
        is FeedbackFlushOutcome.Uploaded, is FeedbackFlushOutcome.Dropped -> isDue(queue, notices)
        is FeedbackFlushOutcome.Skipped ->
            (outcome.reason == "EMPTY" || outcome.reason == "THROTTLED") && isDue(queue, notices)
        is FeedbackFlushOutcome.Rejected -> false
    }

    fun flush(
        queue: PlaybackFeedbackQueue,
        notices: FeedbackNoticeQueue = FeedbackNoticeQueue(),
        force: Boolean = false,
    ): FeedbackFlushOutcome {
        if (!queue.uploading.compareAndSet(false, true)) return FeedbackFlushOutcome.Skipped("BUSY")
        return try {
            flushBatch(queue, notices, force)
        } finally {
            queue.uploading.set(false)
        }
    }

    private fun flushBatch(
        queue: PlaybackFeedbackQueue,
        notices: FeedbackNoticeQueue,
        force: Boolean,
    ): FeedbackFlushOutcome {
        val results = queue.batch()
        val messages = notices.batch()
        val batch = results.items
        val noticeBatch = messages.items
        if (batch.isEmpty() && noticeBatch.isEmpty()) return FeedbackFlushOutcome.Skipped("EMPTY")
        if (!HubEndpointPolicy.validEndpoint(endpoint)) return FeedbackFlushOutcome.Skipped("ENDPOINT_INVALID")
        if (!HubEndpointPolicy.validToken(token)) return FeedbackFlushOutcome.Skipped("TOKEN_MISSING")
        val now = nowMs()
        val immediate = queue.hasPendingFailure() || noticeBatch.isNotEmpty()
        if (!force && !FeedbackThrottlePolicy.shouldFlushNow(immediate, batch.size, lastFlushAtMs(), now)) {
            return FeedbackFlushOutcome.Skipped("THROTTLED")
        }
        val body = FeedbackPayloadEncoder.encode(
            session = sessionId,
            client = identity.client,
            app = identity.app,
            deviceModel = identity.device,
            androidApi = androidApi,
            abi = abi,
            reportedAt = HubTimestamps.iso8601(now, zoneOffsetMinutes()),
            results = batch,
            notices = noticeBatch,
        )
        val response = try {
            transport.post(HubEndpointPolicy.feedbackUri(endpoint), token, body)
        } catch (failure: Exception) {
            return FeedbackFlushOutcome.Rejected(HubSubscriptionStatus.from(failure))
        }
        val permanent = response.code == 400 || response.code == 413 || response.code == 422
        if (!permanent && response.code !in 200..299) {
            return FeedbackFlushOutcome.Rejected(HubSubscriptionStatus.http(response.code))
        }
        queue.acknowledge(results)
        notices.acknowledge(messages)
        if (permanent) return FeedbackFlushOutcome.Dropped(HubSubscriptionStatus.http(response.code))
        recordFlush(nowMs())
        return FeedbackFlushOutcome.Uploaded(
            accepted = batch.size,
            notices = noticeBatch.size,
            freezeOk = freezeCounter(response.body, "freeze_ok"),
            freezeViolation = freezeCounter(response.body, "freeze_violation"),
            freezePartial = freezeCounter(response.body, "freeze_partial"),
        )
    }
}

/** The first signal after the final check can still see a RUNNING worker in WorkManager. */
internal class FeedbackWorkHandoff {
    private val appendNext = AtomicBoolean()

    fun beginHandoff() = appendNext.set(true)

    fun nextPolicy(): ExistingWorkPolicy = if (appendNext.getAndSet(false)) {
        ExistingWorkPolicy.APPEND_OR_REPLACE
    } else {
        ExistingWorkPolicy.KEEP
    }
}

/**
 * 回流上报 Worker：网络可用时把队列批量发出。
 * 契约 §4.1：回流只用于记录与只读聚合，不得作为删除/降级/拉黑任何源的依据。
 */
class HubFeedbackUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val configuration = HubConfig.read(applicationContext)
        val queues = HubFeedbackQueues.configured(configuration.feedbackToken) {
            HubFeedbackQueues.get(applicationContext, configuration.endpoint)
        } ?: return@withContext Result.success()
        val uploader = PlaybackFeedbackUploader(
            endpoint = configuration.endpoint,
            token = configuration.feedbackToken,
            identity = HubFeedbackIdentity.of(applicationContext),
            transport = HttpUrlConnectionFeedbackTransport(),
            sessionId = HubFeedbackIdentity.sessionId(applicationContext),
            androidApi = android.os.Build.VERSION.SDK_INT,
            abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown",
            lastFlushAtMs = queues::lastFlushAtMs,
            recordFlush = queues::recordFlush,
        )
        val outcome = uploader.drain(queues.results, queues.notices) { batch ->
            if (batch.freezeViolation > 0) {
                DiagnosticLedgerHealth.recordError(applicationContext, "FREEZE_CONTRACT_VIOLATION")
            } else if (batch.freezePartial > 0) {
                DiagnosticLedgerHealth.recordError(applicationContext, "FREEZE_CONTRACT_PARTIAL")
            }
        }
        if (outcome is FeedbackFlushOutcome.Rejected && runAttemptCount < 3) return@withContext Result.retry()
        // Arm before inspecting the queue so a producer racing Result.success() can also append.
        handoff.beginHandoff()
        if (uploader.needsFollowUp(outcome, queues.results, queues.notices)) {
            schedule(applicationContext)
        }
        Result.success()
    }

    companion object {
        internal const val WORK_NAME = "kantv-hub-feedback"
        private val handoff = FeedbackWorkHandoff()

        /** 同一轮只追加一次，后续入队仍由 KEEP 合并。 */
        fun schedule(context: Context) {
            if (!HubEndpointPolicy.validToken(HubConfig.read(context).feedbackToken)) return
            scheduleConfigured(context)
        }

        private fun scheduleConfigured(context: Context) {
            val request = OneTimeWorkRequestBuilder<HubFeedbackUploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(WORK_NAME, handoff.nextPolicy(), request)
        }

        /**
         * 记录并排队一条协议级 notice（v1.1 §4 `notices[]`）。
         *
         * `detail` 只允许写入固定说明，**不得**包含 URL、header 或凭据。
         */
        fun reportNotice(context: Context, notice: HubNotice) {
            enqueue(context) { notices.enqueue(notice) }
        }

        fun reportResult(context: Context, result: PlaybackFeedbackResult, endpoint: String) {
            enqueue(context, endpoint) { results.enqueue(result) }
        }

        private fun enqueue(context: Context, endpoint: String? = null, append: HubFeedbackQueues.() -> Unit) {
            val configuration = HubConfig.read(context)
            // 换址后旧会话不能使用新服务的密钥或队列。
            if (endpoint != null && endpoint != configuration.endpoint) return
            val queues = HubFeedbackQueues.configured(configuration.feedbackToken) {
                HubFeedbackQueues.get(context, configuration.endpoint)
            } ?: return
            queues.append()
            scheduleConfigured(context)
        }
    }
}

/** 设备身份与会话标识；只使用非敏感信息。 */
object HubFeedbackIdentity {
    private const val PREFS = "hub_feedback_identity"
    private const val KEY_SESSION = "session_id"

    fun of(context: Context): HubClientIdentity = HubClientIdentity(
        client = "kantv",
        app = com.kantv.app.BuildConfig.VERSION_NAME,
        device = HubEndpointPolicy.deviceToken(android.os.Build.MODEL),
    )

    /** 进程级会话 uuid；缺失时生成并落库（只用于服务端聚合去重，不含任何个人标识）。 */
    fun sessionId(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY_SESSION, null)?.let { return it }
        val generated = java.util.UUID.randomUUID().toString()
        prefs.edit { putString(KEY_SESSION, generated) }
        return generated
    }
}
