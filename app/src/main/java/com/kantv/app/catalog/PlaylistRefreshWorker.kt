package com.kantv.app.catalog

import android.content.Context
import androidx.core.content.edit
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.kantv.app.diagnostics.HubFeedbackQueues
import com.kantv.app.diagnostics.HubFeedbackUploadWorker
import com.kantv.app.playback.LocalRouteHealthStore
import com.kantv.app.playback.PlaybackActivityFlag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.ConnectException
import java.net.MalformedURLException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** 状态恢复即使失败也要把原取消信号交还给生命周期或 WorkManager。 */
internal suspend fun <T> rollbackOnCancellation(
    rollback: suspend () -> Unit,
    block: suspend () -> T,
): T = try {
    block()
} catch (cancelled: CancellationException) {
    try {
        withContext(NonCancellable) { rollback() }
    } catch (failure: Exception) {
        cancelled.addSuppressed(failure)
    }
    throw cancelled
}

/**
 * 刷新目录：**枢纽订阅为首选来源**，其后才是用户自建的 M3U 订阅。
 * 两条通道都保留旧目录：任何失败都不清空已有频道。
 */
class PlaylistRefreshWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val force = inputData.getBoolean(PlaylistRefreshScheduler.FORCE_KEY, false)
        val repository = HubWiring.repository(applicationContext)
        HubRefreshWorkerSupport.refresh(
            context = applicationContext,
            repository = repository,
            force = force,
            playbackActive = PlaybackActivityFlag::isActive,
        )
        PlaylistRefreshRunner.refresh(
            repository = repository,
            force = force,
            // 无感标准：用户在看直播时不抢带宽（多订阅串行拉取可能拖慢高码率直播），
            // 也避免用户自己的列表在观看中被改写。延后到下一次周期即可。
            playbackActive = PlaybackActivityFlag.isActive(),
        )
        // 回流上报只做「把队列发出去」，不占用前台。
        HubFeedbackUploadWorker.schedule(applicationContext)
        Result.success()
    }
}

/** 枢纽相关对象的唯一装配点，保证 Worker / 前台 / 探测程序使用同一套实现。 */
internal object HubWiring {
    @Volatile
    private var sharedSecretBox: SecretBox? = null

    @Volatile
    private var sharedStore: HubSubscriptionStore? = null

    @Volatile
    private var sharedRouteRegistry: HubRouteRegistry? = null

    @Volatile
    private var sharedRouteHealth: LocalRouteHealthStore? = null

    fun localRouteHealth(context: Context): LocalRouteHealthStore =
        sharedRouteHealth ?: synchronized(this) {
            sharedRouteHealth ?: LocalRouteHealthStore(context.applicationContext).also { sharedRouteHealth = it }
        }

    fun secretBox(context: Context): SecretBox =
        sharedSecretBox ?: synchronized(this) {
            sharedSecretBox ?: SecretBox(context.applicationContext).also { sharedSecretBox = it }
        }

    fun repository(context: Context): CatalogRepository = CatalogRepository(
        CatalogDatabase.get(context.applicationContext),
        secretBox(context),
        aliasTableProvider = { ChannelAliasStore.of(context.applicationContext).current() },
        hubRoutes = routeRegistry(context),
        preferences = AppPreferences(context.applicationContext),
        localRouteHealth = localRouteHealth(context),
    )

    fun store(context: Context): HubSubscriptionStore =
        // 进程级单例：Worker 写入的新 payload 必须对前台/探测程序立即可见，
        // 否则各实例的私有缓存会把文件覆盖回旧内容。
        sharedStore ?: synchronized(this) {
            sharedStore ?: HubSubscriptionStore(SharedPreferencesHubSubscriptionPersistence(context.applicationContext))
                .also { sharedStore = it }
        }

    fun routeRegistry(context: Context): HubRouteRegistry =
        // 进程级单例：复用已解析订阅与索引，避免每次构造 repository 或切台重复解析整份 JSON。
        sharedRouteRegistry ?: synchronized(this) {
            sharedRouteRegistry ?: HubRouteRegistry(store(context)).also { sharedRouteRegistry = it }
        }

