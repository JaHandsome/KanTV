package com.kantv.app.catalog

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.lang.ref.SoftReference
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException

/**
 * 枢纽订阅元数据和两份正文。正文可能含敏感线路信息，只落本机私有存储，
 * 绝不写入日志、报告或仓库。
 */
data class HubSubscriptionState(
    val etag: String? = null,
    val seq: Long = 0L,
    /** 只有已落入 Room 的正文可以提供播放线路。 */
    val appliedPayload: String? = null,
    /** 最近收到、尚未应用的正文。etag 和 seq 始终对应最近收到的响应。 */
    val pendingPayload: String? = null,
    val lastAttemptAtMs: Long = 0L,
    val lastSuccessAtMs: Long = 0L,
    /** 最近一次真正应用到目录的 seq；用于「从未成功过」判定。 */
    val lastAppliedSeq: Long = 0L,
    /**
     * 最近一次真正应用到目录时的 ETag。
     * 服务端 seq 来自产物 mtime，订阅正文可以变而 seq 不动；只比较 seq 会把
     * 播放期间缓存的新正文当成已经应用过。
     */
    val lastAppliedEtag: String? = null,
    /** 固定枚举状态码，永不包含异常文本或 URL。 */
    val status: String = HubSubscriptionStatus.NEVER_FETCHED,
    /**
     * 最近一次成功订阅里 `signed_params.fingerprint`（P0-2 方案 C）；
     * 服务端未投递 / 旧版服务端时为 null。用于检测服务端 url_key 语义切换。
     */
    val signedParamsFingerprint: String? = null,
    /** 连续瞬时失败次数，用于 30s -> 2m -> 5m 退避；成功后清零。 */
    val consecutiveFailures: Int = 0,
    /** 下次允许自动重试的时间戳（由失败退避或 HTTP 503 Retry-After 计算）；0 表示按常规间隔。 */
    val nextRetryAtMs: Long = 0L,
) {
    val hasSuccessfulSubscription: Boolean
        get() = lastSuccessAtMs > 0L && (hasPendingApply || !appliedPayload.isNullOrBlank())

    val hasPendingApply: Boolean get() = !pendingPayload.isNullOrBlank()
}

object HubSubscriptionStatus {
    const val NEVER_FETCHED = "NEVER_FETCHED"
    const val UPDATING = "UPDATING"
    const val SUCCESS = "SUCCESS"
    const val NOT_MODIFIED = "NOT_MODIFIED"
    const val SCHEMA_UNSUPPORTED = "SCHEMA_UNSUPPORTED"
    const val INVALID_PAYLOAD = "INVALID_PAYLOAD"
    const val TOO_LARGE = "TOO_LARGE"
    const val CONTENT_TYPE_INVALID = "CONTENT_TYPE_INVALID"
    const val NETWORK_TIMEOUT = "NETWORK_TIMEOUT"
    const val NETWORK_UNAVAILABLE = "NETWORK_UNAVAILABLE"
    const val NETWORK_IO = "NETWORK_IO"
    const val NETWORK_BLOCKED = "NETWORK_BLOCKED"
    const val STORAGE_IO = "STORAGE_IO"
    const val ENDPOINT_INVALID = "ENDPOINT_INVALID"

    /** HTTP 状态码统一格式化为 HTTP_<code>，与 PlaylistRefreshStatus 习惯保持一致。 */
    fun http(status: Int): String = "HTTP_${status.coerceIn(100, 599)}"

    /** 异常 → 固定状态码；绝不透出异常文本、URL 或请求头。 */
    fun from(failure: Throwable): String = when (failure) {
        is CancellationException -> throw failure
        is SocketTimeoutException -> NETWORK_TIMEOUT
        is UnknownHostException, is ConnectException, is SSLException -> NETWORK_UNAVAILABLE
        is SecurityException -> NETWORK_BLOCKED
        is IOException -> NETWORK_IO
        else -> NETWORK_IO
    }
}

interface HubSubscriptionPersistence {
    fun read(): HubSubscriptionState?
    fun readAppliedPayload(): String? = read()?.appliedPayload
    fun write(state: HubSubscriptionState)
    /** 尝试、304 和失败只需更新元数据，不重写任何正文。 */
    fun writeMetadata(state: HubSubscriptionState) = write(state)
    fun clear()
}

