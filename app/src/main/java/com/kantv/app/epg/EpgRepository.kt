package com.kantv.app.epg

import com.kantv.app.catalog.ChannelAliasStore
import com.kantv.app.catalog.ChannelAliasTable
import com.kantv.app.util.Hashing
import com.kantv.app.util.cacheValidator
import com.kantv.app.util.openableHttpUrl
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Properties

object DefaultEpgSources {
    /** Direct public XMLTV service, used first because it does not depend on GitHub reachability. */
    const val CHINESE_XMLTV = "https://epg.112114.xyz/pp.xml.gz"
    /** Public compressed fallback with wider regional coverage. */
    const val CHINESE_XMLTV_FALLBACK = "https://raw.githubusercontent.com/litiande03/epg/refs/heads/master/pl.xml.gz"

    val defaults = listOf(CHINESE_XMLTV, CHINESE_XMLTV_FALLBACK)
}

interface EpgRepository {
    suspend fun load(
        channels: List<EpgChannelRef>,
        forceRefresh: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): EpgGuide
}

class DefaultEpgRepository(
    cacheDir: File,
    private val sourceUrls: List<String> = DefaultEpgSources.defaults,
    private val client: EpgHttpClient = UrlConnectionEpgHttpClient(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val freshForMs: Long = 6 * 60 * 60 * 1000L,
    private val retryCooldownMs: Long = RETRY_COOLDOWN_MS,
    private val aliasTableProvider: () -> ChannelAliasTable = { ChannelAliasTable.EMPTY },
) : EpgRepository {
    private val cacheRoot = File(cacheDir, "epg")
    private val loadMutex = Mutex()
    private var legacyCacheChecked = false
    private var memoryEntry: MemoryGuide? = null
    // 按源地址独立缓存已解析的 XMLTV 节目库，与频道列表签名解耦：增删频道无需重下或重解析 XML。
    private val parsedSources = linkedMapOf<String, ParsedSourceCache>()
    // 按源地址独立记录失败退避，避免不可达的备源（如 GitHub）污染主源新鲜度或触发 5 分钟重试风暴。
    private val sourceFailures = linkedMapOf<String, SourceFailureState>()

    @Volatile
    internal var parseCount: Int = 0
        private set

    companion object {
        @Volatile private var shared: DefaultEpgRepository? = null

        /** 进程级共享实例：XMLTV 解析结果只缓存一份（宿主与频道浮层不再各持一份大缓存）。 */
        fun shared(context: android.content.Context): DefaultEpgRepository =
            shared ?: synchronized(this) {
                val app = context.applicationContext
                shared ?: DefaultEpgRepository(
                    app.filesDir,
                    aliasTableProvider = { ChannelAliasStore.of(app).current() },
                ).also { shared = it }
            }
    }

    override suspend fun load(
        channels: List<EpgChannelRef>,
        forceRefresh: Boolean,
        nowMs: Long,
    ): EpgGuide = withContext(ioDispatcher) {
        loadMutex.withLock {
            if (!legacyCacheChecked) {
                legacyCacheChecked = true
                runCatching {
                    val legacy = File(cacheRoot, "epg").toPath()
                    if (Files.isDirectory(legacy, LinkOption.NOFOLLOW_LINKS)) {
                        Files.walk(legacy).use { paths ->
                            paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                        }
                    }
                }
            }
            val uniqueChannels = withHubAliases(channels.distinctBy { it.channelId })
            val signature = channelSignature(uniqueChannels)
            memoryEntry?.takeIf { memory ->
                !forceRefresh && memory.channelSignature == signature &&
                    memoryStillFresh(memory.guide, nowMs)
            }?.let { return@withLock it.guide }
            val guide = loadSources(uniqueChannels, forceRefresh, nowMs)
            memoryEntry = MemoryGuide(signature, guide)
            guide
        }
    }

    // All hosts share this IO path. Resolve aliases before signing the guide so a new
    // alias table can rematch the cached feed without another download.
    private fun withHubAliases(channels: List<EpgChannelRef>): List<EpgChannelRef> {
        if (channels.none { it.hubChannelId != null }) return channels
        val table = aliasTableProvider()
        if (table.aliases.isEmpty()) return channels
        val names = table.aliases.filter { table.channelIdForAlias(it.name) == it.channelId }
            .groupBy({ it.channelId }, { it.name })
        return channels.map { channel ->
            val aliases = channel.hubChannelId?.let(names::get) ?: return@map channel
            channel.copy(aliases = channel.aliases + aliases)
        }
    }

    /**
     * 成功结果的新鲜度从抓取时刻算，不从这次读进内存的时刻算。
     * 磁盘命中会把 [EpgLoadStatus.attemptedAtMs] 拨到读取时刻；用它计窗口的话，
     * 冷启动或换一组频道会把已经接近过期的节目单再留一个完整周期。
     * 失败结果仍按尝试时刻冷却，避免把陈旧节目单当成新的成功。
     */
    private fun memoryStillFresh(guide: EpgGuide, nowMs: Long): Boolean = when (guide.status.state) {
        EpgSourceState.NETWORK, EpgSourceState.CACHE -> {
            val successAt = guide.status.lastSuccessAtMs ?: return false
            nowMs - successAt in 0..freshForMs
        }
        EpgSourceState.STALE_CACHE, EpgSourceState.UNAVAILABLE ->
            nowMs - guide.status.attemptedAtMs in 0..retryCooldownMs
    }

    private fun loadSources(
        channels: List<EpgChannelRef>,
        forceRefresh: Boolean,
        nowMs: Long,
    ): EpgGuide {
        val schedules = linkedMapOf<String, EpgChannelSchedule>()
        val sourceResults = mutableListOf<SourceGuide>()
        sourceUrls.distinct().forEach { sourceUrl ->
            val remaining = channels.filterNot { schedules.containsKey(it.channelId) }
            if (remaining.isEmpty()) return@forEach
            val result = loadSource(
                sourceUrl = sourceUrl,
                channels = remaining,
                forceRefresh = forceRefresh,
                nowMs = nowMs,
            )
            sourceResults += result
            result.schedules.forEach { (channelId, schedule) ->
                if (!schedules.containsKey(channelId)) schedules[channelId] = schedule
            }
        }
        if (schedules.isEmpty()) {
            return unavailable(
                channels.size,
                nowMs,
                sourceResults.mapNotNull { it.failure }.lastOrNull() ?: EpgFailureCode.INVALID_DATA,
            )
        }
        // 只按实际产出节目单的源计算新鲜度与状态：备源不可达不能把主源的新鲜节目单降级为 STALE_CACHE。
        val contributing = sourceResults.filter { it.schedules.isNotEmpty() }
        val staleFailure = contributing.firstOrNull { it.state == EpgSourceState.STALE_CACHE }?.failure
        val usedStale = contributing.any { it.state == EpgSourceState.STALE_CACHE }
        val state = when {
            usedStale -> EpgSourceState.STALE_CACHE
            contributing.any { it.state == EpgSourceState.NETWORK } -> EpgSourceState.NETWORK
            else -> EpgSourceState.CACHE
        }
        return EpgGuide(
            schedules = schedules,
            status = EpgLoadStatus(
                state = state,
                lastSuccessAtMs = contributing.mapNotNull { it.lastSuccessAtMs }.minOrNull(),
                attemptedAtMs = nowMs,
                failure = staleFailure,
            ),
            matchStats = EpgMatchStats(
                requestedChannels = channels.size,
                matchedChannels = schedules.size,
                programmeCount = schedules.values.sumOf { it.programmes.size },
            ),
        )
    }

    private fun loadSource(
        sourceUrl: String,
        channels: List<EpgChannelRef>,
        forceRefresh: Boolean,
        nowMs: Long,
    ): SourceGuide {
        val inMemory = parsedSources[sourceUrl]
        if (!forceRefresh && inMemory != null && nowMs - inMemory.lastSuccessAtMs in 0..freshForMs) {
            return SourceGuide(inMemory.feed.match(channels), EpgSourceState.CACHE, inMemory.lastSuccessAtMs, null)
        }
        val cache = cacheFor(sourceUrl)
        val cached = if (inMemory != null && !forceRefresh) null else cache.read()?.takeIf { it.sourceUrl == sourceUrl }
        if (!forceRefresh && cached != null && nowMs - cached.lastSuccessAtMs in 0..freshForMs) {
            parseFeed(cached.payload)?.let { feed ->
                parsedSources[sourceUrl] = ParsedSourceCache(
                    feed = feed,
                    lastSuccessAtMs = cached.lastSuccessAtMs,
                    etag = cached.etag,
                    lastModified = cached.lastModified,
                    persistedToDisk = true,
                )
                return SourceGuide(feed.match(channels), EpgSourceState.CACHE, cached.lastSuccessAtMs, null)
            }
        }
        val failure = sourceFailures[sourceUrl]
        if (!forceRefresh && failure != null && nowMs >= failure.failedAtMs && nowMs < failure.nextRetryAtMs) {
            return staleSource(sourceUrl, inMemory, cached, channels, failure.code)
        }
        val validatorEtag = if (inMemory != null) inMemory.etag else cached?.etag
        val validatorLastModified = if (inMemory != null) inMemory.lastModified else cached?.lastModified
        val response = runCatching {
            client.fetch(sourceUrl, validatorEtag, validatorLastModified)
        }.getOrElse { EpgHttpResult.Failed(EpgFailureCode.NETWORK) }
        return when (response) {
            is EpgHttpResult.Modified -> {
                val feed = parseFeed(response.payload)
                if (feed == null) {
                    recordSourceFailure(sourceUrl, nowMs, EpgFailureCode.INVALID_DATA)
                    staleSource(sourceUrl, inMemory, cached, channels, EpgFailureCode.INVALID_DATA)
                } else {
                    sourceFailures.remove(sourceUrl)
                    val persisted = runCatching {
                        cache.write(response.payload, nowMs, response.etag, response.lastModified, sourceUrl)
                    }.isSuccess
                    parsedSources[sourceUrl] = ParsedSourceCache(
                        feed = feed,
                        lastSuccessAtMs = nowMs,
                        etag = response.etag,
                        lastModified = response.lastModified,
                        persistedToDisk = persisted,
                    )
                    SourceGuide(feed.match(channels), EpgSourceState.NETWORK, nowMs, null)
                }
            }
            EpgHttpResult.NotModified -> {
                val feed = inMemory?.feed ?: cached?.let { parseFeed(it.payload) }
                if (feed == null) {
                    val code = if (inMemory == null && cached == null) EpgFailureCode.CACHE_IO else EpgFailureCode.INVALID_DATA
                    recordSourceFailure(sourceUrl, nowMs, code)
                    SourceGuide(emptyMap(), EpgSourceState.UNAVAILABLE, null, code)
                } else {
                    sourceFailures.remove(sourceUrl)
                    // A 304 validates only the requested validator; never refresh a stale disk entry
                    // whose persisted body/validators do not match what the server just validated.
                    val diskEntry = cached ?: cache.read()?.takeIf { it.sourceUrl == sourceUrl }
                    val canRefreshDisk = diskEntry != null &&
                        (inMemory == null || inMemory.persistedToDisk) &&
                        diskEntryMatchesValidators(
                            entry = diskEntry,
                            expectedEtag = validatorEtag,
                            expectedLastModified = validatorLastModified,
                        )
                    val persisted = if (canRefreshDisk) {
                        runCatching {
                            cache.write(diskEntry.payload, nowMs, diskEntry.etag, diskEntry.lastModified, sourceUrl)
                        }.isSuccess
                    } else {
                        false
                    }
                    parsedSources[sourceUrl] = ParsedSourceCache(
                        feed = feed,
                        lastSuccessAtMs = nowMs,
                        etag = validatorEtag,
                        lastModified = validatorLastModified,
                        persistedToDisk = persisted,
                    )
                    SourceGuide(feed.match(channels), EpgSourceState.CACHE, nowMs, null)
                }
            }
            is EpgHttpResult.Failed -> {
                recordSourceFailure(sourceUrl, nowMs, response.code)
                staleSource(sourceUrl, inMemory, cached, channels, response.code)
            }
        }
    }

    private fun recordSourceFailure(sourceUrl: String, nowMs: Long, code: EpgFailureCode) {
        val nextCount = (sourceFailures[sourceUrl]?.consecutiveFailures ?: 0) + 1
        val multiplier = when {
            nextCount <= 1 -> 1L
            nextCount == 2 -> 3L
            else -> 6L
        }
        sourceFailures[sourceUrl] = SourceFailureState(
            failedAtMs = nowMs,
            consecutiveFailures = nextCount,
            nextRetryAtMs = nowMs + retryCooldownMs * multiplier,
            code = code,
        )
    }

    private fun staleSource(
        sourceUrl: String,
        inMemory: ParsedSourceCache?,
        cached: EpgCacheEntry?,
        channels: List<EpgChannelRef>,
        failure: EpgFailureCode,
    ): SourceGuide {
        if (inMemory != null) {
            return SourceGuide(inMemory.feed.match(channels), EpgSourceState.STALE_CACHE, inMemory.lastSuccessAtMs, failure)
        }
        val entry = cached ?: cacheFor(sourceUrl).read()?.takeIf { it.sourceUrl == sourceUrl }
        val feed = entry?.let { parseFeed(it.payload) }
        return if (entry != null && feed != null) {
            parsedSources[sourceUrl] = ParsedSourceCache(
                feed = feed,
                lastSuccessAtMs = entry.lastSuccessAtMs,
                etag = entry.etag,
                lastModified = entry.lastModified,
                persistedToDisk = true,
            )
            SourceGuide(feed.match(channels), EpgSourceState.STALE_CACHE, entry.lastSuccessAtMs, failure)
        } else {
            SourceGuide(emptyMap(), EpgSourceState.UNAVAILABLE, null, failure)
        }
    }

    private fun diskEntryMatchesValidators(
        entry: EpgCacheEntry,
        expectedEtag: String?,
        expectedLastModified: String?,
    ): Boolean {
        if (expectedEtag == null && expectedLastModified == null) return false
        return entry.etag == expectedEtag && entry.lastModified == expectedLastModified
    }

    private fun parseFeed(payload: ByteArray): XmlTvFeed? = runCatching {
        parseCount++
        XmlTvParser.parseFeed(ByteArrayInputStream(payload))
    }.getOrNull()

    private fun cacheFor(sourceUrl: String): EpgDiskCache =
        EpgDiskCache(File(cacheRoot, "source-${stableSourceKey(sourceUrl)}"))

    private fun unavailable(channelCount: Int, nowMs: Long, failure: EpgFailureCode): EpgGuide = EpgGuide(
        schedules = emptyMap(),
        status = EpgLoadStatus(EpgSourceState.UNAVAILABLE, null, nowMs, failure),
        matchStats = EpgMatchStats(channelCount, 0, 0),
    )
}

interface EpgHttpClient {
    fun fetch(url: String, etag: String?, lastModified: String?): EpgHttpResult
}

sealed interface EpgHttpResult {
    data class Modified(
        val payload: ByteArray,
        val etag: String?,
        val lastModified: String?,
    ) : EpgHttpResult
    data object NotModified : EpgHttpResult
    data class Failed(val code: EpgFailureCode) : EpgHttpResult
}

class UrlConnectionEpgHttpClient(
    private val connectTimeoutMs: Int = 8_000,
    private val readTimeoutMs: Int = 20_000,
    private val maxBytes: Int = 12 * 1024 * 1024,
) : EpgHttpClient {
    override fun fetch(url: String, etag: String?, lastModified: String?): EpgHttpResult {
        val target = openableHttpUrl(url) ?: return EpgHttpResult.Failed(EpgFailureCode.NETWORK)
        val connection = (target.openConnection() as HttpURLConnection).apply {
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/xml, text/xml, application/gzip, */*")
            // XmlTvParser 按 magic bytes 识别 gzip 并自带解压上限；允许 gzip 可把 EPG 传输量压低一个量级。
            setRequestProperty("Accept-Encoding", "gzip")
            cacheValidator(etag)?.let { setRequestProperty("If-None-Match", it) }
            cacheValidator(lastModified)?.let { setRequestProperty("If-Modified-Since", it) }
        }
        return try {
            when (val status = connection.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> EpgHttpResult.NotModified
                in 200..299 -> {
                    val declaredSize = (connection.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L)
                    if (declaredSize > maxBytes) return EpgHttpResult.Failed(EpgFailureCode.TOO_LARGE)
                    val output = ByteArrayOutputStream()
                    connection.inputStream.use { input ->
                        val buffer = ByteArray(16 * 1024)
                        var total = 0
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > maxBytes) return EpgHttpResult.Failed(EpgFailureCode.TOO_LARGE)
                            output.write(buffer, 0, count)
                        }
                    }
                    EpgHttpResult.Modified(
                        output.toByteArray(),
                        cacheValidator(connection.getHeaderField("ETag")),
                        cacheValidator(connection.getHeaderField("Last-Modified")),
                    )
                }
                else -> EpgHttpResult.Failed(EpgFailureCode.HTTP_STATUS)
            }
        } catch (_: IOException) {
            EpgHttpResult.Failed(EpgFailureCode.NETWORK)
        } finally {
            connection.disconnect()
        }
    }
}

private data class EpgCacheEntry(
    val payload: ByteArray,
    val lastSuccessAtMs: Long,
    val etag: String?,
    val lastModified: String?,
    val sourceUrl: String,
)

private data class MemoryGuide(val channelSignature: String, val guide: EpgGuide)

private data class ParsedSourceCache(
    val feed: XmlTvFeed,
    val lastSuccessAtMs: Long,
    val etag: String?,
    val lastModified: String?,
    val persistedToDisk: Boolean = true,
)

private data class SourceFailureState(
    val failedAtMs: Long,
    val consecutiveFailures: Int,
    val nextRetryAtMs: Long,
    val code: EpgFailureCode,
)

private data class SourceGuide(
    val schedules: Map<String, EpgChannelSchedule>,
    val state: EpgSourceState,
    val lastSuccessAtMs: Long?,
    val failure: EpgFailureCode?,
)

private fun channelSignature(channels: List<EpgChannelRef>): String = channels
    .sortedBy { it.channelId }
    .joinToString("\u001E") { channel ->
        listOf(
            channel.channelId,
            channel.tvgId.orEmpty(),
            channel.name,
            channel.identityKey.orEmpty(),
            channel.hubChannelId.orEmpty(),
        )
            .plus(channel.aliases.sorted())
            .joinToString("\u001F")
    }

private const val RETRY_COOLDOWN_MS = 5 * 60 * 1000L

private fun stableSourceKey(sourceUrl: String): String =
    Hashing.sha256Hex(sourceUrl.toByteArray(Charsets.UTF_8)).take(24)

private class EpgDiskCache(private val directory: File) {
    private val payloadFile get() = File(directory, "guide.xml.bin")
    private val metadataFile get() = File(directory, "guide.properties")

    fun read(): EpgCacheEntry? = runCatching {
        if (!payloadFile.isFile || !metadataFile.isFile) return null
        val properties = Properties().apply { metadataFile.inputStream().use(::load) }
        EpgCacheEntry(
            payload = payloadFile.readBytes(),
            lastSuccessAtMs = properties.getProperty("lastSuccessAtMs")?.toLongOrNull() ?: return null,
            etag = cacheValidator(properties.getProperty("etag")),
            lastModified = cacheValidator(properties.getProperty("lastModified")),
            sourceUrl = properties.getProperty("sourceUrl") ?: return null,
        )
    }.getOrNull()

    fun write(payload: ByteArray, lastSuccessAtMs: Long, etag: String?, lastModified: String?, sourceUrl: String) {
        if (!directory.exists() && !directory.mkdirs()) throw IOException("cannot create EPG cache")
        val payloadTemp = File(directory, "guide.xml.bin.tmp")
        val metadataTemp = File(directory, "guide.properties.tmp")
        payloadTemp.outputStream().use { it.write(payload) }
        Properties().apply {
            setProperty("lastSuccessAtMs", lastSuccessAtMs.toString())
            setProperty("etag", cacheValidator(etag).orEmpty())
            setProperty("lastModified", cacheValidator(lastModified).orEmpty())
            setProperty("sourceUrl", sourceUrl)
        }.let { properties -> metadataTemp.outputStream().use { properties.store(it, null) } }
        if (!payloadTemp.renameTo(payloadFile)) throw IOException("cannot replace EPG payload cache")
        if (!metadataTemp.renameTo(metadataFile)) throw IOException("cannot replace EPG metadata cache")
    }
}