    fun isHubConfigured(context: Context): Boolean =
        HubEndpointPolicy.validEndpoint(HubConfig.read(context.applicationContext).endpoint)

    private fun pairing(context: Context, repository: CatalogRepository) = HubPairingService(
        config = HubConfig.of(context),
        store = store(context),
        registry = routeRegistry(context),
        aliases = ChannelAliasStore.of(context),
        client = { HubSubscriptionClient(it, com.kantv.app.diagnostics.HubFeedbackIdentity.of(context)) },
        sink = repository,
    )

    suspend fun connectAndSync(
        context: Context,
        rawEndpoint: String,
        tokenUpdate: HubTokenUpdate,
        repository: CatalogRepository,
    ): HubPairingResult {
        val result = pairing(context.applicationContext, repository).connectAndSync(rawEndpoint, tokenUpdate)
        if (result is HubPairingResult.Connected) {
            PlaylistRefreshScheduler.ensureScheduled(context)
            if (result.hasStoredToken) HubFeedbackUploadWorker.schedule(context)
        }
        return result
    }

    suspend fun clearFeedbackToken(context: Context) = withContext(Dispatchers.IO) {
        store(context).mutate {
            val config = HubConfig.of(context)
            val endpoint = config.read().endpoint
            if (endpoint.isEmpty()) return@mutate
            val queues = HubFeedbackQueues.get(context, endpoint)
            withContext(NonCancellable) {
                config.clearFeedbackToken()
                // 上传完成时会按批次移除队首，清空前须取得同一消费权。
                while (!queues.results.uploading.compareAndSet(false, true)) delay(50)
                try {
                    queues.results.clear()
                    queues.notices.clear()
                } finally {
                    queues.results.uploading.set(false)
                }
            }
        }
    }

    suspend fun disconnect(context: Context, repository: CatalogRepository): Set<String> {
        val removed = pairing(context.applicationContext, repository).disconnect(
            repository::removeHubSubscriptionSources, AppPreferences(context)::removeChannels,
        )
        PlaylistRefreshScheduler.ensureScheduled(context)
        return removed
    }

    suspend fun coordinator(
        context: Context,
        repository: CatalogRepository = repository(context),
    ): HubSubscriptionCoordinator? {
        val appContext = context.applicationContext
        val store = store(appContext)
        // 原子读取端点和缓存代次，不能在换址清缓存与保存新配置之间构造旧客户端。
        val (configuration, generation) = store.mutate { HubConfig.read(appContext) to store.generation }
        if (!HubEndpointPolicy.validEndpoint(configuration.endpoint)) return null
        return HubSubscriptionCoordinator(
            store = store,
            generation = generation,
            client = HubSubscriptionClient(
                endpoint = configuration.endpoint,
                identity = com.kantv.app.diagnostics.HubFeedbackIdentity.of(appContext),
            ),
            sink = repository,
            aliasCache = ChannelAliasStore.of(appContext),
            onProtocolNote = { notice -> HubProtocolNotices.record(appContext, notice) },
            // P0-2 方案 C：名单指纹变化只留痕（客户端无跨启动持久的 url_key 归因缓存，
            // 指纹在 signed_params 内 -> ETag 变化 -> 下次刷新必拉新 payload 自愈）。
            onSignedParamsFingerprintChange = { previous, current ->
                android.util.Log.i(
                    "KanTvHub",
                    "signed_params fingerprint changed: $previous -> $current; " +
                        "server url_key semantics switched, next refresh re-fetches payload",
                )
            },
        )
    }

    suspend fun syncIfDue(
        context: Context,
        minIntervalMs: Long = HubRefreshPolicy.DEFAULT_FOREGROUND_INTERVAL_MS,
        repository: CatalogRepository = repository(context),
        playbackActive: () -> Boolean = PlaybackActivityFlag::isActive,
        nowMs: Long = System.currentTimeMillis(),
    ): HubRefreshOutcome =
        coordinator(context, repository)?.syncIfDue(
            minIntervalMs = minIntervalMs,
            playbackActive = playbackActive,
            nowMs = nowMs,
        ) ?: HubRefreshOutcome.Skipped("ENDPOINT_INVALID")

