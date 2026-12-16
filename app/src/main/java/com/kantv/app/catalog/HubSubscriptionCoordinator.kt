package com.kantv.app.catalog

import com.kantv.app.BuildConfig
import com.kantv.app.playback.PlaybackActivityFlag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException

sealed interface HubRefreshOutcome {
    data class Applied(val seq: Long, val channelCount: Int, val sourceCount: Int) : HubRefreshOutcome

    /** 304：无变化，目录未重建。 */
    data object Unchanged : HubRefreshOutcome

    data class Failed(val status: String) : HubRefreshOutcome

    data class SchemaUnsupported(val serverSchema: Int) : HubRefreshOutcome

    data class Skipped(val reason: String) : HubRefreshOutcome

    val rebuiltCatalog: Boolean get() = this is Applied
}

/**
 * 落库端端口。抽出接口的唯一目的是让「拉取 → 决策 → 应用/保留」这条链路
 * 可以在 JVM 单测里跑通，而不必启动 Room / Android。
 */
interface HubCatalogSink {
    /** 在目录事务最后一步调用 publish，发布失败必须中止事务。 */
    suspend fun applyHubSubscription(
        subscription: HubSubscription,
        startedAtMs: Long,
        publish: () -> Unit,
    ): CatalogImportResult
}

/**
 * 枢纽拉取与应用的编排：唯一把「客户端 + 策略 + 落库」串起来的地方。
 *
 * 纪律：
 * - 决策全部交给 [HubRefreshPolicy]，本类不做策略判断。
 * - 失败 / 304 / schema 过高一律保留旧数据（契约 §6）。
 * - B1：播放中允许在后台无感应用订阅目录与路由视图，不打断当前播放流或浏览焦点。
 * - 别名表只在服务端响应成功解析后写入（不得本地维护第二份）。
 * - 协议级事件（v1.1 §4 `notices[]`）通过 [onProtocolNote] 交给调用方「本地留痕 + 排队上报」。
 */
