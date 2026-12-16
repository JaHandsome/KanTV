package com.kantv.app.catalog

import androidx.room.withTransaction
import com.kantv.app.data.ImportSummary
import com.kantv.app.data.M3uPlaylistImporter
import com.kantv.app.data.PlaylistChannel
import com.kantv.app.data.ReadyPlaylistImport
import com.kantv.app.playback.HubRoutePlan
import com.kantv.app.playback.HubRouteSelector
import com.kantv.app.playback.LocalRouteHealthStore
import com.kantv.app.playback.PlaybackRequest
import com.kantv.app.playback.RouteSourceKind
import com.kantv.app.util.Hashing
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.URI
import java.util.concurrent.atomic.AtomicLong

/** 网络请求前分配序号，比较和登记均在 Room 写事务内进行，跨 Repository 实例共享。 */
internal class PlaylistAttempt(val startedAtMs: Long = System.currentTimeMillis()) {
    private val token = sequence.incrementAndGet()
    private var previous: PlaylistSubscriptionEntity? = null
    private var previousToken: Long? = null

    fun claim(id: String): Boolean = synchronized(latest) {
        if ((latest[id] ?: 0L) > token) return false
        latest[id] = token
        true
    }

    fun begin(row: PlaylistSubscriptionEntity): PlaylistSubscriptionEntity? = synchronized(latest) {
        val owner = latest[row.id]
        if (owner != null && owner >= token) return null
        previousToken = owner
        previous = row
        latest[row.id] = token
        row.copy(lastAttemptAtMs = startedAtMs, status = UPDATING)
    }

    fun rollback(row: PlaylistSubscriptionEntity): PlaylistSubscriptionEntity? = synchronized(latest) {
        val original = previous ?: return null
        if (original.id != row.id || latest[row.id] != token) return null
        // Cancellation can roll back the Room write itself, leaving only the in-memory claim.
        val updating = row.status == UPDATING && row.lastAttemptAtMs == startedAtMs
        if (!updating && row != original) return null
        val owner = previousToken
        if (owner == null) latest.remove(row.id) else latest[row.id] = owner
        original.takeIf { updating }
    }

    private companion object {
        const val UPDATING = "UPDATING"
        val sequence = AtomicLong()
        val latest = mutableMapOf<String, Long>()
    }
}

/** 偏好迁移失败时 Room 已提交，不能再恢复旧路由。 */
internal class CatalogPostCommitException(cause: Exception) : Exception(cause)

/** Worker 和前台使用不同 Repository，Room 通知须等提交后的偏好迁移完成。 */
internal object CatalogPublication {
    private val mutex = Mutex()

    suspend fun <T> update(block: suspend () -> T): T = mutex.withLock { block() }

    fun observe(rows: Flow<List<ChannelEntity>>): Flow<List<ChannelEntity>> =
        rows.onEach { mutex.withLock { Unit } }
}