    suspend fun forceSync(
        context: Context,
        repository: CatalogRepository = repository(context),
        playbackActive: () -> Boolean = PlaybackActivityFlag::isActive,
        nowMs: Long = System.currentTimeMillis(),
    ): HubRefreshOutcome =
        coordinator(context, repository)?.forceSync(
            playbackActive = playbackActive,
            nowMs = nowMs,
        ) ?: HubRefreshOutcome.Skipped("ENDPOINT_INVALID")

    suspend fun syncOnPlaybackFailed(
        context: Context,
        minIntervalMs: Long = HubRefreshPolicy.PLAYBACK_FAILURE_SYNC_MIN_INTERVAL_MS,
        repository: CatalogRepository = repository(context),
        playbackActive: () -> Boolean = PlaybackActivityFlag::isActive,
        nowMs: Long = System.currentTimeMillis(),
    ): HubRefreshOutcome =
        coordinator(context, repository)?.syncOnPlaybackFailed(
            minIntervalMs = minIntervalMs,
            playbackActive = playbackActive,
            nowMs = nowMs,
        ) ?: HubRefreshOutcome.Skipped("ENDPOINT_INVALID")

    suspend fun syncForPlaybackRecovery(
        context: Context,
        minIntervalMs: Long = HubRefreshPolicy.PLAYBACK_RECOVERY_SYNC_MIN_INTERVAL_MS,
        repository: CatalogRepository = repository(context),
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean =
        coordinator(context, repository)?.syncForPlaybackRecovery(
            minIntervalMs = minIntervalMs,
            nowMs = nowMs,
        ) ?: false

    suspend fun applyDeferredIfAny(
        context: Context,
        repository: CatalogRepository = repository(context),
        playbackActive: () -> Boolean = PlaybackActivityFlag::isActive,
        nowMs: Long? = null,
    ): HubRefreshOutcome? =
        coordinator(context, repository)?.applyDeferredIfAny(
            nowMs = nowMs,
            playbackActive = playbackActive,
        )
}

/** 投递通道的执行封装：只为复用与可读性存在，本身不含业务策略。 */
internal object HubRefreshWorkerSupport {
    suspend fun refresh(
        context: Context,
        repository: CatalogRepository,
        force: Boolean,
        playbackActive: () -> Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): HubRefreshOutcome =
        HubWiring.coordinator(context, repository)?.refresh(
            force = force,
            playbackActive = playbackActive,
            nowMs = nowMs,
        ) ?: HubRefreshOutcome.Skipped("ENDPOINT_INVALID")
}

/**
 * 协议级事件（v1.1 §4 `notices[]`）的统一处理点：**本地留痕 + 排队上报**。
 *
 * v1 的结构性矛盾（§5.2 要求上报、§4 无字段承载）已由 v1.1 的 `notices[]` 解决，
 * 因此这里不再只做本地留痕。
 */
object HubProtocolNotices {
    fun record(context: Context, notice: com.kantv.app.catalog.HubNotice) {
        HubProtocolNotes.record(context, notice.code)
        HubFeedbackUploadWorker.reportNotice(context, notice)
    }
}

/** 协议级事件的本地副本（便于在设置页/诊断中展示；上报走 [HubProtocolNotices]）。 */
object HubProtocolNotes {
    private const val PREFS = "hub_protocol_notes"
    private const val KEY_LAST = "last_note"
    private const val KEY_COUNT_PREFIX = "count_"

    fun record(context: Context, code: String?) {
        if (code.isNullOrBlank()) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val count = prefs.getInt(KEY_COUNT_PREFIX + code, 0) + 1
        prefs.edit {
            putString(KEY_LAST, code)
            putInt(KEY_COUNT_PREFIX + code, count)
        }
    }

    fun last(context: Context): String? =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAST, null)
}

/** Aggregate outcome of a custom-subscription refresh batch (never includes URLs or exception text). */
internal data class PlaylistRefreshSummary(
    val total: Int = 0,
    val succeeded: Int = 0,
    val failed: Int = 0,
    val skipped: Int = 0,
) {
    val hasSubscriptions: Boolean get() = total > 0
}

