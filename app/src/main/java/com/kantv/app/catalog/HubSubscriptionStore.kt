package com.kantv.app.catalog

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.WeakHashMap
import javax.net.ssl.SSLException

/**
 * 枢纽订阅的本地状态。字段全部是**安全的运行元数据**：etag/seq/时间戳/状态码，
 * 以及已应用和待应用的两份服务端原文。etag / seq 跟随最新成功拉取的版本。
 *
 * payload 只包含频道清单与线路地址，属于项目既有的「不得提交仓库」范畴，
 * 因此只落本机私有存储，绝不写入日志、报告或仓库。
 */
data class HubSubscriptionState(
    val etag: String? = null,
    val seq: Long = 0L,
    /** 与已应用目录对应的快照，供播放路由读取。 */
    val payload: String? = null,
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
) {
    val hasSuccessfulSubscription: Boolean
        get() = lastSuccessAtMs > 0L && (!payload.isNullOrBlank() || !pendingPayload.isNullOrBlank())

    /** 旧版只写一份正文，需通过 seq 和 ETag 识别升级前尚未应用的订阅。 */
    val hasPendingApply: Boolean
        get() = !pendingPayload.isNullOrBlank() ||
            (!payload.isNullOrBlank() &&
                (seq != lastAppliedSeq || (lastAppliedEtag != null && !etag.isNullOrEmpty() && etag != lastAppliedEtag)))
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
    const val ENDPOINT_INVALID = "ENDPOINT_INVALID"

    /** HTTP 状态码统一格式化为 HTTP_<code>，与 PlaylistRefreshStatus 习惯保持一致。 */
    fun http(status: Int): String = "HTTP_${status.coerceIn(100, 599)}"

    /** 异常 → 固定状态码；绝不透出异常文本、URL 或请求头。 */
    fun from(failure: Throwable): String = when (failure) {
        is SocketTimeoutException -> NETWORK_TIMEOUT
        is UnknownHostException, is ConnectException, is SSLException -> NETWORK_UNAVAILABLE
        is SecurityException -> NETWORK_BLOCKED
        is IOException -> NETWORK_IO
        else -> NETWORK_IO
    }
}

interface HubSubscriptionPersistence {
    fun read(): HubSubscriptionState?
    fun readAppliedPayload(): String? = read()?.payload
    fun write(state: HubSubscriptionState)
    fun clear()
}

