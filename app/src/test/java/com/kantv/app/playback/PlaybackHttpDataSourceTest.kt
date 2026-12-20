package com.kantv.app.playback

import android.net.FixtureUri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import com.kantv.app.playback.HlsRangePolicy.Mode
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal const val SIZE = 1_048_577
internal const val MID = SIZE / 2
internal const val TAG = "\"test-v1\""
internal const val DATE = "Wed, 21 Oct 2015 07:28:00 GMT"
internal val segmentBytes = ByteArray(SIZE) { (it * 31 + it / 17).toByte() }
internal val fullHeaders = mapOf(
    "ETag" to listOf(TAG), "Last-Modified" to listOf(DATE), "Accept-Ranges" to listOf("other, BYTES"),
    "Content-Length" to listOf(SIZE.toString()),
)
internal val partialHeaders = fullHeaders + mapOf(
    "Content-Range" to listOf("bytes $MID-${SIZE - 1}/$SIZE"),
    "Content-Length" to listOf((SIZE - MID).toString()),
)

@OptIn(UnstableApi::class)
internal class PrimaryGet(
    private val input: InputStream = ByteArrayInputStream(segmentBytes),
    private val response: Map<String, List<String>> = fullHeaders,
    private val target: String = TEST_TS,
) : HttpDataSource {
    var delivered = 0
    val closed = CountDownLatch(1)
    override fun open(dataSpec: DataSpec) = SIZE.toLong()
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        check(closed.count == 1L)
        return input.read(buffer, offset, length).also { if (it > 0) delivered += it }
    }
    override fun getUri() = FixtureUri.of(target)
    override fun getResponseCode() = 200
    override fun getResponseHeaders() = response
    override fun close() {
        input.close()
        closed.countDown()
    }
    override fun addTransferListener(transferListener: TransferListener) = error("logical transfer only")
    override fun setRequestProperty(name: String, value: String) = error("unused")
    override fun clearRequestProperty(name: String) = error("unused")
    override fun clearAllRequestProperties() = error("unused")
}

@OptIn(UnstableApi::class)
internal fun PlaybackHttpSession.probe(uri: String = TEST_TS): DataSource {
    segments.update(livePlaylist(listOf(tsSegment(uri))))
    firstFrame(startedAtMs)
    repeat(2) { checkNotNull(policy).complete(Mode.SINGLE, 5_000, 5_000, 4_500, startedAtMs) }
    return factory(C.DATA_TYPE_MEDIA).createDataSource()
}

@OptIn(UnstableApi::class)
internal fun DataSource.secondary(): HlsRangeWorker.Task? {
    val transfer = field("current").get(this) as PlaybackHttpTransfer
    return transfer.field("task").get(transfer) as HlsRangeWorker.Task?
}

@OptIn(UnstableApi::class)
internal fun DataSource.readRemaining(): ByteArray {
    val out = ByteArrayOutputStream()
    val block = ByteArray(21_015)
    assertEquals(0, read(block, 0, 0))
    while (true) {
        val count = read(block, 7, block.size - 7)
        if (count < 0) break
        assertTrue(count > 0)
        out.write(block, 7, count)
    }
    assertEquals(-1, read(block, 0, 1))
    return out.toByteArray()
}

@OptIn(UnstableApi::class)
class PlaybackHttpDataSourceTest {
    private var now = 100L
    private val timeouts = mutableListOf<HttpTimeouts>()
    private var primary = PrimaryGet()
    private val spec = DataSpec.Builder().setUri(FixtureUri.of(TEST_TS)).build()
    private val disconnected = CountDownLatch(1)
    private var input: () -> InputStream = { ByteArrayInputStream(segmentBytes, MID, SIZE - MID) }
    private var response = partialHeaders
    private var code = 206
    private lateinit var secondary: HttpURLConnection
    private val worker = HlsRangeWorker { target ->
        object : HttpURLConnection(target) {
            override fun getResponseCode() = code
            override fun getHeaderFields() = response
            override fun getInputStream() = input()
            override fun disconnect() = disconnected.countDown()
            override fun usingProxy() = false
            override fun connect() = Unit
        }.also { secondary = it }
    }
    private fun session(headers: Map<String, String> = emptyMap()) = PlaybackHttpSession(
        headers, worker, { _, timeout -> timeouts += timeout; primary }, { now },
        metrics = PlaybackAttemptMetrics(1, 1), rangeApplicable = true,
    )
    private val session = session()