internal interface PlaylistRefreshTarget {
    suspend fun subscriptions(): List<PlaylistSubscriptionEntity>
    suspend fun recordSubscriptionAttempt(subscriptionId: String, attempt: PlaylistAttempt)
    suspend fun rollbackSubscriptionAttempt(subscriptionId: String, attempt: PlaylistAttempt)
    suspend fun refreshUrl(subscriptionId: String): String?
    suspend fun import(
        playlist: String,
        origin: String,
        attempt: PlaylistAttempt,
        userInitiated: Boolean,
    ): CatalogImportResult
    suspend fun recordSubscriptionFailure(subscriptionId: String, status: String, attempt: PlaylistAttempt)
}

/**
 * Refresh core kept independent of WorkManager so debug probes and unit tests can run the same
 * batch behavior against an isolated catalog with a synthetic loader.
 */
internal object PlaylistRefreshRunner {
    private val refreshMutex = Mutex()

    suspend fun refresh(
        repository: CatalogRepository,
        force: Boolean,
        playbackActive: Boolean = false,
        loader: (String) -> String = { PlaylistLoader().fromUrl(it) },
        nowMs: () -> Long = System::currentTimeMillis,
    ): PlaylistRefreshSummary = refresh(
        target = object : PlaylistRefreshTarget {
            override suspend fun subscriptions() = repository.subscriptions()
            override suspend fun recordSubscriptionAttempt(subscriptionId: String, attempt: PlaylistAttempt) =
                repository.recordSubscriptionAttempt(subscriptionId, attempt)
            override suspend fun rollbackSubscriptionAttempt(subscriptionId: String, attempt: PlaylistAttempt) =
                repository.rollbackSubscriptionAttempt(subscriptionId, attempt)
            override suspend fun refreshUrl(subscriptionId: String) = repository.refreshUrl(subscriptionId)
            override suspend fun import(
                playlist: String,
                origin: String,
                attempt: PlaylistAttempt,
                userInitiated: Boolean,
            ) = repository.import(playlist, origin, attempt, userInitiated)
            override suspend fun recordSubscriptionFailure(
                subscriptionId: String,
                status: String,
                attempt: PlaylistAttempt,
            ) = repository.recordSubscriptionFailure(subscriptionId, status, attempt)
        },
        force = force,
        playbackActive = playbackActive,
        loader = loader,
        nowMs = nowMs,
    )

    internal suspend fun refresh(
        target: PlaylistRefreshTarget,
        force: Boolean,
        playbackActive: Boolean = false,
        loader: (String) -> String = { PlaylistLoader().fromUrl(it) },
        nowMs: () -> Long = System::currentTimeMillis,
    ): PlaylistRefreshSummary {
        // 播放中不刷新用户订阅：避免与直播抢带宽，也避免列表在观看时被改写。
        if (playbackActive && !force) return PlaylistRefreshSummary()
        return refreshMutex.withLock {
            // Read after acquiring the process-wide lock: a periodic work item that was waiting
            // behind a manual refresh sees the new attempt timestamp and skips it.
            val subscriptions = target.subscriptions()
            var succeeded = 0
            var failed = 0
            var skipped = 0
            subscriptions.forEach { subscription ->
                val startedAtMs = nowMs()
                if (!force && !PlaylistRefreshPolicy.shouldRefresh(subscription, startedAtMs)) {
                    skipped++
                    return@forEach
                }
                if (refreshOne(target, subscription.id, startedAtMs, loader)) {
                    succeeded++
                } else {
                    failed++
                }
            }
            PlaylistRefreshSummary(
                total = subscriptions.size,
                succeeded = succeeded,
                failed = failed,
                skipped = skipped,
            )
        }
    }

