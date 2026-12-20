package com.kantv.app.playback

import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.ProtocolException
import java.net.URI
import java.net.URL
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private const val MIB = 1024 * 1024
private const val MIN_LIMIT_MS = 300_000L
private const val MAX_LIMIT_MS = 86_400_000L

internal class HlsRateLimit(val durationMs: Long, val inherited: Boolean = false) : IOException()

internal fun retryAfterMs(value: String?, wallTimeMs: Long = System.currentTimeMillis()): Long {
    val text = value?.trim()?.takeIf { it.isNotEmpty() } ?: return MIN_LIMIT_MS
    val delay = if (text.all { it in '0'..'9' }) {
        (text.toLongOrNull() ?: Long.MAX_VALUE).coerceAtMost(MAX_LIMIT_MS / 1_000) * 1_000
    } else {
        try {
            ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - wallTimeMs
        } catch (_: DateTimeParseException) {
            return MIN_LIMIT_MS
        }
    }
    return delay.coerceIn(MIN_LIMIT_MS, MAX_LIMIT_MS)
}

private fun URL.origin() = "${protocol.lowercase()}://${host.lowercase()}:${if (port == -1) defaultPort else port}"

// Reject ambiguous validators and length fields, including mixed-case duplicates.
internal fun Map<out String?, List<String>>.header(name: String): String? {
    var value: String? = null
    for ((key, values) in this) {
        if (!name.equals(key, ignoreCase = true)) continue
        if (value != null || values.size != 1) return ""
        value = values.single().trim()
    }
    return value
}

private fun Map<out String?, List<String>>.identityEncoded() =
    header("Content-Encoding")?.equals("identity", ignoreCase = true) != false

internal class HlsRangeRequest private constructor(
    val url: URL,
    private val headers: Map<String, String>,
    val total: Int,
    private val etag: String?,
    private val modified: String?,
) {
    val origin = url.origin()
    val mid = total / 2
    private val size = total - mid

    companion object {
        fun from(
            originalUri: String,
            finalUri: String,
            requestHeaders: Map<String, String>,
            status: Int,
            response: Map<String, List<String>>,
        ): HlsRangeRequest? {
            if (status != 200 || !response.identityEncoded() ||
                response.header("Content-Range") != null || response.header("Transfer-Encoding") != null
            ) return null
            val length = response.header("Content-Length")?.toIntOrNull() ?: return null
            if (length !in MIB..16 * MIB) return null
            if (response.header("Accept-Ranges")?.split(',')?.none { it.trim().equals("bytes", true) } != false) {
                return null
            }
            val tag = response.header("ETag")?.takeIf {
                it.length >= 2 && it.first() == '"' && it.last() == '"' &&
                    it.substring(1, it.lastIndex).none { c -> c <= ' ' || c == '"' || c == '\u007f' }
            }
            val modified = response.header("Last-Modified")?.takeIf { it.isNotBlank() }
            if (tag == null && modified == null) return null
            val original = httpUrl(originalUri) ?: return null
            val target = httpUrl(finalUri) ?: return null
            val sameOrigin = original.origin() == target.origin()
            val headers = requestHeaders.filterKeys { key ->
                when (key.lowercase()) {
                    "authorization", "proxy-authorization", "cookie" -> sameOrigin
                    "range", "if-range", "accept-encoding", "connection", "host", "content-length" -> false
                    else -> true
                }
            }
            return HlsRangeRequest(target, headers, length, tag, modified)
        }

        fun originOf(uri: String): String? = httpUrl(uri)?.origin()

        private fun httpUrl(uri: String): URL? = try {
            URI.create(uri).takeIf {
                it.host != null && it.userInfo == null &&
                    (it.scheme.equals("http", true) || it.scheme.equals("https", true))
            }?.toURL()
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: MalformedURLException) {
            null
        }
    }

    // Inspect status before opening the stream. DefaultHttpDataSource would skip mid bytes on a 200.
    fun download(connection: HttpURLConnection): ByteArray {
        connection.instanceFollowRedirects = false
        connection.connectTimeout = HttpTimeouts.MEDIA.connectMs
        connection.readTimeout = HttpTimeouts.MEDIA.readMs
        headers.forEach(connection::setRequestProperty)
        connection.setRequestProperty("Accept-Encoding", "identity")
        connection.setRequestProperty("Range", "bytes=$mid-${total - 1}")
        connection.setRequestProperty("If-Range", etag ?: requireNotNull(modified))
        when (connection.responseCode) {
            403, 429 -> throw HlsRateLimit(retryAfterMs(connection.headerFields.header("Retry-After")))
            206 -> Unit
            else -> throw ProtocolException()
        }
        val response = connection.headerFields
        if (!response.identityEncoded() ||
            response.header("Content-Range") != "bytes $mid-${total - 1}/$total" ||
            response.header("Content-Length")?.let { it.toIntOrNull() != size } == true ||
            etag != null && response.header("ETag")?.let { it != etag } == true ||
            modified != null && response.header("Last-Modified")?.let { it != modified } == true
        ) throw ProtocolException()
        check(size <= 8 * MIB)
        val buffer = ByteArray(size)
        connection.inputStream.use { input ->
            var offset = 0
            while (offset < size) {
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                val count = input.read(buffer, offset, size - offset)
                if (count <= 0) throw ProtocolException()
                offset += count
            }
            if (input.read() != -1) throw ProtocolException()
        }
        return buffer
    }
}