class CatalogRepository(
    private val database: CatalogDatabase,
    private val secretBox: SecretBox,
    private val importer: M3uPlaylistImporter = M3uPlaylistImporter(),
    /** 已应用的枢纽订阅视图；用以为枢纽频道补上 route / url_key / ClearKey 元数据。 */
    private val hubRoutes: HubRouteRegistry? = null,
    /** 服务端下发的别名表（契约 §1.1）；用于把第三方导入归因到服务端 channel_id。 */
    private val aliasTableProvider: (() -> ChannelAliasTable?)? = null,
    private val preferences: AppPreferences? = null,
    private val localRouteHealth: LocalRouteHealthStore? = null,
) : HubCatalogSink {
    private val dao = database.catalogDao()

    suspend fun hasChannels(): Boolean = dao.hasChannels()

    fun observeChannels(): Flow<List<ChannelEntity>> = CatalogPublication.observe(dao.observeChannels())

    suspend fun scrubRetiredOfficialWebSources(
        beforeDelete: (Set<String>) -> Unit = {},
    ): ScrubResult = updateCatalog {
        val changes = RetiredOfficialWebCleanup.changes(snapshot())
        val removed = changes.removedIds.toSet()
        if (removed.isNotEmpty()) beforeDelete(removed)
        save(changes)
        ScrubResult(removed)
    }

    /** Subscription metadata never exposes its address; only this repository decrypts it for refresh. */
    suspend fun subscriptions(): List<PlaylistSubscriptionEntity> = dao.subscriptions()

    fun observeSubscriptions(): Flow<List<PlaylistSubscriptionEntity>> = dao.observeSubscriptions()

    suspend fun refreshUrl(id: String): String? = dao.subscription(id)?.let { secretBox.decrypt(it.encryptedUrl) }

    internal suspend fun recordSubscriptionAttempt(id: String, attempt: PlaylistAttempt) {
        database.withTransaction {
            dao.subscription(id)?.let(attempt::begin)?.let { dao.saveSubscription(it) }
        }
    }

    internal suspend fun rollbackSubscriptionAttempt(id: String, attempt: PlaylistAttempt) {
        database.withTransaction {
            dao.subscription(id)?.let(attempt::rollback)?.let { dao.saveSubscription(it) }
        }
    }

    internal suspend fun recordSubscriptionFailure(id: String, status: String, attempt: PlaylistAttempt) {
        database.withTransaction {
            dao.subscription(id)?.let { previous ->
                if (attempt.claim(id)) {
                    dao.saveSubscription(previous.copy(lastAttemptAtMs = attempt.startedAtMs, status = safeStatus(status)))
                }
            }
        }
    }

    /**
     * Seeds the APK-bundled playlist once, without ever recording a network subscription.
     * A historical personal playlist/subscription is intentionally treated as custom so an
     * upgrade cannot add a second, unexpected source to it.
     */
    suspend fun ensureBundledPlaylist(sourceText: String): CatalogImportResult {
        val preparation = importer.prepare(sourceText)
        val ready = preparation as? ReadyPlaylistImport
        val importableChannels = ready?.importableChannels().orEmpty()
        if (ready == null || importableChannels.isEmpty()) {
            return CatalogImportResult.Rejected(preparation.summary)
        }
        return updateCatalog {
            val currentPlaylist = dao.playlist()
            val snapshot = snapshot()
            val shouldSeed = DefaultPlaylistSeedingPolicy.shouldSeed(
                savedMode = currentPlaylist?.mode,
                hasPlaylistRecord = currentPlaylist != null,
                hasSubscriptions = dao.subscriptions().isNotEmpty(),
                hasNativeSources = snapshot.rows.any { row -> row.sources.any { !RetiredOfficialWebCleanup.retired(it) } },
            )
            if (!shouldSeed) return@updateCatalog CatalogImportResult.Preserved(preparation.summary)
            val counts = applySnapshot(
                snapshot = snapshot,
                channels = importableChannels,
                owner = BUNDLED_DEFAULT_OWNER,
                removeOwners = emptySet(),
            )
            dao.savePlaylist(
                PlaylistEntity(
                    encryptedOrigin = secretBox.encrypt(BUNDLED_DEFAULT_ORIGIN),
                    encryptedEpgUrls = secretBox.encrypt(JSONArray(ready.snapshot.epgUrls).toString()),
                    updatedAtMs = System.currentTimeMillis(),
                    mode = DefaultPlaylistMode.BUNDLED,
                ),
            )
            CatalogImportResult.Imported(
                summary = preparation.summary,
                channelCount = counts.first,
                sourceCount = counts.second,
            )
        }
    }

    /** A safe, presentation-ready value: BUNDLED, CUSTOM, or null for legacy/unknown state. */
    suspend fun defaultPlaylistMode(): String? =
        dao.playlist()?.mode?.takeIf(DefaultPlaylistMode::isSafe)

    /**
     * 应用服务端下发的枢纽订阅（契约 §3 投递通道的落库端）。
     *
     * 语义（与既有 M3U 刷新保持一致）：
     * - 只增删本来源（`hub-subscription`）与「内置兜底」来源；用户自己导入的来源不受影响。
     * - 服务端订阅一旦生效，内置 asset 清单即让位——它降级为「服务端不可达时的缓存」。
     * - 频道主键统一由 [HubChannelIdentity] 从 channel_id 派生，禁止以显示名作主键。
     * - `display` 直接采用服务端值，不再经过本地重命名。
     */
    override suspend fun applyHubSubscription(
        subscription: HubSubscription,
        startedAtMs: Long,
        publish: () -> Unit,
    ): CatalogImportResult {
        return updateCatalog(beforeCommit = publish) {
            val (changes, result) = snapshot().applyHubSubscription(subscription)
            save(changes)
            val previousPlaylist = dao.playlist()
            dao.savePlaylist(
                PlaylistEntity(
                    encryptedOrigin = secretBox.encrypt(HUB_ORIGIN),
                    // A first hub playlist has no EPG URLs. This is the persisted EPG field.
                    encryptedEpgUrls = previousPlaylist?.encryptedEpgUrls ?: secretBox.encrypt("[]"),
                    updatedAtMs = startedAtMs,
                    // 枢纽是服务端默认来源，不是用户自建清单：保留既有 mode 语义。
                    mode = previousPlaylist?.mode,
                ),
            )
            result
        }
    }

    suspend fun removeHubSubscriptionSources(): Set<String> = updateCatalog {
        val changes = snapshot().withoutHubSubscription()
        save(changes)
        changes.removedIds.toSet()
    }

    internal suspend fun import(
        sourceText: String,
        origin: String,
        attempt: PlaylistAttempt = PlaylistAttempt(),
        userInitiated: Boolean = true,
    ): CatalogImportResult {
        val preparation = importer.prepare(sourceText)
        val subscriptionId = subscriptionIdFor(origin)
        val ready = preparation as? ReadyPlaylistImport
        val importableChannels = ready?.importableChannels().orEmpty()
        // A malformed, partial, empty, or wholly suppressed first import must not create a
        // subscription, replace bundled data, or change its persistent mode.
        if (ready == null || importableChannels.isEmpty()) {
            return database.withTransaction {
                val previous = subscriptionId?.let { dao.subscription(it) }
                // A response which began before a later refresh cannot change metadata either.
                if (previous != null && !attempt.claim(previous.id)) {
                    CatalogImportResult.Preserved(preparation.summary)
                } else if (previous != null) {
                    val preserved = previous.lastSuccessAtMs != null
                    saveSubscriptionAttempt(
                        id = previous.id,
                        origin = origin,
                        previous = previous,
                        attemptedAtMs = attempt.startedAtMs,
                        status = if (preserved) SUBSCRIPTION_PRESERVED else SUBSCRIPTION_REJECTED,
                        successAtMs = previous.lastSuccessAtMs,
                        channelCount = previous.channelCount,
                    )
                    if (preserved) CatalogImportResult.Preserved(preparation.summary) else CatalogImportResult.Rejected(preparation.summary)
                } else CatalogImportResult.Rejected(preparation.summary)
            }
        }
        val outcome = updateCatalog {
            val previousSubscription = subscriptionId?.let { dao.subscription(it) }
            // A worker never creates a subscription incidentally; only an explicit successful
            // user import may do that.
            if (!userInitiated && subscriptionId != null && previousSubscription == null) {
                return@updateCatalog null
            }
            if (subscriptionId != null && !attempt.claim(subscriptionId)) {
                return@updateCatalog null
            }
            val previousPlaylist = dao.playlist()
            val counts = applySnapshot(
                snapshot = snapshot(),
                channels = importableChannels,
                owner = subscriptionId ?: LOCAL_IMPORT_OWNER,
                removeOwners = buildSet {
                    subscriptionId?.let(::add)
                    if (userInitiated) add(BUNDLED_DEFAULT_OWNER)
                },
            )
            dao.savePlaylist(
                PlaylistEntity(
                    encryptedOrigin = secretBox.encrypt(origin),
                    encryptedEpgUrls = secretBox.encrypt(JSONArray(ready.snapshot.epgUrls).toString()),
                    updatedAtMs = System.currentTimeMillis(),
                    mode = if (userInitiated) DefaultPlaylistMode.CUSTOM else previousPlaylist?.mode,
                ),
            )
            if (subscriptionId != null) {
                saveSubscriptionAttempt(
                    id = subscriptionId,
                    origin = origin,
                    previous = previousSubscription,
                    attemptedAtMs = attempt.startedAtMs,
                    status = SUBSCRIPTION_OK,
                    successAtMs = attempt.startedAtMs,
                    channelCount = importableChannels.size,
                )
            }
            counts
        }
        if (outcome == null) return CatalogImportResult.Preserved(preparation.summary)
        return CatalogImportResult.Imported(
            summary = preparation.summary,
            channelCount = outcome.first,
            sourceCount = outcome.second,
        )
    }

    /**
     * 按服务端别名表把导入条目归因到 channel_id（契约 §1.1）。
     * 候选顺序：tvg-id、显示名、tvg-name；别名表为空时恒为 null（行为与过去一致）。
     */
    private fun attributedHubChannelId(channel: PlaylistChannel, aliases: ChannelAliasTable?): String? {
        if (aliases == null || aliases.isEmpty) return null
        return ChannelIdentity.resolveChannelId(channel.tvgId, aliases)
            ?: ChannelIdentity.resolveChannelId(channel.name, aliases)
            ?: ChannelIdentity.resolveChannelId(channel.tvgName, aliases)
    }

    private suspend fun CatalogUpdate.applySnapshot(
        snapshot: CatalogSnapshot,
        channels: List<PlaylistChannel>,
        owner: String,
        removeOwners: Set<String>,
    ): Pair<Int, Int> {
        val aliases = aliasTableProvider?.invoke()
        val bundled = owner == BUNDLED_DEFAULT_OWNER
        val attribution = if (bundled) null else aliases
        val cursor = MergeCursor(snapshot.retained(removeOwners))
        channels.groupBy { channel ->
            attributedHubChannelId(channel, attribution)?.let { "hub:$it" }
                ?: ChannelIdentity.knownKey(channel.tvgId, channel.name, channel.tvgName)?.let { "known:$it" }
                ?: "id:${ChannelIdentity.storageKey(channel.tvgId, channel.name, channel.tvgName) ?: channel.id}"
        }.values.forEach { grouped ->
            val channel = grouped.first()
            val hubChannelId = attributedHubChannelId(channel, attribution)
            val channelId = hubChannelId?.let(HubChannelIdentity::internalId)
                ?: ChannelIdentity.storageKey(channel.tvgId, channel.name, channel.tvgName)
                    ?.let { com.kantv.app.data.StableChannelId.create(it, null, "") }
                ?: channel.id
            cursor.merge(
                ChannelVariantInput(
                    id = channelId,
                    position = cursor.nextPosition,
                    tvgId = channel.tvgId,
                    name = ChannelIdentity.displayName(channel.tvgId, channel.name, channel.tvgName),
                    groupTitle = channel.groupTitle,
                    logoUrl = channel.logoUrl,
                    sources = grouped.map {
                        CatalogSource(it.request.url, it.request.headers, official = false, owners = setOf(owner))
                    },
                    identityKey = hubChannelId?.let(HubChannelIdentity::identityKey)
                        ?: ChannelIdentity.knownKey(channel.tvgId, channel.name, channel.tvgName),
                ),
            )
        }
        val current = cursor.populated(if (HUB_SUBSCRIPTION_OWNER in removeOwners) emptySet() else null)
        val changes = snapshot.changes(current, aliases)
        save(changes)
        // Bundled seeding reports saved totals. User imports historically report pre-dedupe totals.
        return if (bundled) changes.saved.size to changes.sourceCount
        else current.size to current.sumOf { it.sources.size }
    }

    suspend fun dedupeNameVariants(): Boolean = updateCatalog {
        val snapshot = snapshot()
        val changes = snapshot.changes(snapshot.rows, aliasTableProvider?.invoke())
        save(changes)
        changes.mergedVariants
    }

    private suspend fun snapshot() = CatalogSnapshot(dao.allChannels(), secretBox::decrypt, secretBox::encrypt)

    // SharedPreferences is outside Room. Publish id replacements only after a successful commit.
    private suspend fun <T> updateCatalog(
        beforeCommit: (() -> Unit)? = null,
        block: suspend CatalogUpdate.() -> T,
    ): T = CatalogPublication.update {
        val update = CatalogUpdate()
        val result = if (beforeCommit == null) {
            database.withTransaction { update.block() }
        } else {
            // Room 可能先通知观察者再返回。发布前仍响应取消，发布后须等到明确的提交/回滚结果，
            // 避免已提交但调用方被取消时把路由误恢复成旧正文。
            val caller = currentCoroutineContext()
            withContext(NonCancellable) {
                database.withTransaction {
                    caller.ensureActive()
                    val result = update.block()
                    caller.ensureActive()
                    beforeCommit()
                    result
                }
            }
        }
        if (update.hubReplacements.isNotEmpty()) {
            try {
                withContext(NonCancellable) { preferences?.replaceHubChannelIds(update.hubReplacements) }
            } catch (failure: Exception) {
                if (beforeCommit == null) throw failure
                throw CatalogPostCommitException(failure)
            }
        }
        result
    }

    private inner class CatalogUpdate {
        var hubReplacements: Map<String, ChannelEntity> = emptyMap()
            private set

        suspend fun save(changes: CatalogChanges) {
            for (ids in changes.removedIds.chunked(900)) dao.deleteChannelsByIds(ids)
            if (changes.changed.isNotEmpty()) dao.insertChannels(changes.changed)
            hubReplacements = changes.hubReplacements
        }
    }

    suspend fun playbackRequests(channelId: String): List<PlaybackRequest> {
        val channel = dao.channel(channelId) ?: return emptyList()
        val requests = buildCatalogPlaybackRequests(
            channel = channel,
            stored = decodeSources(channel.encryptedRequest),
            hubPlans = hubRoutes?.plansForInternal(channel.id).orEmpty(),
        )
        return localRouteHealth?.order(requests) ?: requests
    }

    private fun decodeSources(encryptedRequest: String) =
        CatalogSourceCodec.decode(secretBox.decrypt(encryptedRequest))

    private fun subscriptionIdFor(origin: String): String? = runCatching { URI(origin).scheme?.lowercase() }
        .getOrNull()?.takeIf { it == "http" || it == "https" }?.let {
            Hashing.sha256Hex(origin.toByteArray(Charsets.UTF_8))
        }

    private suspend fun saveSubscriptionAttempt(
        id: String,
        origin: String,
        previous: PlaylistSubscriptionEntity?,
        attemptedAtMs: Long,
        status: String,
        successAtMs: Long?,
        channelCount: Int,
    ) {
        dao.saveSubscription(
            PlaylistSubscriptionEntity(
                id = id,
                encryptedUrl = secretBox.encrypt(origin),
                lastAttemptAtMs = attemptedAtMs,
                lastSuccessAtMs = successAtMs,
                status = status,
                channelCount = channelCount,
                createdAtMs = previous?.createdAtMs ?: attemptedAtMs,
            ),
        )
    }

    private fun safeStatus(status: String): String = when {
        status in FIXED_SUBSCRIPTION_FAILURES -> status
        Regex("HTTP_[1-5][0-9]{2}").matches(status) -> status
        else -> SUBSCRIPTION_FAILED
    }

    private companion object {
        const val SUBSCRIPTION_OK = "SUCCESS"
        const val SUBSCRIPTION_REJECTED = "REJECTED_SNAPSHOT"
        const val SUBSCRIPTION_PRESERVED = "PRESERVED_SNAPSHOT"
        const val SUBSCRIPTION_FAILED = "FAILED"
        // New local imports are explicitly owned so a later subscription replacement cannot
        // mistake an identical URL for that subscription's sole source.
        const val LOCAL_IMPORT_OWNER = "local-import"
        const val HUB_ORIGIN = "hub://subscription"
        // This is provenance only. It is not a subscription identifier and never contains the
        // address from which the release asset was originally obtained.
        const val BUNDLED_DEFAULT_ORIGIN = "bundled://apk-default"
        val FIXED_SUBSCRIPTION_FAILURES = setOf(
            "SUBSCRIPTION_MISSING", "IMPORT_REJECTED", "IMPORT_PRESERVED", "PLAYLIST_TOO_LARGE",
            "PLAYLIST_INVALID", "URL_INVALID", "NETWORK_TIMEOUT", "NETWORK_UNAVAILABLE", "NETWORK_IO", "NETWORK_BLOCKED",
        )
    }
}