    private suspend fun refreshOne(
        target: PlaylistRefreshTarget,
        subscriptionId: String,
        startedAtMs: Long,
        loader: (String) -> String,
    ): Boolean {
        val attempt = PlaylistAttempt(startedAtMs)
        return rollbackOnCancellation({ target.rollbackSubscriptionAttempt(subscriptionId, attempt) }) {
            try {
                // An attempt write failure is isolated to this subscription like a network failure.
                target.recordSubscriptionAttempt(subscriptionId, attempt)
                // The repository decrypts only for this request. Do not log, return, or persist this URL.
                val refreshUrl = target.refreshUrl(subscriptionId)
                if (refreshUrl == null) {
                    recordFailure(target, subscriptionId, PlaylistRefreshStatus.SUBSCRIPTION_MISSING, attempt)
                    return@rollbackOnCancellation false
                }
                val playlist = loader(refreshUrl)
                currentCoroutineContext().ensureActive()
                when (target.import(playlist, refreshUrl, attempt, userInitiated = false)) {
                    is CatalogImportResult.Imported -> true
                    is CatalogImportResult.Rejected -> {
                        recordFailure(
                            target,
                            subscriptionId,
                            PlaylistRefreshStatus.IMPORT_REJECTED,
                            attempt,
                        )
                        false
                    }
                    is CatalogImportResult.Preserved -> {
                        recordFailure(
                            target,
                            subscriptionId,
                            PlaylistRefreshStatus.IMPORT_PRESERVED,
                            attempt,
                        )
                        false
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                recordFailure(target, subscriptionId, PlaylistRefreshStatus.from(failure), attempt)
                false
            }
        }
    }

    private suspend fun recordFailure(
        target: PlaylistRefreshTarget,
        subscriptionId: String,
        status: String,
        attempt: PlaylistAttempt,
    ) {
        try {
            currentCoroutineContext().ensureActive()
            target.recordSubscriptionFailure(subscriptionId, status, attempt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The next subscription must still run if this subscription's status write is unavailable.
        }
    }
}

/** Pure timing and safe status policy: no exception text, URL, headers, or credentials escape here. */
object PlaylistRefreshPolicy {
    const val REFRESH_INTERVAL_MS = 60L * 60L * 1_000L

    fun shouldCatchUp(subscriptions: List<PlaylistSubscriptionEntity>, nowMs: Long): Boolean =
        subscriptions.any { shouldRefresh(it, nowMs) }

    fun shouldRefresh(subscription: PlaylistSubscriptionEntity, nowMs: Long): Boolean =
        nowMs < subscription.lastAttemptAtMs ||
            (isStale(subscription.lastAttemptAtMs, nowMs) && isStale(subscription.lastSuccessAtMs, nowMs))

    private fun isStale(timestampMs: Long?, nowMs: Long): Boolean =
        timestampMs == null || timestampMs <= 0L || nowMs < timestampMs || nowMs - timestampMs >= REFRESH_INTERVAL_MS
}

object PlaylistRefreshStatus {
    const val SUBSCRIPTION_MISSING = "SUBSCRIPTION_MISSING"
    const val IMPORT_REJECTED = "IMPORT_REJECTED"
    const val IMPORT_PRESERVED = "IMPORT_PRESERVED"
    const val PLAYLIST_TOO_LARGE = "PLAYLIST_TOO_LARGE"
    const val PLAYLIST_INVALID = "PLAYLIST_INVALID"
    const val URL_INVALID = "URL_INVALID"
    const val NETWORK_TIMEOUT = "NETWORK_TIMEOUT"
    const val NETWORK_UNAVAILABLE = "NETWORK_UNAVAILABLE"
    const val NETWORK_IO = "NETWORK_IO"
    const val NETWORK_BLOCKED = "NETWORK_BLOCKED"

    fun from(failure: Throwable): String = when (failure) {
        is PlaylistLoadException.HttpStatus -> "HTTP_${failure.status.coerceIn(100, 599)}"
        PlaylistLoadException.TooLarge -> PLAYLIST_TOO_LARGE
        is MalformedURLException -> URL_INVALID
        is SocketTimeoutException -> NETWORK_TIMEOUT
        is UnknownHostException, is ConnectException, is SSLException -> NETWORK_UNAVAILABLE
        is SecurityException -> NETWORK_BLOCKED
        is java.io.IOException -> NETWORK_IO
        else -> PLAYLIST_INVALID
    }
}
