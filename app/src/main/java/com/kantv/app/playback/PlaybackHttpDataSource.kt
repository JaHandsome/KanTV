package com.kantv.app.playback

import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.kantv.app.playback.HlsRangePolicy.Mode
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicBoolean

internal enum class HttpTimeouts(val connectMs: Int, val readMs: Int) {
    STARTUP(3_500, 5_000),
    MEDIA(5_000, 12_000),
    OTHER(5_000, 8_000),
}

/** Scoped to a MediaItem. Seeking to live retains the item and its parsers but starts a fresh attempt. */
@OptIn(UnstableApi::class)
internal class PlaybackHttpSession(
    headers: Map<String, String>,
    val worker: HlsRangeWorker,
    private val createHttp: (Map<String, String>, HttpTimeouts) -> HttpDataSource,
    val nowMs: () -> Long = SystemClock::elapsedRealtime,
    metrics: PlaybackAttemptMetrics? = null,
    private val rangeApplicable: Boolean = false,
) {
    var metrics = metrics
        private set
    val headers = headers.filterKeys { !it.equals("Connection", true) }
    val segments = HlsSegmentRegistry()
    private val active = mutableSetOf<PlaybackHttpTransfer>()
    private var closed = false
    private var rangesDisabled = false
    @Volatile var startedAtMs = nowMs()
        private set
    @Volatile var policy: HlsRangePolicy? = null
        private set

    @Synchronized
    fun firstFrame(renderTimeMs: Long): Boolean {
        if (closed || renderTimeMs < startedAtMs) return false
        if (policy == null) policy = HlsRangePolicy(if (rangeApplicable) metrics else null).also {
            if (rangesDisabled) it.coolDownUntil(Long.MAX_VALUE)
        }
        return true
    }

    @Synchronized
    fun disableRanges(attempt: HlsRangePolicy) {
        if (policy !== attempt) return
        rangesDisabled = true
        attempt.coolDownUntil(Long.MAX_VALUE)
    }

    fun factory(hlsDataType: Int? = null) = DataSource.Factory {
        PlaybackHttpDataSource(this, hlsDataType)
    }

    @Synchronized
    fun begin(spec: DataSpec, hlsDataType: Int?): PlaybackHttpTransfer {
        if (closed) throw InterruptedIOException()
        val uri = spec.uri.toString()
        val current = policy
        // DASH ParsingLoadable marks manifests with FLAG_ALLOW_GZIP. HLS carries the explicit type,
        // but HlsMediaChunk also uses the media source for EXT-X-MAP.
        val media = when (hlsDataType) {
            null -> !spec.isFlagSet(DataSpec.FLAG_ALLOW_GZIP)
            C.DATA_TYPE_MEDIA -> !segments.isInitialization(uri)
            else -> false
        }
        val timeouts = when {
            current == null -> HttpTimeouts.STARTUP
            media -> HttpTimeouts.MEDIA
            else -> HttpTimeouts.OTHER
        }
        val duration = if (current != null && hlsDataType == C.DATA_TYPE_MEDIA && media &&
            spec.httpMethod == DataSpec.HTTP_METHOD_GET && spec.httpBody == null &&
            spec.position == 0L && spec.length == C.LENGTH_UNSET.toLong() &&
            (uri.startsWith("https://", true) || uri.startsWith("http://", true)) &&
            headers.keys.none { it.equals("Range", true) } && spec.httpRequestHeaders.keys.none { it.equals("Range", true) }
        ) segments.durationMs(uri) else null
        return PlaybackHttpTransfer(
            this, createHttp(headers, timeouts), current.takeIf { duration != null }, duration ?: 0L, metrics,
        ).also { active.add(it) }
    }

    @Synchronized
    fun end(transfer: PlaybackHttpTransfer) {
        active.remove(transfer)
    }

    @Synchronized
    fun reset(metrics: PlaybackAttemptMetrics? = null) {
        this.metrics = metrics
        policy = null
        startedAtMs = nowMs()
        active.forEach { it.cancel() }
        active.clear()
    }

    @Synchronized
    fun close() {
        closed = true
        reset()
        segments.close()
    }
}

/** Media3 reuses a DataSource between chunks. Re-evaluate phase and headers at each open. */
@OptIn(UnstableApi::class)
private class PlaybackHttpDataSource(
    private val session: PlaybackHttpSession,
    private val hlsDataType: Int?,
) : BaseDataSource(true) {
    private var current: PlaybackHttpTransfer? = null
    private var started = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val transfer = session.begin(dataSpec, hlsDataType)
        current = transfer
        val length = try {
            transfer.open(dataSpec)
        } catch (failure: Exception) {
            try {
                close()
            } catch (closing: IOException) {
                failure.addSuppressed(closing)
            }
            throw failure
        }
        started = true
        transferStarted(dataSpec)
        return length
    }

    override fun getUri(): Uri? = current?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = current?.headers.orEmpty()

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = checkNotNull(current).read(buffer, offset, length)
        if (count > 0) bytesTransferred(count)
        return count
    }

    override fun close() {
        val transfer = current ?: return
        current = null
        try {
            transfer.close()
        } finally {
            session.end(transfer)
            if (started) {
                started = false
                transferEnded()
            }
        }
    }
}