private const val HUB_SUBSCRIPTION_OWNER = "hub-subscription"
private const val BUNDLED_DEFAULT_OWNER = "apk-bundled-default"

/** The transaction's catalogue mutation, independent of Room and playlist metadata. */
internal fun CatalogSnapshot.applyHubSubscription(
    subscription: HubSubscription,
): Pair<CatalogChanges, CatalogImportResult.Imported> {
    val groupTitles = subscription.groups.associate { it.id to it.title }
    val importable = subscription.channels.filter { it.channelId.isNotBlank() }
    val cursor = MergeCursor(retained(setOf(HUB_SUBSCRIPTION_OWNER, BUNDLED_DEFAULT_OWNER)))
    var sourceCount = 0
    importable.forEach { hubChannel ->
        val incoming = HubRouteSelector.plans(hubChannel)
            .map { route ->
                CatalogSource(
                    route.uri,
                    emptyMap(),
                    official = false,
                    owners = setOf(HUB_SUBSCRIPTION_OWNER),
                )
            }
        cursor.merge(
            ChannelVariantInput(
                id = HubChannelIdentity.internalId(hubChannel.channelId),
                position = cursor.nextPosition,
                tvgId = hubChannel.channelId,
                name = hubChannel.display,
                groupTitle = hubChannel.groupId?.let { groupTitles[it] },
                logoUrl = hubChannel.logo,
                sources = incoming,
                identityKey = HubChannelIdentity.identityKey(hubChannel.channelId),
            ),
            fromHub = true,
        )
        sourceCount += incoming.size
    }
    // 兜底来源已被移除、且没有服务端线路的频道不再保留空壳。
    // 例外：本次订阅中的枢纽频道即使没有线路也要保留（服务端 coverage=missing），
    val hubPlaceholderIds = importable.mapTo(hashSetOf()) { HubChannelIdentity.internalId(it.channelId) }
    val current = cursor.populated(hubPlaceholderIds)
    // Use the incoming aliases while preparing the transaction, before publishing the shared cache.
    val changes = changes(current, subscription.aliasTable())
    return changes to CatalogImportResult.Imported(
        summary = ImportSummary(importable.size, 0, emptySet()),
        channelCount = current.size,
        sourceCount = sourceCount,
        removedIds = changes.removedIds.toSet(),
    )
}