    @After fun release() {
        session.close()
        worker.release()
    }

    @Test fun reusedSourcesReadTheCurrentPhaseOnEveryOpenAndCannotReviveOldGenerations() {
        val media = session.factory(C.DATA_TYPE_MEDIA).createDataSource()
        val manifest = session.factory(C.DATA_TYPE_MANIFEST).createDataSource()
        fun open(source: DataSource, expected: HttpTimeouts, request: DataSpec = spec) {
            source.open(request)
            assertEquals(expected, timeouts.last())
            assertNull(source.secondary())
            source.close()
        }
        session.segments.update(livePlaylist())
        open(media, HttpTimeouts.STARTUP)
        open(manifest, HttpTimeouts.STARTUP)
        assertFalse(session.firstFrame(99))
        assertTrue(session.firstFrame(100))
        val original = session.policy
        open(media, HttpTimeouts.MEDIA)
        open(manifest, HttpTimeouts.OTHER)
        for (type in listOf(C.DATA_TYPE_DRM, C.DATA_TYPE_MEDIA_INITIALIZATION, C.DATA_TYPE_UNKNOWN)) {
            open(session.factory(type).createDataSource(), HttpTimeouts.OTHER)
        }
        session.segments.update(livePlaylist(listOf(tsSegment(init = tsSegment("init.ts")))))
        open(media, HttpTimeouts.OTHER, spec.withUri(FixtureUri.of("https://example.invalid/live/init.ts")))
        val direct = session.factory().createDataSource()
        open(direct, HttpTimeouts.MEDIA)
        open(direct, HttpTimeouts.OTHER, spec.buildUpon().setFlags(DataSpec.FLAG_ALLOW_GZIP).build())
        now += 100
        session.reset()
        open(media, HttpTimeouts.STARTUP)
        assertFalse(session.firstFrame(199))
        assertTrue(session.firstFrame(200))
        assertNotSame(original, session.policy)
        session.close()
        assertFalse(session.firstFrame(300))
        assertThrows(InterruptedIOException::class.java) { media.open(spec) }
        assertNull(session.policy)
    }

    @Test fun onlyEligibleGetRequestsUseTheWorkerAfterTheFirstFrame() {
        val source = session.probe()
        for (invalid in listOf(
            spec.subrange(1), spec.subrange(0, 100), spec.buildUpon().setHttpMethod(DataSpec.HTTP_METHOD_POST).build(),
            spec.withAdditionalHeaders(mapOf("rAnge" to "bytes=1-2")),
            spec.withUri(FixtureUri.of("file:///one.ts")), spec.withUri(FixtureUri.of("$TEST_TS?q=other")),
        )) {
            source.open(invalid)
            assertNull(source.secondary())
            source.close()
        }
        for (type in listOf(null, C.DATA_TYPE_MANIFEST, C.DATA_TYPE_DRM, C.DATA_TYPE_MEDIA_INITIALIZATION)) {
            val other = session.factory(type).createDataSource()
            other.open(spec)
            assertNull(other.secondary())
            other.close()
        }
        assertFalse(::secondary.isInitialized)
    }

    @Test fun headersAreSnapshotsAndAnExplicitRangeCannotBeSplitAgain() {
        val headers = mutableMapOf("X-Fixture" to "first", "Connection" to "close", "Range" to "bytes=0-")
        val first = session(headers)
        headers["X-Fixture"] = "next"
        val second = session(headers)
        assertEquals("first", first.headers["X-Fixture"])
        assertEquals("next", second.headers["X-Fixture"])
        assertFalse(first.headers.containsKey("Connection"))
        val source = first.probe()
        source.open(spec)
        assertNull(source.secondary())
        source.close()
    }