/** No queue: a retiring transfer must never delay another segment or survive as queued work. */
internal class HlsRangeWorker(
    private val connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    private val executor = ThreadPoolExecutor(
        0, 1, 30, TimeUnit.SECONDS, SynchronousQueue(),
        ThreadFactory { job -> Thread(job, "KanTV-HlsRange").apply { isDaemon = true } },
    )
    // Keep the slot while Media3 drains a completed tail, including across concurrent renditions.
    private val owner = AtomicReference<Task?>()

    // The engine retains this worker across opens. Store only the actual HTTP origin.
    private val blockedUntil = mutableMapOf<String, Long>()

    @Synchronized
    private fun limit(origin: String, nowMs: Long, durationMs: Long): Long {
        blockedUntil.values.removeAll { it <= nowMs }
        val deadline = maxOf(blockedUntil[origin] ?: 0L, nowMs + durationMs)
        blockedUntil[origin] = deadline
        return deadline
    }

    @Synchronized
    fun limitFromMain(origin: String, nowMs: Long, durationMs: Long): Long {
        val deadline = limit(origin, nowMs, durationMs)
        owner.get()?.takeIf { it.origin == origin && it.result == null }?.cancel()
        return deadline
    }

    @Synchronized
    fun start(request: HlsRangeRequest, nowMs: () -> Long, onRejection: (IOException) -> Unit): Task? {
        val until = blockedUntil[request.origin]
        if (until != null) {
            val remaining = until - nowMs()
            if (remaining > 0) {
                onRejection(HlsRateLimit(remaining, inherited = true))
                return null
            }
            blockedUntil.remove(request.origin)
        }
        val task = Task(request) { failure ->
            if (failure is HlsRateLimit) limit(request.origin, nowMs(), failure.durationMs)
            onRejection(failure)
        }
        if (!owner.compareAndSet(null, task)) return null
        return try {
            executor.execute(task.job)
            task
        } catch (_: RejectedExecutionException) {
            owner.compareAndSet(task, null)
            null
        }
    }

    // disconnect() may block behind an in-flight socket read. Keep that off the player and loader.
    private val closer = Executors.newSingleThreadExecutor { job ->
        Thread(job, "KanTV-HttpClose").apply { isDaemon = true }
    }

    private fun closeAsync(action: () -> Unit) {
        try {
            closer.execute(action)
        } catch (_: RejectedExecutionException) {
            // During shutdown the range worker still disconnects in its own finally block.
        }
    }

    fun release() {
        owner.get()?.cancel()
        executor.shutdownNow()
        closer.shutdown()
    }

    inner class Task(request: HlsRangeRequest, onRejection: (IOException) -> Unit) {
        val origin = request.origin
        private val active = AtomicReference<HttpURLConnection?>()
        @Volatile private var cancelled = false
        @Volatile var result: ByteArray? = null
            private set

        val job = FutureTask<Unit> {
            try {
                val connection = connect(request.url)
                active.set(connection)
                if (!cancelled) {
                    val tail = request.download(connection)
                    if (!cancelled) result = tail
                }
            } catch (failure: Exception) {
                // Even a retiring request can have received an authoritative ban. Report it
                // before disconnect(), which may block while the player moves to the next item.
                when (failure) {
                    is HlsRateLimit -> onRejection(failure)
                    is ProtocolException -> if (!cancelled) onRejection(failure)
                    is EOFException -> if (!cancelled) onRejection(failure)
                    // The loader accounts for an unsuccessful tail exactly once, even when
                    // the main GET finishes while this worker is still disconnecting.
                    else -> Unit
                }
            } finally {
                disconnect()
            }
        }

        val failed: Boolean get() = job.isDone && result == null

        fun cancel() {
            cancelled = true
            job.cancel(true)
            if (active.get() != null) closeAsync(::disconnect)
            result = null
            owner.compareAndSet(this, null)
        }

        private fun disconnect() {
            val connection = active.getAndSet(null) ?: return
            try {
                connection.disconnect()
            } catch (_: RuntimeException) {
                // A failed secondary close cannot affect the full GET.
            }
        }
    }
}