// 断开时只剥离 Hub 所有权，不重新合并频道，也不清理无关来源。
internal fun CatalogSnapshot.withoutHubSubscription(): CatalogChanges {
    val retained = rows.mapNotNull { row ->
        if (row.sources.isEmpty() && HubChannelIdentity.isAuthoritative(row.identityKey)) return@mapNotNull null
        if (row.sources.none { HUB_SUBSCRIPTION_OWNER in it.owners }) return@mapNotNull row
        val remaining = CatalogSourceMerge.removeOwner(row.sources, HUB_SUBSCRIPTION_OWNER)
        if (remaining.isEmpty()) null else row.copy(sources = remaining)
    }
    return changes(retained, aliases = null, dedupe = false)
}

internal fun buildCatalogPlaybackRequests(
    channel: ChannelEntity,
    stored: List<CatalogSource>,
    hubPlans: List<HubRoutePlan>,
): List<PlaybackRequest> {
    val compatibility = com.kantv.app.playback.PlaybackCompatibilityPolicy.forChannel(
        channel.identityKey ?: ChannelIdentity.knownKey(channel.tvgId, channel.name),
        channel.id,
    )
    // A cached plan must not reintroduce a marked URL while the old row is still on disk.
    val markedUrls = stored.mapNotNullTo(hashSetOf()) { if (it.official) it.url else null }
    val hubRequests = hubPlans.filterNot { plan ->
        !HubRouteSelector.supports(plan.route, HubCaps.declared) ||
            plan.uri in markedUrls || RetiredOfficialWebCleanup.matches(plan.uri)
    }.map { plan ->
        PlaybackRequest(
            channelId = channel.id,
            uri = plan.uri,
            mimeType = plan.mimeType,
            requestHeaders = emptyMap(),
            preferredKernel = compatibility.preferredKernel,
            hubRoute = plan.route.wireName,
            // F1：只透传服务端下发的 url_key；不可归因时不构造回流记录（此处即为 null）。
            hubUrlKey = plan.urlKey,
            // 只来自枢纽元数据；普通 M3U 源保持 SourceQuality.NONE。
            quality = plan.qualityRank,
            mediaLabel = plan.media?.badgeLabel(),
            routeSourceKind = RouteSourceKind.HUB,
            drm = com.kantv.app.playback.ClearKeyPlaybackSupport.specFor(plan)?.let { spec ->
                com.kantv.app.playback.DrmRequest(spec.uuid, spec.keyResponseJson)
            },
        )
    }
    val storedRequests = stored.filterNot(RetiredOfficialWebCleanup::retired).map { source ->
        PlaybackRequest(
            channelId = channel.id,
            uri = source.url,
            mimeType = inferMimeType(source.url),
            requestHeaders = source.headers,
            preferredKernel = compatibility.preferredKernel,
            routeSourceKind = if (HUB_SUBSCRIPTION_OWNER in source.owners) RouteSourceKind.HUB else RouteSourceKind.M3U,
        )
    }
    return combinePlaybackRequests(hubRequests, storedRequests)
}