class HubSubscriptionCoordinator(
    private val store: HubSubscriptionStore,
    private val client: HubSubscriptionClient,
    private val sink: HubCatalogSink,
    private val aliasCache: ChannelAliasCache? = null,
    private val supportedSchema: Int = BuildConfig.HUB_SCHEMA,
    private val generation: Long = store.generation,
    private val onProtocolNote: (HubNotice) -> Unit = {},
    /**
     * 服务端 `signed_params.fingerprint` 变化回调（P0-2 方案 C，契约加法字段）。
     * 指纹变化 = 服务端 url_key 语义已切换；默认无操作，由接线方决定如何留痕。
     * 枢纽链路的 url_key 始终来自服务端 payload，本类不做任何本地重算。
     */
    private val onSignedParamsFingerprintChange: (previous: String?, current: String) -> Unit = { _, _ -> },
) {
    suspend fun refresh(
        force: Boolean = false,
        playbackActive: () -> Boolean = PlaybackActivityFlag::isActive,
        nowMs: Long = System.currentTimeMillis(),
        minIntervalMs: Long = HubRefreshPolicy.REFRESH_INTERVAL_MS,
    ): HubRefreshOutcome = withContext(Dispatchers.IO) {
        val prefetched = store.mutate {
            if (generation != store.generation) return@mutate Prefetch.Finished(HubRefreshOutcome.Skipped("STALE"))
            val state = store.state()
            if (!HubRefreshPolicy.shouldRefresh(state, nowMs, force, minIntervalMs)) {
                // 未到点不访问网络，但旧版升级残留的待应用订阅已经在本地，直接补上。
                val outcome = if (HubRefreshPolicy.shouldApplyPending(state, playbackActive())) {
                    applyDeferredUnlocked(nowMs) ?: HubRefreshOutcome.Skipped("NOT_DUE")
                } else {
                    HubRefreshOutcome.Skipped("NOT_DUE")
                }
                Prefetch.Finished(outcome)
            } else {
                Prefetch.Ready(state, store.recordAttempt(nowMs))
            }
        }
        if (prefetched is Prefetch.Finished) return@withContext prefetched.outcome
        val (state, attempt) = prefetched as Prefetch.Ready
        rollbackOnCancellation({ store.mutate { store.rollbackAttempt(attempt) } }) {
            val ifNoneMatch = if (HubRefreshPolicy.shouldOmitIfNoneMatch(state, nowMs)) {
                null
            } else {
                state.etag.takeIf { state.hasSuccessfulSubscription }
            }
            val outcome = client.fetch(ifNoneMatch = ifNoneMatch)
            // 阻塞 HTTP 返回时，前台或 Worker 可能已停止。
            currentCoroutineContext().ensureActive()
            store.complete(attempt) {
                val decision = HubRefreshPolicy.decide(outcome, playbackActive(), supportedSchema)
                when (decision.action) {
                    HubApplyAction.KEEP_PREVIOUS -> {
                        val kept = keepPrevious(decision, outcome, nowMs)
                        // 304 / 失败都不带新正文。若旧版升级残留了未应用缓存，立即补上。
                        if (HubRefreshPolicy.shouldApplyPending(store.state(), playbackActive())) {
                            applyDeferredUnlocked(nowMs) ?: kept
                        } else {
                            kept
                        }
                    }
                    HubApplyAction.APPLY -> apply(decision, nowMs)
                }
            } ?: HubRefreshOutcome.Skipped("STALE")
        }
    }

    /**
     * 前台/事件触发的进程内轻量同步：超过 [minIntervalMs]（或在失败退避窗口到期后）直接向枢纽发起
     * 条件请求（LAN 304 毫秒级返回）；新订阅在后台无感应用，不打断播放或浏览焦点。
     */
    suspend fun syncIfDue(
        minIntervalMs: Long = HubRefreshPolicy.DEFAULT_FOREGROUND_INTERVAL_MS,
        playbackActive: () -> Boolean = PlaybackActivityFlag::isActive,
        nowMs: Long = System.currentTimeMillis(),
    ): HubRefreshOutcome = refresh(
        force = false,
        playbackActive = playbackActive,
        nowMs = nowMs,
        minIntervalMs = minIntervalMs,
    )

    /** 显式强制同步（如设置页“立即刷新”）：绕过时间间隔与失败退避直接拉取。 */
    suspend fun forceSync(
        playbackActive: () -> Boolean = PlaybackActivityFlag::isActive,
        nowMs: Long = System.currentTimeMillis(),
    ): HubRefreshOutcome = refresh(
        force = true,
        playbackActive = playbackActive,
        nowMs = nowMs,
    )

    /**
     * 播放全线路失败后的自愈同步：遵守短防抖 [minIntervalMs]（默认 15s）与 503 Retry-After；
     * 若命中新订阅并应用成功（返回 [HubRefreshOutcome.Applied]），调用方即可立即用新线路重试。
     */
    suspend fun syncOnPlaybackFailed(
        minIntervalMs: Long = HubRefreshPolicy.PLAYBACK_FAILURE_SYNC_MIN_INTERVAL_MS,
        playbackActive: () -> Boolean = PlaybackActivityFlag::isActive,
        nowMs: Long = System.currentTimeMillis(),
    ): HubRefreshOutcome = refresh(
        force = false,
        playbackActive = playbackActive,
        nowMs = nowMs,
        minIntervalMs = minIntervalMs,
    )

    /**
     * 播放恢复/缓冲期间的节流自愈同步（B1）：在 [minIntervalMs]（默认 20s）防抖和失败退避窗口外
     * 向枢纽发起条件请求，并在后台无感应用新阵容（不打断当前播放流）。
     * 仅当拉取并应用了更新的订阅正文或 ETag 时返回 true，供播放层刷新后备候选线路。
     */
    suspend fun syncForPlaybackRecovery(
        minIntervalMs: Long = HubRefreshPolicy.PLAYBACK_RECOVERY_SYNC_MIN_INTERVAL_MS,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val before = store.state()
        val outcome = refresh(
            force = false,
            playbackActive = PlaybackActivityFlag::isActive,
            nowMs = nowMs,
            minIntervalMs = minIntervalMs,
        )
        if (outcome !is HubRefreshOutcome.Applied) return false
        val after = store.state()
        return after.appliedPayload != before.appliedPayload ||
            (after.lastAppliedEtag != null && after.lastAppliedEtag != before.lastAppliedEtag) ||
            after.lastAppliedSeq != before.lastAppliedSeq
    }

    /**
     * 补应用旧版升级可能残留的待应用订阅：把已缓存但尚未生效的订阅落到目录。
     * 无待应用内容时返回 null。
     */
    suspend fun applyDeferredIfAny(
        nowMs: Long? = null,
        playbackActive: () -> Boolean = PlaybackActivityFlag::isActive,
    ): HubRefreshOutcome? = withContext(Dispatchers.IO) {
        store.mutate {
            if (generation == store.generation) applyDeferredUnlocked(nowMs ?: System.currentTimeMillis()) else null
        }
    }

    private suspend fun applyDeferredUnlocked(nowMs: Long): HubRefreshOutcome? {
        // 已接收的正文与新拉取的尝试时钟独立。补应用只消费锁内最新的待应用快照。
        val state = store.state()
        val payload = state.pendingPayload ?: return null
        val parsed = HubSubscriptionParser.parse(payload) as? HubParseOutcome.Parsed ?: return null
        if (parsed.subscription.hubSchema > supportedSchema) {
            onProtocolNote(schemaUnsupportedNotice(parsed.subscription.hubSchema))
            store.recordFailure(HubSubscriptionStatus.SCHEMA_UNSUPPORTED, nowMs)
            return HubRefreshOutcome.SchemaUnsupported(parsed.subscription.hubSchema)
        }
        return applyDecision(
            parsed.subscription,
            payload,
            state.etag,
            parsed.subscription.seq,
            nowMs,
            preserveFreshness = true,
        )
    }

    private sealed interface Prefetch {
        data class Finished(val outcome: HubRefreshOutcome) : Prefetch
        data class Ready(val state: HubSubscriptionState, val attempt: HubAttempt) : Prefetch
    }

    /** §4 的 detail 只写协商事实，不含任何 URL / header / 凭据。 */
    private fun schemaUnsupportedNotice(serverSchema: Int): HubNotice =
        HubNotice(
            code = HubNotice.CODE_SCHEMA_UNSUPPORTED,
            detail = "client supports $supportedSchema, server sent $serverSchema",
        )

    private suspend fun keepPrevious(
        decision: HubRefreshDecision,
        outcome: HubFetchOutcome,
        nowMs: Long,
    ): HubRefreshOutcome = when (decision.reason) {
        HubApplyReason.NOT_MODIFIED -> {
            store.recordNotModified(nowMs)
            HubRefreshOutcome.Unchanged
        }
        HubApplyReason.SCHEMA_UNSUPPORTED -> {
            val serverSchema = (outcome as? HubFetchOutcome.Fetched)?.subscription?.hubSchema ?: -1
            // 契约 §5.2：拒绝应用 + 保留上一次成功结果，并通过 §4 的 `notices[]` 上报协议级事件
            // （v1.1 新增字段，因此不再受「results 必须有非空 channel_id」的限制）。
            onProtocolNote(schemaUnsupportedNotice(serverSchema))
            store.recordFailure(HubSubscriptionStatus.SCHEMA_UNSUPPORTED, nowMs)
            HubRefreshOutcome.SchemaUnsupported(serverSchema)
        }
        else -> {
            val failed = outcome as? HubFetchOutcome.Failed
            val status = failed?.status ?: HubSubscriptionStatus.INVALID_PAYLOAD
            store.recordFailure(status, nowMs, failed?.retryAfterSeconds)
            HubRefreshOutcome.Failed(status)
        }
    }

    private suspend fun apply(
        decision: HubRefreshDecision,
        nowMs: Long,
    ): HubRefreshOutcome {
        val subscription = decision.subscription ?: return HubRefreshOutcome.Failed(HubSubscriptionStatus.INVALID_PAYLOAD)
        val payload = decision.payload ?: return HubRefreshOutcome.Failed(HubSubscriptionStatus.INVALID_PAYLOAD)
        return applyDecision(subscription, payload, decision.etag, subscription.seq, nowMs)
    }

    private suspend fun applyDecision(
        subscription: HubSubscription,
        payload: String,
        etag: String?,
        seq: Long,
        nowMs: Long,
        preserveFreshness: Boolean = false,
    ): HubRefreshOutcome {
        val previous = store.state()
        val previousAliases = aliasCache?.current()
        var publishing = false
        var replacingAliases = false
        val result = try {
            sink.applyHubSubscription(subscription, nowMs) {
                publishing = true
                store.recordSuccess(
                    payload, etag, seq, nowMs,
                    applied = true,
                    signedParamsFingerprint = subscription.signedParams?.fingerprint,
                    preserveFreshness = preserveFreshness,
                )
                if (aliasCache != null) {
                    replacingAliases = true
                    aliasCache.replace(subscription.aliasTable())
                }
            }
        } catch (failure: CatalogPostCommitException) {
            throw failure
        } catch (failure: Exception) {
            // Room 事务回滚时，已写入的正文和别名也要恢复。写正文失败时别名尚未发布。
            try {
                if (publishing) store.restorePublication(previous)
            } catch (rollback: Exception) {
                failure.addSuppressed(rollback)
                throw failure
            } finally {
                if (replacingAliases && previousAliases != null) {
                    try {
                        aliasCache?.replace(previousAliases)
                    } catch (rollback: Exception) {
                        failure.addSuppressed(rollback)
                        throw failure
                    }
                }
            }
            if (failure is CancellationException) throw failure
            store.recordFailure(HubSubscriptionStatus.STORAGE_IO, nowMs)
            if (!publishing && failure !is IOException) throw failure
            return HubRefreshOutcome.Failed(HubSubscriptionStatus.STORAGE_IO)
        }
        noteFingerprintChange(subscription, previous.signedParamsFingerprint)
        return when (result) {
            is CatalogImportResult.Imported -> HubRefreshOutcome.Applied(seq, result.channelCount, result.sourceCount)
            // 空清单同样视为成功（服务端可能只投递 unsupported_for_client）。
            is CatalogImportResult.Preserved, is CatalogImportResult.Rejected ->
                HubRefreshOutcome.Applied(seq, 0, 0)
        }
    }

    /**
     * 指纹变化检测（P0-2 方案 C）：最近一次成功订阅的 `signed_params.fingerprint`
     * 与持久化锚点不一致时回调（首次见到指纹也会回调，previous=null）。
     * 客户端不持有跨启动持久的 url_key 归因缓存（payload 即服务端原文，ETag 机制保证
     * 指纹变化后下一次刷新必拉新 payload），因此只需留痕，无需清理任何本地状态。
     */
    private fun noteFingerprintChange(subscription: HubSubscription, previous: String?) {
        val current = subscription.signedParams?.fingerprint ?: return
        if (current != previous) {
            onSignedParamsFingerprintChange(previous, current)
        }
    }
}