class InMemoryHubSubscriptionPersistence(private var state: HubSubscriptionState? = null) : HubSubscriptionPersistence {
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

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        File(context.applicationContext.filesDir, PAYLOAD_FILE_NAME),
    )

    // 换源和兜底只需已应用的正文，避免在播放时额外读取最多 8 MiB 的待应用文件。
    override fun readAppliedPayload(): String? = synchronized(fileLock) {
        if (prefs.contains(KEY_STATUS)) readPayload() else null
    }

    override fun read(): HubSubscriptionState? = synchronized(fileLock) {
        if (!prefs.contains(KEY_STATUS)) return null
        HubSubscriptionState(
            etag = prefs.getString(KEY_ETAG, null),
            seq = prefs.getLong(KEY_SEQ, 0L),
            payload = readPayload(),
            pendingPayload = readPayloadFile(pendingFile),
            lastAttemptAtMs = prefs.getLong(KEY_ATTEMPT, 0L),
            lastSuccessAtMs = prefs.getLong(KEY_SUCCESS, 0L),
            lastAppliedSeq = prefs.getLong(KEY_APPLIED_SEQ, 0L),
            lastAppliedEtag = prefs.getString(KEY_APPLIED_ETAG, null),
            status = prefs.getString(KEY_STATUS, HubSubscriptionStatus.NEVER_FETCHED)
                ?: HubSubscriptionStatus.NEVER_FETCHED,
            signedParamsFingerprint = prefs.getString(KEY_SIGNED_PARAMS_FP, null),
        )
    }

    override fun write(state: HubSubscriptionState) = synchronized(fileLock) {
        writePayload(payloadFile, state.payload)
        writePayload(pendingFile, state.pendingPayload)
        prefs.edit(commit = true) {
            putString(KEY_STATUS, state.status)
            putLong(KEY_SEQ, state.seq)
            putLong(KEY_ATTEMPT, state.lastAttemptAtMs)
            putLong(KEY_SUCCESS, state.lastSuccessAtMs)
            putLong(KEY_APPLIED_SEQ, state.lastAppliedSeq)
            if (state.etag == null) remove(KEY_ETAG) else putString(KEY_ETAG, state.etag)
            if (state.lastAppliedEtag == null) remove(KEY_APPLIED_ETAG) else putString(KEY_APPLIED_ETAG, state.lastAppliedEtag)
            remove(KEY_PAYLOAD)
            if (state.signedParamsFingerprint == null) {
                remove(KEY_SIGNED_PARAMS_FP)
            } else {
                putString(KEY_SIGNED_PARAMS_FP, state.signedParamsFingerprint)
            }
        }
    }

    // The body can be 8 MiB. Avoid pinning it between store operations.
    private class StoredPayload(file: File, payload: String) {
        val text = WeakReference(payload)
        val size = file.length()
        val modified = file.lastModified()
    }

    private fun matchesPayload(file: File, payload: String): Boolean {
        if (!file.isFile) return false
        val known = storedPayloads[file]
        if (known != null && known.size == file.length() && known.modified == file.lastModified()) {
            known.text.get()?.let { return it == payload }
        }
        return readPayloadFile(file) == payload
    }

    private fun readPayloadFile(file: File): String? = runCatching {
        if (file.isFile) file.readText(Charsets.UTF_8) else null
    }.getOrNull().also { text ->
        if (text == null) storedPayloads.remove(file) else storedPayloads[file] = StoredPayload(file, text)
    }

    private fun readPayload(): String? {
        val fromFile = readPayloadFile(payloadFile)
        val legacy = prefs.getString(KEY_PAYLOAD, null) ?: return fromFile
        if (fromFile == null && runCatching { writePayload(payloadFile, legacy) }.isFailure) return legacy
        prefs.edit { remove(KEY_PAYLOAD) }
        return fromFile ?: legacy
    }

    /** The previous payload remains readable until the same-directory atomic move succeeds. */
    private fun writePayload(file: File, payload: String?) {
        if (payload == null) {
            Files.deleteIfExists(file.toPath())
            storedPayloads.remove(file)
            return
        }
        if (matchesPayload(file, payload)) return
        val tmp = File(file.parentFile, file.name + ".tmp")
        try {
            tmp.outputStream().use { output ->
                output.write(payload.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            storedPayloads[file] = StoredPayload(file, payload)
        } catch (failure: IOException) {
            if (tmp.isFile) runCatching { tmp.delete() }
            throw failure
        }
    }

    override fun clear() = synchronized(fileLock) {
        prefs.edit(commit = true) { clear() }
        writePayload(payloadFile, null)
        writePayload(pendingFile, null)
    }

    private companion object {
        val fileLock = Any()
        // All instances share the same files. Only skip writes, never cache reads.
        val storedPayloads = WeakHashMap<File, StoredPayload>()
        const val PREFS_NAME = "hub_subscription"
        const val PAYLOAD_FILE_NAME = "hub_subscription_payload.json"
        const val PENDING_FILE_NAME = "hub_subscription_pending_payload.json"
        const val KEY_ETAG = "etag"
        const val KEY_SEQ = "seq"
        const val KEY_PAYLOAD = "payload"
        const val KEY_ATTEMPT = "last_attempt_at_ms"
        const val KEY_SUCCESS = "last_success_at_ms"
        const val KEY_APPLIED_SEQ = "last_applied_seq"
        const val KEY_APPLIED_ETAG = "last_applied_etag"
        const val KEY_STATUS = "status"
        const val KEY_SIGNED_PARAMS_FP = "signed_params_fingerprint"
    }
}

/**
 * 订阅状态读写。所有成功写入都要求「时间不倒退」，避免过期响应覆盖新结果
 * （与 [CatalogRepository] 对 M3U 刷新的既有语义保持一致）。
 */
class HubSubscriptionStore(
    private val persistence: HubSubscriptionPersistence = InMemoryHubSubscriptionPersistence(),
) {
    private val mutation = Mutex()

    fun state(): HubSubscriptionState = persistence.read() ?: HubSubscriptionState()

    internal fun appliedPayload(): String? = persistence.readAppliedPayload()

    /**
     * 串行化「记下一次尝试」和「把响应写进目录」。
     * 网络请求留在锁外；否则后返回的旧响应会在时间戳检查之后仍把目录改回去。
     */
    internal suspend fun <T> mutate(block: suspend () -> T): T = mutation.withLock { block() }

    /** 记录一次拉取尝试；新尝试时间戳更旧时忽略（过期响应不覆盖新结果）。 */
    fun recordAttempt(nowMs: Long): HubSubscriptionState {
        val previous = state()
        if (nowMs < previous.lastAttemptAtMs) return previous
        val updated = previous.copy(lastAttemptAtMs = nowMs, status = HubSubscriptionStatus.UPDATING)
        persistence.write(updated)
        return updated
    }

    /** 记录一次失败；只保存固定状态码，保留上一次成功结果。 */
    fun recordFailure(status: String, nowMs: Long): HubSubscriptionState {
        val previous = state()
        if (nowMs < previous.lastAttemptAtMs) return previous
        val updated = previous.copy(lastAttemptAtMs = nowMs, status = status)
        persistence.write(updated)
        return updated
    }

    /** 记录一次 304：不重建目录，也不改变 etag/payload。 */
    fun recordNotModified(nowMs: Long): HubSubscriptionState {
        val previous = state()
        if (nowMs < previous.lastAttemptAtMs) return previous
        val updated = previous.copy(lastAttemptAtMs = nowMs, status = HubSubscriptionStatus.NOT_MODIFIED)
        persistence.write(updated)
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
        // 补应用使用锁内已接受的正文。后续拉取的尝试时间不能阻止它与目录同步生效。
        if (!preserveFreshness && nowMs < previous.lastAttemptAtMs) return previous
        val resolvedEtag = etag ?: previous.etag
        val updated = previous.copy(
            etag = resolvedEtag,
            seq = seq,
            payload = if (applied) payload else previous.payload,
            pendingPayload = if (applied) null else payload,
            // 尝试时钟只由 recordAttempt 推进。补应用的墙钟更晚，若写进 lastAttempt，
            // 会把已经在路上的那次刷新判成过期响应丢掉。
            lastAttemptAtMs = previous.lastAttemptAtMs.takeIf { it > 0L } ?: nowMs,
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
        )
        persistence.write(updated)
        return updated
    }

    /** 清空订阅元数据与 payload 文件（升级残留防御）；不碰 Room 目录、EPG 与用户订阅。 */
    fun clear() = persistence.clear()
}