class InMemoryHubSubscriptionPersistence(@Volatile private var state: HubSubscriptionState? = null) : HubSubscriptionPersistence {
    override fun read(): HubSubscriptionState? = state

    override fun write(state: HubSubscriptionState) {
        this.state = state
    }

    override fun clear() {
        state = null
    }
}

class SharedPreferencesHubSubscriptionPersistence internal constructor(
    private val prefs: android.content.SharedPreferences,
    private val payloadFile: File,
) : HubSubscriptionPersistence {
    private val pendingFile = File(payloadFile.parentFile, PENDING_FILE_NAME)
    private val alternatePendingFile = File(payloadFile.parentFile, payloadFile.name + ".pending")
    @Volatile
    internal var diskReadCount: Int = 0
        private set

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        File(context.applicationContext.filesDir, PAYLOAD_FILE_NAME),
    )

    // 换源和兜底只需已应用的正文，避免在播放时额外读取最多 8 MiB 的待应用文件。
    override fun readAppliedPayload(): String? = synchronized(fileLock) {
        if (!prefs.contains(KEY_STATUS) || legacyPending()) return null
        // 搜索会逐频道取别名和徽章。文件未变时复用已应用正文，避免每个查询都读完整文件。
        readPayloadCached()
    }

    override fun read(): HubSubscriptionState? = synchronized(fileLock) {
        if (!prefs.contains(KEY_STATUS)) return null
        // 双槽版本已保存独立的待应用文件，不能把它和已应用文件一起按旧水位隔离。
        if (prefs.getBoolean(KEY_PENDING, false) && !pendingFile.isFile && alternatePendingFile.isFile) {
            replaceFile(alternatePendingFile, pendingFile)
            storedPayloads.remove(cacheKey(alternatePendingFile))
            storedPayloads.remove(cacheKey(pendingFile))
        }
        val quarantine = legacyPending()
        val body = readPayloadCached()
        if (quarantine && body != null && payloadFile.isFile) {
            replaceFile(payloadFile, pendingFile)
            storedPayloads.remove(cacheKey(payloadFile))
            storedPayloads[cacheKey(pendingFile)] = StoredPayload(pendingFile, body)
        }
        HubSubscriptionState(
            etag = prefs.getString(KEY_ETAG, null),
            seq = prefs.getLong(KEY_SEQ, 0L),
            appliedPayload = if (quarantine) null else body,
            pendingPayload = when {
                quarantine -> body
                prefs.getBoolean(KEY_PENDING, true) -> knownPayload(pendingFile) ?: readPayloadFile(pendingFile)
                else -> null
            },
            lastAttemptAtMs = prefs.getLong(KEY_ATTEMPT, 0L),
            lastSuccessAtMs = prefs.getLong(KEY_SUCCESS, 0L),
            lastAppliedSeq = prefs.getLong(KEY_APPLIED_SEQ, 0L),
            lastAppliedEtag = prefs.getString(KEY_APPLIED_ETAG, null),
            status = prefs.getString(KEY_STATUS, HubSubscriptionStatus.NEVER_FETCHED)
                ?: HubSubscriptionStatus.NEVER_FETCHED,
            signedParamsFingerprint = prefs.getString(KEY_SIGNED_PARAMS_FP, null),
            consecutiveFailures = prefs.getInt(KEY_CONSECUTIVE_FAILURES, 0),
            nextRetryAtMs = prefs.getLong(KEY_NEXT_RETRY_AT, 0L),
        )
    }

    /** 单槽旧版可能用新响应覆盖已应用文件。水位不符时只允许补应用读取。 */
    private fun legacyPending(): Boolean {
        if (prefs.contains(KEY_PENDING) || pendingFile.isFile) return false
        val appliedTag = prefs.getString(KEY_APPLIED_ETAG, null)
        val latestTag = prefs.getString(KEY_ETAG, null)
        return prefs.getLong(KEY_SEQ, 0L) != prefs.getLong(KEY_APPLIED_SEQ, 0L) ||
            (appliedTag != null && !latestTag.isNullOrEmpty() && latestTag != appliedTag)
    }

    override fun write(state: HubSubscriptionState) = synchronized(fileLock) {
        // 补应用时先原子替换已应用文件，失败时保留上一份正文和待应用快照。
        if (state.pendingPayload != null) writePayload(pendingFile, state.pendingPayload)
        writePayload(payloadFile, state.appliedPayload)
        persistMetadata(state, bodiesWritten = true)
        if (!state.hasPendingApply) writePayload(pendingFile, null)
    }

    override fun writeMetadata(state: HubSubscriptionState) = synchronized(fileLock) {
        persistMetadata(state, bodiesWritten = false)
    }

    private fun persistMetadata(state: HubSubscriptionState, bodiesWritten: Boolean) {
        val editor = prefs.edit().apply {
            // 仅更新时钟与状态时，保留未迁移的旧正文和原来的存储格式。
            if (bodiesWritten) {
                putBoolean(KEY_PENDING, state.hasPendingApply)
                remove(KEY_PAYLOAD)
            }
            putString(KEY_STATUS, state.status)
            putLong(KEY_SEQ, state.seq)
            putLong(KEY_ATTEMPT, state.lastAttemptAtMs)
            putLong(KEY_SUCCESS, state.lastSuccessAtMs)
            putLong(KEY_APPLIED_SEQ, state.lastAppliedSeq)
            putInt(KEY_CONSECUTIVE_FAILURES, state.consecutiveFailures)
            putLong(KEY_NEXT_RETRY_AT, state.nextRetryAtMs)
            if (state.etag == null) remove(KEY_ETAG) else putString(KEY_ETAG, state.etag)
            if (state.lastAppliedEtag == null) remove(KEY_APPLIED_ETAG) else putString(KEY_APPLIED_ETAG, state.lastAppliedEtag)
            if (state.signedParamsFingerprint == null) {
                remove(KEY_SIGNED_PARAMS_FP)
            } else {
                putString(KEY_SIGNED_PARAMS_FP, state.signedParamsFingerprint)
            }
        }
        if (bodiesWritten) {
            if (!editor.commit()) throw IOException("Hub metadata commit failed")
        } else {
            editor.apply()
        }
    }

    // The body can be up to 8 MiB. SoftReference keeps it warm across checks while allowing GC under OOM pressure.
    private class StoredPayload(file: File, payload: String) {
        val text = SoftReference(payload)
        val size = file.length()
        val modified = file.lastModified()
    }

    private fun cacheKey(file: File): String = file.absolutePath

    private fun knownPayload(file: File): String? {
        val key = cacheKey(file)
        val known = storedPayloads[key] ?: return null
        if (!file.isFile || known.size != file.length() || known.modified != file.lastModified()) {
            storedPayloads.remove(key)
            return null
        }
        return known.text.get()
    }

    private fun readPayloadFile(file: File): String? {
        if (!file.isFile) {
            storedPayloads.remove(cacheKey(file))
            return null
        }
        val text = runCatching {
            diskReadCount++
            file.readText(Charsets.UTF_8)
        }.getOrNull()
        val key = cacheKey(file)
        if (text == null) storedPayloads.remove(key) else storedPayloads[key] = StoredPayload(file, text)
        return text
    }

    private fun readPayloadCached(): String? {
        val fromFile = knownPayload(payloadFile) ?: readPayloadFile(payloadFile)
        if (!prefs.contains(KEY_PAYLOAD)) return fromFile
        val legacy = prefs.getString(KEY_PAYLOAD, null) ?: return fromFile
        if (fromFile == null && runCatching { writePayload(payloadFile, legacy) }.isFailure) return legacy
        prefs.edit { remove(KEY_PAYLOAD) }
        return fromFile ?: legacy
    }

    /** The previous payload remains readable until the same-directory atomic move succeeds. */
    private fun writePayload(file: File, payload: String?) {
        if (payload == null) {
            Files.deleteIfExists(file.toPath())
            storedPayloads.remove(cacheKey(file))
            return
        }
        if ((knownPayload(file) ?: readPayloadFile(file)) == payload) return
        val tmp = File(file.parentFile, file.name + ".tmp")
        try {
            tmp.outputStream().use { output ->
                output.write(payload.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            replaceFile(tmp, file)
            storedPayloads[cacheKey(file)] = StoredPayload(file, payload)
        } catch (failure: IOException) {
            if (tmp.isFile) runCatching { tmp.delete() }
            throw failure
        }
    }

    private fun replaceFile(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    override fun clear() = synchronized(fileLock) {
        if (!prefs.edit().clear().commit()) throw IOException("Hub metadata clear failed")
        writePayload(payloadFile, null)
        writePayload(pendingFile, null)
        writePayload(alternatePendingFile, null)
    }

    private companion object {
        val fileLock = Any()
        // 按规范路径缓存正文（最多 8 条 LRU，避免测试中临时路径堆积）；所有实例在同一把锁下共享。
        val storedPayloads = object : LinkedHashMap<String, StoredPayload>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, StoredPayload>?): Boolean = size > 8
        }
        const val PREFS_NAME = "hub_subscription"
        const val PAYLOAD_FILE_NAME = "hub_subscription_payload.json"
        const val PENDING_FILE_NAME = "hub_subscription_pending_payload.json"
        const val KEY_ETAG = "etag"
        const val KEY_SEQ = "seq"
        const val KEY_PAYLOAD = "payload"
        const val KEY_PENDING = "has_pending_payload"
        const val KEY_ATTEMPT = "last_attempt_at_ms"
        const val KEY_SUCCESS = "last_success_at_ms"
        const val KEY_APPLIED_SEQ = "last_applied_seq"
        const val KEY_APPLIED_ETAG = "last_applied_etag"
        const val KEY_STATUS = "status"
        const val KEY_SIGNED_PARAMS_FP = "signed_params_fingerprint"
        const val KEY_CONSECUTIVE_FAILURES = "consecutive_failures"
        const val KEY_NEXT_RETRY_AT = "next_retry_at_ms"
    }
}