/** One complete GET. The optional tail is never awaited and never reports a separate transfer. */
@OptIn(UnstableApi::class)
internal class PlaybackHttpTransfer(
    private val session: PlaybackHttpSession,
    private val main: HttpDataSource,
    private val policy: HlsRangePolicy?,
    private val durationMs: Long,
    private val metrics: PlaybackAttemptMetrics?,
) {
    private val start = session.nowMs()
    private val mode = policy?.modeAt(start)
    private var firstByteMs = -1L
    private var expected = C.LENGTH_UNSET.toLong()
    private var delivered = 0L
    private var measured = false
    private var mid = 0
    @Volatile private var tail: ByteArray? = null
    private val mainClosed = AtomicBoolean()
    @Volatile private var task: HlsRangeWorker.Task? = null
    @Volatile private var cancelled = false
    var uri: Uri? = null
        private set
    var headers: Map<String, List<String>> = emptyMap()
        private set

    fun open(spec: DataSpec): Long {
        if (cancelled) throw InterruptedIOException()
        expected = try {
            main.open(spec)
        } catch (failure: HttpDataSource.InvalidResponseCodeException) {
            if (failure.responseCode == 403 || failure.responseCode == 429) {
                val origin = HlsRangeRequest.originOf((main.uri ?: spec.uri).toString())
                if (origin != null) {
                    val delay = retryAfterMs(failure.headerFields.header("Retry-After"))
                    val until = session.worker.limitFromMain(origin, session.nowMs(), delay)
                    metrics?.onRateLimited()
                    policy?.coolDownUntil(until)
                }
            }
            throw failure
        }
        uri = main.uri
        headers = main.responseHeaders
        if (policy != null && (mode == Mode.PROBING || mode == Mode.DUAL) && policy.modeAt(session.nowMs()) == mode) {
            val request = HlsRangeRequest.from(
                spec.uri.toString(), uri.toString(), session.headers + spec.httpRequestHeaders,
                main.responseCode, headers,
            )
            if (request == null) {
                // An unsuitable full GET (e.g. a small segment) says nothing about Range support.
                policy.failed(session.nowMs())
            } else if (request.total.toLong() != expected) {
                session.disableRanges(policy)
            } else if (!cancelled) {
                mid = request.mid
                task = session.worker.start(request, session.nowMs) { failure ->
                    if (failure is HlsRateLimit) {
                        if (!failure.inherited) metrics?.onRateLimited()
                        policy.coolDownUntil(session.nowMs() + failure.durationMs)
                    } else {
                        session.disableRanges(policy)
                    }
                }
            }
        }
        if (cancelled) {
            task?.cancel()
            closeMain()
            throw InterruptedIOException()
        }
        return expected
    }

    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (cancelled) throw InterruptedIOException()
        if (length == 0) return 0
        updateTail()
        val bytes = tail
        // A reset can clear the tail after the loader has already discarded the main stream.
        if (cancelled) throw InterruptedIOException()
        if (bytes != null) {
            val index = delivered.toInt() - mid
            val count = minOf(length, bytes.size - index)
            if (count == 0) return C.RESULT_END_OF_INPUT
            bytes.copyInto(buffer, offset, index, index + count)
            delivered += count
            return count
        }
        val limit = if (task != null && delivered < mid) minOf(length, mid - delivered.toInt()) else length
        val count = main.read(buffer, offset, limit)
        if (cancelled) throw InterruptedIOException()
        if (count > 0) {
            if (delivered == 0L && mode == Mode.SINGLE) firstByteMs = session.nowMs()
            delivered += count
            updateTail()
        }
        if (mode == Mode.SINGLE && delivered > 0 &&
            (delivered == expected || expected == C.LENGTH_UNSET.toLong() && count == C.RESULT_END_OF_INPUT)
        ) measure()
        return count
    }

    // The range starts one response later. Keep consuming the GET while the tail catches up.
    private fun updateTail() {
        val pending = task ?: return
        if (cancelled || tail != null) return
        if (pending.failed || delivered == expected) {
            // A range completing during the last main read saved no bytes. Hard failures
            // already put the policy in cooldown and ignore this soft miss.
            task = null
            pending.cancel()
            policy?.failed(session.nowMs())
            return
        }
        if (delivered < mid) return
        // read() skips the overlap already delivered by the main connection.
        tail = pending.result ?: return
        measure()
        closeDiscardedMain()
    }

    private fun measure() {
        if (measured || cancelled || mode == null) return
        measured = true
        val now = session.nowMs()
        val bodyMs = if (firstByteMs >= 0) now - firstByteMs else 0L
        policy?.complete(mode, durationMs, now - start, bodyMs, now)
    }

    /** Called from the player thread. Only the loader may open, read or close the main DataSource. */
    fun cancel() {
        cancelled = true
        tail = null
        task?.cancel()
    }

    private fun closeDiscardedMain() {
        try {
            closeMain()
        } catch (_: IOException) {
            // The verified tail contains all remaining bytes.
        } catch (_: RuntimeException) {
            // A transport cleanup failure must not interrupt delivery of the verified tail.
        }
    }

    private fun closeMain() {
        if (mainClosed.compareAndSet(false, true)) main.close()
    }

    fun close() {
        cancelled = true
        task?.cancel()
        task = null
        tail = null
        closeMain()
    }
}