    @Test fun slowHeadersAreExcludedAndOnlyCompletedSegmentsCount() {
        session.segments.update(livePlaylist())
        session.firstFrame(now)
        val source = session.factory(C.DATA_TYPE_MEDIA).createDataSource()
        fun transfer(ttfb: Long, body: Long, finish: Boolean = true) {
            primary = PrimaryGet()
            source.open(spec)
            now += ttfb
            assertEquals(1, source.read(ByteArray(1), 0, 1))
            now += body
            if (finish) assertEquals(SIZE - 1, source.readRemaining().size)
            source.close()
        }
        repeat(2) { transfer(5_000, 100) }
        transfer(100, 5_000, false)
        transfer(100, 5_000)
        assertEquals(Mode.SINGLE, session.policy?.modeAt(now))
        transfer(100, 5_000)
        assertEquals(Mode.PROBING, session.policy?.modeAt(now))
    }

    @Test fun spliceIsByteExactWithOneLogicalTransferAndNoSensitiveHeadersAcrossOrigins() {
        val target = "https://cdn.invalid/final.ts"
        primary = PrimaryGet(target = target)
        val redirected = session(mapOf("authorization" to "fixture", "Referer" to "fixture"))
        val source = redirected.probe()
        var starts = 0
        var ends = 0
        var total = 0
        source.addTransferListener(object : TransferListener {
            override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
            override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { starts++ }
            override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
                total += bytesTransferred
            }
            override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { ends++ }
        })
        assertEquals(SIZE.toLong(), source.open(spec.withAdditionalHeaders(mapOf("Cookie" to "fixture", "PROXY-Authorization" to "fixture"))))
        source.secondary()!!.job.get(3, TimeUnit.SECONDS)
        // The completed tail still owns the engine's one buffer until the consumer closes.
        assertNull(worker.start(HlsRangeRequest.from(TEST_TS, TEST_TS, emptyMap(), 200, fullHeaders)!!, { now }) {})
        now += 3_000
        assertArrayEquals(segmentBytes, source.readRemaining())
        assertEquals(MID, primary.delivered)
        assertEquals(0L, primary.closed.count)
        assertEquals(target, source.uri.toString())
        assertEquals(fullHeaders, source.responseHeaders)
        source.close()
        source.close()
        assertEquals(listOf(1, SIZE, 1), listOf(starts, total, ends))
        assertEquals(target, secondary.url.toString())
        assertEquals(TAG, secondary.getRequestProperty("If-Range"))
        assertEquals("bytes=$MID-${SIZE - 1}", secondary.getRequestProperty("Range"))
        assertEquals("fixture", secondary.getRequestProperty("Referer"))
        assertEquals(5_000, secondary.connectTimeout)
        assertEquals(12_000, secondary.readTimeout)
        assertFalse(secondary.instanceFollowRedirects)
        for (name in listOf("authorization", "Cookie", "PROXY-Authorization", "Connection")) {
            assertNull(secondary.getRequestProperty(name))
        }
    }

    @Test fun invalidSecondaryResponsesTimeoutAndWrongByteCountsLeaveMainIntact() {
        for (status in listOf(200, 403, 429, 416, 302)) {
            code = status
            fallback()
            now += 300_000
        }
        code = 206
        for ((key, value) in listOf(
            "Content-Range" to "bytes 0-1/2", "Content-Length" to "3", "ETag" to "\"changed\"",
            "Last-Modified" to "changed", "Content-Encoding" to "gzip",
        )) {
            response = partialHeaders + (key to listOf(value))
            fallback()
        }
        response = partialHeaders
        input = { throw SocketTimeoutException() }
        fallback(network = true)
        input = { ByteArrayInputStream(ByteArray(SIZE - MID - 1)) }
        fallback()
        input = { ByteArrayInputStream(ByteArray(SIZE - MID + 1)) }
        fallback()
    }

    private fun fallback(network: Boolean = false) {
        primary = PrimaryGet()
        val attempt = session()
        val source = attempt.probe()
        source.open(spec)
        source.secondary()!!.job.get(3, TimeUnit.SECONDS)
        assertArrayEquals(segmentBytes, source.readRemaining())
        assertEquals(SIZE, primary.delivered)
        assertEquals(Mode.COOLDOWN, attempt.policy?.modeAt(now))
        source.close()
        when {
            network -> {
                assertEquals(Mode.COOLDOWN, attempt.policy?.modeAt(now + 19_999))
                assertEquals(Mode.SINGLE, attempt.policy?.modeAt(now + 20_000))
            }
            code == 403 || code == 429 -> {
                assertEquals(Mode.COOLDOWN, attempt.policy?.modeAt(now + 299_999))
                assertEquals(Mode.SINGLE, attempt.policy?.modeAt(now + 300_000))
            }
            else -> {
                assertEquals(Mode.COOLDOWN, attempt.policy?.modeAt(now + 3_600_000))
                attempt.reset()
                assertTrue(attempt.firstFrame(now))
                assertEquals(Mode.COOLDOWN, attempt.policy?.modeAt(now))
            }
        }
        attempt.close()
    }

    @Test fun rateLimitsSurviveReopenOnlyForTheFinalOriginIncludingDefaultPort() {
        fun transfer(target: String, allowed: Boolean) {
            primary = PrimaryGet(target = target)
            val attempt = session()
            val source = attempt.probe()
            source.open(spec)
            if (allowed) {
                assertNotNull(source.secondary())
                source.secondary()!!.job.get(3, TimeUnit.SECONDS)
            } else {
                assertNull(source.secondary())
                assertEquals(Mode.COOLDOWN, attempt.policy?.modeAt(now))
            }
            assertEquals(code == 403 || code == 429, attempt.metrics?.rangeRateLimited)
            assertEquals("probing", attempt.metrics?.rangeMode)
            assertArrayEquals(segmentBytes, source.readRemaining())
            source.close()
            attempt.close()
        }
        for (status in listOf(403, 429)) {
            code = status
            response = mapOf("rEtRy-AfTeR" to listOf("750"))
            transfer("https://CDN.invalid:443/first.ts", true)
            response = partialHeaders
            code = 206
            now += 749_999
            transfer("https://cdn.invalid/another.ts?new=1", false)
            transfer(TEST_TS, true)
            transfer("http://cdn.invalid:443/other.ts", true)
            transfer("https://cdn.invalid:8443/other.ts", true)
            now++
            transfer("https://cdn.invalid/new.ts", true)
        }
    }

    @Test fun primaryRateLimitBeforeFirstFramePreservesTheErrorAndBlocksLaterRange() {
        val failure = HttpDataSource.InvalidResponseCodeException(
            429, "Limited", null, mapOf("Retry-After" to listOf("600")), spec, byteArrayOf(),
        )
        val denied = object : HttpDataSource by primary {
            override fun open(dataSpec: DataSpec): Long = throw failure
            override fun getUri() = null
        }
        val startup = PlaybackHttpSession(
            emptyMap(), worker, { _, _ -> denied }, { now }, metrics = PlaybackAttemptMetrics(1, 1),
        )
        val manifest = startup.factory(C.DATA_TYPE_MANIFEST).createDataSource()
        assertSame(failure, assertThrows(IOException::class.java) { manifest.open(spec) })
        assertTrue(checkNotNull(startup.metrics).rangeRateLimited)
        assertNull(startup.metrics?.rangeMode)
        assertEquals(0L, primary.closed.count)
        startup.close()
        now += 599_999
        primary = PrimaryGet()
        val source = session.probe()
        source.open(spec)
        assertNull(source.secondary())
        assertArrayEquals(segmentBytes, source.readRemaining())
        source.close()
    }

    @Test fun latePolicyAndPrimaryBanStayWithTheTransferOpenedBeforeLiveSeek() {
        val old = PlaybackAttemptMetrics(7, 1)
        val next = PlaybackAttemptMetrics(7, 1)
        lateinit var owner: PlaybackHttpSession
        val denied = object : HttpDataSource by primary {
            override fun open(dataSpec: DataSpec): Long {
                owner.reset(next)
                owner.firstFrame(now)
                throw HttpDataSource.InvalidResponseCodeException(403, "Denied", null, emptyMap(), spec, byteArrayOf())
            }
        }
        owner = PlaybackHttpSession(emptyMap(), worker, { _, _ -> denied }, { now }, old, rangeApplicable = true)
        owner.segments.update(livePlaylist(listOf(tsSegment(TEST_TS))))
        owner.firstFrame(now)
        val previousPolicy = checkNotNull(owner.policy)
        val source = owner.factory(C.DATA_TYPE_MEDIA).createDataSource()
        assertThrows(HttpDataSource.InvalidResponseCodeException::class.java) { source.open(spec) }
        previousPolicy.modeAt(now + 300_000)
        repeat(2) { previousPolicy.complete(Mode.SINGLE, 5000, 5000, 4500, now + 300_000) }
        assertEquals("probing", old.rangeMode)
        assertTrue(old.rangeRateLimited)
        assertEquals("single", next.rangeMode)
        assertFalse(next.rangeRateLimited)
        owner.close()
    }

    @Test fun primaryBanCancelsOnlyAnInFlightTailFromThatOrigin() {
        val source = blocked()
        val task = checkNotNull(source.secondary())
        worker.limitFromMain("https://other.invalid:443", now, 300_000)
        assertFalse(task.job.isCancelled)
        worker.limitFromMain("https://example.invalid:443", now, 600_000)
        assertTrue(task.job.isCancelled)
        assertTrue(disconnected.await(3, TimeUnit.SECONDS))
        assertArrayEquals(segmentBytes, source.readRemaining())
        assertEquals(SIZE, primary.delivered)
        source.close()
        assertEquals(now + 600_000, worker.limitFromMain("https://example.invalid:443", now, 300_000))
    }

    @Test fun oneTimeoutInDualKeepsTheMainGetAndASecondTimeoutStartsShortCooldown() {
        val source = session.probe()
        val policy = checkNotNull(session.policy)
        repeat(2) { policy.complete(Mode.PROBING, 5_000, 3_000, 2_000, now) }
        input = { throw SocketTimeoutException() }
        repeat(2) {
            assertEquals(Mode.DUAL, policy.modeAt(now))
            primary = PrimaryGet()
            source.open(spec)
            checkNotNull(source.secondary()).job.get(3, TimeUnit.SECONDS)
            assertArrayEquals(segmentBytes, source.readRemaining())
            assertEquals(SIZE, primary.delivered)
            source.close()
        }
        assertEquals(Mode.COOLDOWN, policy.modeAt(now + 19_999))
        assertEquals(Mode.SINGLE, policy.modeAt(now + 20_000))
    }

    @Test fun verifiedTailCanTakeOverAtSixtyPercentBeforeOrDuringAMainRead() {
        val source = session.probe()
        val cut = SIZE * 3 / 5
        repeat(2) { attempt ->
            val ready = CountDownLatch(1)
            input = {
                check(ready.await(3, TimeUnit.SECONDS))
                ByteArrayInputStream(segmentBytes, MID, SIZE - MID)
            }
            lateinit var task: HlsRangeWorker.Task
            fun finishRange() {
                ready.countDown()
                task.job.get(3, TimeUnit.SECONDS)
            }
            primary = PrimaryGet(object : ByteArrayInputStream(segmentBytes) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val count = super.read(buffer, offset, length)
                    if (attempt == 1 && pos == cut) finishRange()
                    return count
                }
            })
            source.open(spec)
            task = checkNotNull(source.secondary())
            val prefix = ByteArray(cut)
            assertEquals(MID, source.read(prefix, 0, cut))
            assertFalse(task.job.isCancelled)
            assertEquals(Mode.PROBING, session.policy?.modeAt(now))
            now += 3_000
            assertEquals(cut - MID, source.read(prefix, MID, cut - MID))
            if (attempt == 0) {
                assertEquals(1L, primary.closed.count)
                finishRange()
            } else {
                assertEquals(0L, primary.closed.count)
            }
            assertArrayEquals(segmentBytes, prefix + source.readRemaining())
            assertEquals(cut, primary.delivered)
            assertEquals(0L, primary.closed.count)
            assertEquals(if (attempt == 0) Mode.PROBING else Mode.DUAL, session.policy?.modeAt(now))
            source.close()
        }
    }

    @Test fun primaryWinsWithoutWaitingForTheSecondary() {
        val source = blocked()
        val task = checkNotNull(source.secondary())
        val bytes = ByteArray(SIZE)
        assertEquals(MID, source.read(bytes, 0, SIZE))
        assertEquals(SIZE - MID - 1, source.read(bytes, MID, SIZE - MID - 1))
        assertFalse(task.job.isCancelled)
        assertEquals(Mode.PROBING, session.policy?.modeAt(now))
        assertEquals(1, source.read(bytes, SIZE - 1, 1))
        assertTrue(task.job.isCancelled)
        assertArrayEquals(segmentBytes, bytes)
        assertEquals(-1, source.read(bytes, 0, 1))
        assertEquals(SIZE, primary.delivered)
        assertTrue(disconnected.await(2, TimeUnit.SECONDS))
        assertEquals(Mode.COOLDOWN, session.policy?.modeAt(now))
        source.close()
    }

    @Test fun rangeFinishingDuringTheLastMainReadStillEntersCooldown() {
        val ready = CountDownLatch(1)
        input = {
            check(ready.await(3, TimeUnit.SECONDS))
            ByteArrayInputStream(segmentBytes, MID, SIZE - MID)
        }
        lateinit var task: HlsRangeWorker.Task
        primary = PrimaryGet(object : ByteArrayInputStream(segmentBytes) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = super.read(buffer, offset, length)
                if (pos == SIZE && count > 0) {
                    ready.countDown()
                    task.job.get(3, TimeUnit.SECONDS)
                    checkNotNull(task.result)
                }
                return count
            }
        })
        val source = session.probe()
        source.open(spec)
        task = checkNotNull(source.secondary())
        now += 3_000
        assertArrayEquals(segmentBytes, source.readRemaining())
        assertEquals(SIZE, primary.delivered)
        assertEquals(Mode.COOLDOWN, session.policy?.modeAt(now))
        assertNull(source.secondary())
        assertNull(task.result)
        source.close()
    }

    @Test fun discardedMainCloseFailuresDoNotInterruptTheVerifiedTail() {
        for (failure in listOf(IOException("closed"), IllegalStateException("closed"))) {
            var closes = 0
            val main = object : HttpDataSource by PrimaryGet() {
                override fun close() {
                    closes++
                    throw failure
                }
            }
            val attempt = PlaybackHttpSession(emptyMap(), worker, { _, _ -> main }, { now })
            val source = attempt.probe()
            try {
                source.open(spec)
                checkNotNull(source.secondary()).job.get(3, TimeUnit.SECONDS)
                now += 3_000
                assertArrayEquals(segmentBytes, source.readRemaining())
                assertEquals(1, closes)
            } finally {
                source.close()
                attempt.close()
            }
            assertEquals(1, closes)
        }
    }

    @Test fun closingSourceInterruptsAnInFlightSecondary() {
        val source = blocked()
        val task = source.secondary()!!
        source.close()
        assertTrue(task.job.isCancelled)
        assertTrue(disconnected.await(2, TimeUnit.SECONDS))
        assertEquals(0L, primary.closed.count)
    }

    @Test fun rejectedDisconnectIsLeftToRangeWorkerFinally() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val limited = CountDownLatch(1)
        val rangeThread = AtomicReference<Thread>()
        val closedBy = AtomicReference<Thread>()
        val rangeWorker = HlsRangeWorker { target ->
            rangeThread.set(Thread.currentThread())
            object : HttpURLConnection(target) {
                override fun getResponseCode(): Int {
                    entered.countDown()
                    try {
                        resume.await(5, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        // Simulate a socket that remains blocked after Future.cancel(true).
                        resume.await(5, TimeUnit.SECONDS)
                    }
                    return 403
                }
                override fun disconnect() {
                    closedBy.set(Thread.currentThread())
                    disconnected.countDown()
                }
                override fun usingProxy() = false
                override fun connect() = Unit
            }
        }
        try {
            val request = checkNotNull(HlsRangeRequest.from(TEST_TS, TEST_TS, emptyMap(), 200, fullHeaders))
            val task = checkNotNull(rangeWorker.start(request, { now }) { if (it is HlsRateLimit) limited.countDown() })
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            (rangeWorker.field("closer").get(rangeWorker) as ExecutorService).shutdown()
            task.cancel()
            assertNull(closedBy.get())
            resume.countDown()
            assertTrue(disconnected.await(3, TimeUnit.SECONDS))
            assertEquals(rangeThread.get(), closedBy.get())
            assertTrue(limited.await(3, TimeUnit.SECONDS))
            var remaining = 0L
            assertNull(rangeWorker.start(request, { now + 1 }) { remaining = (it as HlsRateLimit).durationMs })
            assertEquals(299_999L, remaining)
        } finally {
            resume.countDown()
            rangeWorker.release()
        }
    }

    @Test fun closingGenerationCancelsTheRangeAndLeavesMainCloseToTheLoader() {
        val source = blocked()
        session.close()
        assertNull(session.segments.durationMs(TEST_TS))
        assertTrue(disconnected.await(2, TimeUnit.SECONDS))
        assertEquals(1L, primary.closed.count)
        assertThrows(InterruptedIOException::class.java) { source.read(ByteArray(1), 0, 1) }
        source.close()
        assertEquals(0L, primary.closed.count)
    }

    @Test fun liveRecoveryAbortsOldTransfersWithoutCoolingDownTheNewAttempt() {
        val source = blocked()
        now += 500
        session.reset()
        assertTrue(disconnected.await(2, TimeUnit.SECONDS))
        assertEquals(1L, primary.closed.count)
        assertThrows(InterruptedIOException::class.java) { source.read(ByteArray(1), 0, 1) }
        source.close()
        assertEquals(0L, primary.closed.count)
        primary = PrimaryGet()
        source.open(spec)
        assertEquals(HttpTimeouts.STARTUP, timeouts.last())
        assertNull(source.secondary())
        source.close()
        session.firstFrame(now)
        assertEquals(Mode.SINGLE, session.policy?.modeAt(now))
    }

    @Test fun closeAndResetNeverCloseAnOpeningMainFromAnotherThread() {
        verifyLoaderOwnership(blockOpen = true, reset = false)
        verifyLoaderOwnership(blockOpen = true, reset = true)
    }

    @Test fun closeAndResetNeverCloseAReadingMainFromAnotherThread() {
        verifyLoaderOwnership(blockOpen = false, reset = false)
        verifyLoaderOwnership(blockOpen = false, reset = true)
    }

    private fun verifyLoaderOwnership(blockOpen: Boolean, reset: Boolean) {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val closes = AtomicInteger()
        val loader = Executors.newSingleThreadExecutor()
        val main = object : HttpDataSource by PrimaryGet() {
            private lateinit var owner: Thread
            @Volatile private var busy = false

            private fun block() {
                busy = true
                entered.countDown()
                try {
                    check(resume.await(5, TimeUnit.SECONDS))
                } finally {
                    busy = false
                }
            }

            override fun open(dataSpec: DataSpec): Long {
                owner = Thread.currentThread()
                if (blockOpen) block()
                return SIZE.toLong()
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                check(owner === Thread.currentThread())
                block()
                return 1
            }

            override fun close() {
                closes.incrementAndGet()
                check(!busy) { "Concurrent main close during open/read" }
                check(owner === Thread.currentThread()) { "Main closed outside loader" }
            }
        }
        val attempt = PlaybackHttpSession(emptyMap(), worker, { _, _ -> main }, { now })
        val source = attempt.factory(C.DATA_TYPE_MEDIA).createDataSource()
        val load = loader.submit {
            try {
                assertThrows(InterruptedIOException::class.java) {
                    source.open(spec)
                    if (!blockOpen) source.read(ByteArray(1), 0, 1)
                }
            } finally {
                source.close()
            }
        }
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            if (reset) attempt.reset() else attempt.close()
            // Drain queued disconnects before letting the blocked loader continue.
            val closer = worker.field("closer").get(worker) as ExecutorService
            closer.submit {}.get(3, TimeUnit.SECONDS)
            assertEquals(0, closes.get())
            resume.countDown()
            load.get(3, TimeUnit.SECONDS)
            assertEquals(1, closes.get())
        } finally {
            resume.countDown()
            loader.shutdownNow()
            attempt.close()
        }
    }

    private fun blocked(): DataSource {
        val entered = CountDownLatch(1)
        input = {
            entered.countDown()
            disconnected.await(5, TimeUnit.SECONDS)
            ByteArrayInputStream(byteArrayOf())
        }
        val source = session.probe()
        source.open(spec)
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        assertNull(worker.start(HlsRangeRequest.from(TEST_TS, TEST_TS, emptyMap(), 200, fullHeaders)!!, { now }) {})
        return source
    }
}