/** Hub plans arrive in score order. Stable quality sorting preserves that order for ties. */
internal fun combinePlaybackRequests(
    hubRequests: List<PlaybackRequest>,
    storedRequests: List<PlaybackRequest>,
): List<PlaybackRequest> {
    val hubUris = hubRequests.mapTo(hashSetOf()) { it.uri }
    val remaining = storedRequests.filterNot { it.uri in hubUris }
    return hubRequests.sortedByDescending { it.quality } + remaining
}

private fun inferMimeType(url: String): String? {
    val path = runCatching { URI(url).path.orEmpty().lowercase() }.getOrDefault("")
    return when {
        path.endsWith(".m3u8") -> "application/x-mpegURL"
        path.endsWith(".mpd") -> "application/dash+xml"
        path.endsWith(".ts") -> "video/mp2t"
        else -> null
    }
}

sealed interface CatalogImportResult {
    data class Imported(
        val summary: ImportSummary,
        val channelCount: Int,
        val sourceCount: Int,
        val removedIds: Set<String> = emptySet(),
    ) : CatalogImportResult
    data class Rejected(val summary: ImportSummary) : CatalogImportResult
    data class Preserved(val summary: ImportSummary) : CatalogImportResult
}

/** Any malformed line rejects the whole snapshot before any channel owners are removed. */
internal fun ReadyPlaylistImport.importableChannels(): List<PlaylistChannel> =
    if (summary.rejectedLines > 0) emptyList() else snapshot.channels.filterNot { channel ->
        RetiredOfficialWebCleanup.matches(channel.request.url) ||
            ChannelIdentity.isSuppressed(channel.tvgId, channel.name, channel.tvgName)
    }

/** Values persisted in playlist.mode. Do not expose arbitrary database content to the UI. */
object DefaultPlaylistMode {
    const val BUNDLED = "BUNDLED"
    const val CUSTOM = "CUSTOM"

    fun isSafe(value: String?): Boolean = value == BUNDLED || value == CUSTOM
}

/** Pure migration/first-run policy, kept separate so legacy decisions are directly testable. */
object DefaultPlaylistSeedingPolicy {
    fun shouldSeed(
        savedMode: String?,
        hasPlaylistRecord: Boolean,
        hasSubscriptions: Boolean,
        hasNativeSources: Boolean,
    ): Boolean = when (savedMode) {
        DefaultPlaylistMode.BUNDLED, DefaultPlaylistMode.CUSTOM -> false
        // Unknown future values and v3-era state are intentionally conservative. A playlist row,
        // subscription, or native source is evidence of user customisation.
        null -> !hasPlaylistRecord && !hasSubscriptions && !hasNativeSources
        else -> false
    }
}
