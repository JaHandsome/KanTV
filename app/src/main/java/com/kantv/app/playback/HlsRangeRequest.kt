package com.kantv.app.playback

import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URI
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private const val MIB = 1024 * 1024

// Reject ambiguous validators and length fields, including mixed-case duplicates.
private fun Map<out String?, List<String>>.header(name: String): String? {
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
            val sameOrigin = original.protocol.equals(target.protocol, true) &&
                original.host.equals(target.host, true) && original.effectivePort() == target.effectivePort()
            val headers = requestHeaders.filterKeys { key ->
                when (key.lowercase()) {
                    "authorization", "proxy-authorization", "cookie" -> sameOrigin
                    "range", "if-range", "accept-encoding", "connection", "host", "content-length" -> false
                    else -> true
                }
            }
            return HlsRangeRequest(target, headers, length, tag, modified)
        }

        private fun URL.effectivePort() = if (port == -1) defaultPort else port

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
    fun download(connection: HttpURLConnection): ByteArray? {
        connection.instanceFollowRedirects = false
        connection.connectTimeout = HttpTimeouts.MEDIA.connectMs
        connection.readTimeout = HttpTimeouts.MEDIA.readMs
        headers.forEach(connection::setRequestProperty)
        connection.setRequestProperty("Accept-Encoding", "identity")
        connection.setRequestProperty("Range", "bytes=$mid-${total - 1}")
        connection.setRequestProperty("If-Range", etag ?: requireNotNull(modified))
        if (connection.responseCode != 206) return null
        val response = connection.headerFields
        if (!response.identityEncoded() ||
            response.header("Content-Range") != "bytes $mid-${total - 1}/$total" ||
            response.header("Content-Length")?.let { it.toIntOrNull() != size } == true ||
            etag != null && response.header("ETag")?.let { it != etag } == true ||
            modified != null && response.header("Last-Modified")?.let { it != modified } == true
        ) return null
        check(size <= 8 * MIB)
        val buffer = ByteArray(size)
        connection.inputStream.use { input ->
            var offset = 0
            while (offset < size) {
                if (Thread.currentThread().isInterrupted) return null
                val count = input.read(buffer, offset, size - offset)
                if (count <= 0) return null
                offset += count
            }
            if (input.read() != -1) return null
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

    fun start(request: HlsRangeRequest, onFailure: () -> Unit): Task? {
        val task = Task(request, onFailure)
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

    inner class Task(request: HlsRangeRequest, onFailure: () -> Unit) {
        private val active = AtomicReference<HttpURLConnection?>()
        @Volatile private var cancelled = false
        @Volatile var result: ByteArray? = null
            private set

        val job = FutureTask<Unit> {
            val tail = try {
                val connection = connect(request.url)
                active.set(connection)
                if (cancelled) null else request.download(connection)
            } catch (_: Exception) {
                // All secondary network failures are local to this optimization.
                null
            } finally {
                disconnect()
            }
            if (!cancelled) {
                if (tail == null) onFailure() else result = tail
            }
        }

        val isFinished: Boolean get() = job.isDone
        val failed: Boolean get() = isFinished && !job.isCancelled && result == null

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