/** 只在本进程比较尝试顺序。墙钟只用于持久化刷新时间和退避。 */
internal data class HubAttempt(
    val token: Long,
    val clearEpoch: Long,
    val previous: HubSubscriptionState,
)

class HubSubscriptionStore(
    private val persistence: HubSubscriptionPersistence = InMemoryHubSubscriptionPersistence(),
) {
    private val mutation = Mutex()
    private val sequence = AtomicLong()
    @Volatile private var clearEpoch = 0L
    private var activeAttempt: HubAttempt? = null

    // 即使断开再连到同一地址，旧请求也不能写回新目录。
    internal val generation: Long get() = clearEpoch

    fun state(): HubSubscriptionState = persistence.read() ?: HubSubscriptionState()

    internal fun appliedPayload(): String? = persistence.readAppliedPayload()

    /**
     * 串行化「记下一次尝试」和「把响应写进目录」。
     * 网络请求留在锁外；否则后返回的旧响应会在序号检查之后仍把目录改回去。
     */
    internal suspend fun <T> mutate(block: suspend () -> T): T = mutation.withLock { block() }

    // 强制同步与配对都能取代正在拉取的请求，回滚时不能恢复失效的 UPDATING。
    private fun attemptBaseline(previous: HubSubscriptionState): HubSubscriptionState =
        if (previous.status == HubSubscriptionStatus.UPDATING) {
            activeAttempt?.previous ?: previous.copy(
                lastAttemptAtMs = 0L,
                status = if (previous.hasSuccessfulSubscription) {
                    HubSubscriptionStatus.SUCCESS
                } else {
                    HubSubscriptionStatus.NEVER_FETCHED
                },
            )
        } else {
            previous
        }

    internal fun recordAttempt(nowMs: Long): HubAttempt {
        val previous = state()
        val attempt = HubAttempt(sequence.incrementAndGet(), clearEpoch, attemptBaseline(previous))
        persistence.writeMetadata(
            previous.copy(lastAttemptAtMs = nowMs, status = HubSubscriptionStatus.UPDATING, nextRetryAtMs = 0L),
        )
        activeAttempt = attempt
        return attempt
    }

    private fun isCurrent(attempt: HubAttempt): Boolean =
        attempt.clearEpoch == clearEpoch && activeAttempt?.token == attempt.token

    internal suspend fun <T : Any> complete(attempt: HubAttempt, apply: suspend () -> T): T? = mutate {
        if (!isCurrent(attempt)) return@mutate null
        try {
            apply().also { activeAttempt = null }
        } catch (failure: Exception) {
            // 取消时保留令牌供 NonCancellable 回滚核对。
            if (failure !is CancellationException) activeAttempt = null
            throw failure
        }
    }

    internal fun rollbackAttempt(attempt: HubAttempt) {
        if (!isCurrent(attempt)) return
        val current = state()
        val previous = attempt.previous
        // 在途期间可能补应用了旧版 pending，不能回滚正文或已应用水位。
        persistence.writeMetadata(
            current.copy(
                lastAttemptAtMs = previous.lastAttemptAtMs,
                status = if (current.status == HubSubscriptionStatus.UPDATING) previous.status else current.status,
                nextRetryAtMs = previous.nextRetryAtMs,
            ),
        )
        activeAttempt = null
    }

    internal fun restorePublication(previous: HubSubscriptionState) {
        if (state() != previous) persistence.write(previous)
    }

    /** 记录一次失败；只保存固定状态码，保留上一次成功结果，并按退避/Retry-After 计算下次重试时间。 */
    fun recordFailure(
        status: String,
        nowMs: Long,
        retryAfterSeconds: Long? = null,
    ): HubSubscriptionState {
        val previous = state()
        val schemaUnsupported = status == HubSubscriptionStatus.SCHEMA_UNSUPPORTED
        val failures = if (schemaUnsupported) 0 else previous.consecutiveFailures + 1
        val nextRetryAt = when {
            schemaUnsupported -> nowMs + HubRefreshPolicy.REFRESH_INTERVAL_MS
            retryAfterSeconds != null -> nowMs + (retryAfterSeconds.coerceAtLeast(0L) * 1_000L)
                .coerceAtMost(HubRefreshPolicy.MAX_RETRY_AFTER_MS)
            else -> nowMs + HubRefreshPolicy.failureBackoffMs(failures)
        }
        val updated = previous.copy(
            lastAttemptAtMs = nowMs,
            status = status,
            consecutiveFailures = failures,
            nextRetryAtMs = nextRetryAt,
        )
        persistence.writeMetadata(updated)
        return updated
    }

    /** 记录一次 304：不重建目录，也不改变 etag/payload，同时清除失败退避状态。 */
    fun recordNotModified(nowMs: Long): HubSubscriptionState {
        val previous = state()
        val updated = previous.copy(
            lastAttemptAtMs = nowMs,
            status = HubSubscriptionStatus.NOT_MODIFIED,
            consecutiveFailures = 0,
            nextRetryAtMs = 0L,
        )
        persistence.writeMetadata(updated)
        return updated
    }

    /** 记录一次成功解析。 */
    fun recordSuccess(
        payload: String,
        etag: String?,
        seq: Long,
        nowMs: Long,
        applied: Boolean,
        signedParamsFingerprint: String? = null,
        preserveFreshness: Boolean = false,
    ): HubSubscriptionState {
        val previous = state()
        val resolvedEtag = etag ?: previous.etag
        val updated = previous.copy(
            etag = resolvedEtag,
            seq = seq,
            appliedPayload = if (applied) payload else previous.appliedPayload,
            pendingPayload = if (applied) null else payload,
            lastAttemptAtMs = if (preserveFreshness) previous.lastAttemptAtMs else nowMs,
            // 补应用同一份正文时不把新鲜度拨到停播时刻，否则两小时强制重拉会被推迟。
            lastSuccessAtMs = if (preserveFreshness && previous.lastSuccessAtMs > 0L) {
                previous.lastSuccessAtMs
            } else {
                nowMs
            },
            lastAppliedSeq = if (applied) seq else previous.lastAppliedSeq,
            lastAppliedEtag = if (applied) resolvedEtag else previous.lastAppliedEtag,
            status = HubSubscriptionStatus.SUCCESS,
            // 服务端投递了指纹才更新锚点；未投递（旧版服务端）保留旧值
            signedParamsFingerprint = signedParamsFingerprint ?: previous.signedParamsFingerprint,
            consecutiveFailures = 0,
            nextRetryAtMs = 0L,
        )
        persistence.write(updated)
        return updated
    }

    /** 清空订阅元数据与 payload 文件（升级残留防御）；不碰 Room 目录、EPG 与用户订阅。 */
    suspend fun clear() = mutate { clearLocked() }

    /** 配对发布同样会取代旧请求，即使端点未变也不能让旧响应覆盖新正文。 */
    internal fun supersedeAttemptLocked(): HubSubscriptionState {
        val baseline = attemptBaseline(state())
        activeAttempt = null
        return baseline
    }

    /** 配对和断开已在 mutate 内，不能重复获取非重入锁。 */
    internal fun clearLocked() {
        clearEpoch++
        activeAttempt = null
        persistence.clear()
    }
}
