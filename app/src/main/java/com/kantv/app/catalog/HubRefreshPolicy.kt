package com.kantv.app.catalog

/** 一次拉取之后要执行的动作。 */
enum class HubApplyAction {
    /** 应用服务端下发的新订阅（B1：播放中后台无感应用，不打断当前播放流或浏览焦点）。 */
    APPLY,

    /** 保留上一次成功结果（含 304「无变化」、schema 过高与各类失败）。 */
    KEEP_PREVIOUS,
}

/** 动作原因，固定枚举，可用于状态展示与单测断言。 */
enum class HubApplyReason {
    FETCH_SUCCEEDED,
    NOT_MODIFIED,
    SCHEMA_UNSUPPORTED,
    FETCH_FAILED,
}

data class HubRefreshDecision(
    val action: HubApplyAction,
    val reason: HubApplyReason,
    val subscription: HubSubscription? = null,
    val payload: String? = null,
    val etag: String? = null,
) {
    val shouldRebuildCatalog: Boolean get() = action == HubApplyAction.APPLY

    /** 契约 §5.2：客户端遇到更高的 hub_schema 时需「上报一条 feedback 说明」。 */
    val shouldReportSchemaMismatch: Boolean get() = reason == HubApplyReason.SCHEMA_UNSUPPORTED
}

/** 目录的来源，用于明确「内置清单只是离线兜底」。 */
enum class HubCatalogSource {
    /** 服务端订阅（当前生效）。 */
    HUB_SUBSCRIPTION,

    /** 上一次成功的服务端结果（离线兜底，服务端暂时不可达）。 */
    HUB_CACHE,

    /** 内置 asset 清单：从未成功拉取过服务端订阅时才使用。 */
    BUNDLED_FALLBACK,

    NONE,
}

/**
 * 刷新与应用的纯策略。**不**做任何 I/O，因此可以直接单测。
 *
 * 与既有 M3U 刷新语义一一对应：
 * - 拉取失败 → 保留上一次成功结果，绝不清空。
 * - 304 → 无变化，不重建目录。
 * - B1：播放中允许后台无感应用（不打断当前播放流或浏览焦点）；旧版残留 pending 也会立即补应用。
 * - 从未成功过 → 使用内置 fallback 清单，并立即尝试拉取。
 */
object HubRefreshPolicy {
    /** 后台 WorkManager 兜底拉取频率（契约 §6 默认每小时）。 */
    const val REFRESH_INTERVAL_MS = 60L * 60L * 1_000L

    /** 前台轻量心跳拉取间隔（仅发毫秒级条件请求，304 不重建目录）。 */
    const val DEFAULT_FOREGROUND_INTERVAL_MS = 5L * 60L * 1_000L

    /** 前台冷启动/回到前台防抖间隔。 */
    const val FOREGROUND_RESUME_MIN_INTERVAL_MS = 20_000L

    /** 打开频道列表/搜索页触发同步的防抖间隔。 */
    const val BROWSE_SYNC_MIN_INTERVAL_MS = 60_000L

    /** 播放恢复/缓冲期间的自愈同步防抖间隔（B1）。 */
    const val PLAYBACK_RECOVERY_SYNC_MIN_INTERVAL_MS = 20_000L

    /** 播放全线路失败后的自愈同步防抖间隔。 */
    const val PLAYBACK_FAILURE_SYNC_MIN_INTERVAL_MS = 15_000L

    /**
     * payload 最大存活期固定为 2 小时（与前台短周期解耦）：
     * 超过后不再带 If-None-Match，强制服务端回 200 与新鲜签名；短周期检查仍带 If-None-Match。
     */
    const val MAX_PAYLOAD_AGE_MS = 2L * 60L * 60L * 1_000L

    /** 失败退避阶梯：30s -> 2m -> 5m，避免瞬时网络抖动或服务端 503 锁死 60 分钟。 */
    const val FAILURE_BACKOFF_INITIAL_MS = 30_000L
    const val FAILURE_BACKOFF_SECOND_MS = 2L * 60L * 1_000L
    const val FAILURE_BACKOFF_MAX_MS = 5L * 60L * 1_000L
    const val MAX_RETRY_AFTER_MS = 60L * 60L * 1_000L

    fun failureBackoffMs(consecutiveFailures: Int): Long = when {
        consecutiveFailures <= 1 -> FAILURE_BACKOFF_INITIAL_MS
        consecutiveFailures == 2 -> FAILURE_BACKOFF_SECOND_MS
        else -> FAILURE_BACKOFF_MAX_MS
    }

    /**
     * 是否需要拉取。
     * - `force` 对应显式刷新动作，绕过所有间隔与退避。
     * - 存在 `nextRetryAtMs`（失败退避或服务端 503 Retry-After）时严格遵守该时间点。
     * - 正常状态遵守 [minIntervalMs]（默认 [REFRESH_INTERVAL_MS]）。
     */
    fun shouldRefresh(
        state: HubSubscriptionState,
        nowMs: Long,
        force: Boolean = false,
        minIntervalMs: Long = REFRESH_INTERVAL_MS,
    ): Boolean {
        if (force) return true
        if (state.lastAttemptAtMs <= 0L || nowMs < state.lastAttemptAtMs) return true
        if (state.nextRetryAtMs > 0L) {
            return nowMs >= state.nextRetryAtMs
        }
        if (state.consecutiveFailures > 0) {
            return nowMs - state.lastAttemptAtMs >= failureBackoffMs(state.consecutiveFailures)
        }
        return nowMs - state.lastAttemptAtMs >= minIntervalMs.coerceAtLeast(0L)
    }

    /**
     * 缓存里若还有旧版升级残留的未应用订阅，直接补上（B1 允许播放中后台无感应用）：
     * 否则下一次条件请求会带着这份未应用正文的 ETag，304 只保留屏幕上的旧目录。
     */
    fun shouldApplyPending(state: HubSubscriptionState, playbackActive: Boolean = false): Boolean =
        state.hasPendingApply

    /** 最近一次成功订阅超过 [MAX_PAYLOAD_AGE_MS] 时跳过条件请求头，防止 304 无限续期过期签名。 */
    fun shouldOmitIfNoneMatch(state: HubSubscriptionState, nowMs: Long): Boolean =
        state.hasSuccessfulSubscription &&
            (nowMs < state.lastSuccessAtMs || nowMs - state.lastSuccessAtMs >= MAX_PAYLOAD_AGE_MS)

    fun decide(
        outcome: HubFetchOutcome,
        playbackActive: Boolean = false,
        supportedSchema: Int,
    ): HubRefreshDecision = when (outcome) {
        is HubFetchOutcome.NotModified ->
            HubRefreshDecision(HubApplyAction.KEEP_PREVIOUS, HubApplyReason.NOT_MODIFIED)
        is HubFetchOutcome.Failed ->
            HubRefreshDecision(HubApplyAction.KEEP_PREVIOUS, HubApplyReason.FETCH_FAILED)
        is HubFetchOutcome.Fetched -> when {
            outcome.subscription.hubSchema > supportedSchema ->
                HubRefreshDecision(HubApplyAction.KEEP_PREVIOUS, HubApplyReason.SCHEMA_UNSUPPORTED)
            else -> HubRefreshDecision(
                HubApplyAction.APPLY,
                HubApplyReason.FETCH_SUCCEEDED,
                subscription = outcome.subscription,
                payload = outcome.payload,
                etag = outcome.etag,
            )
        }
    }

    /**
     * 目录来源判定：
     * - 有过成功订阅 → 服务端结果（或它的离线缓存）；
     * - 从未成功过 → 内置 fallback 清单（并应立即尝试拉取）。
     */
    fun catalogSource(state: HubSubscriptionState, hasChannels: Boolean): HubCatalogSource = when {
        state.hasSuccessfulSubscription -> HubCatalogSource.HUB_CACHE
        hasChannels -> HubCatalogSource.BUNDLED_FALLBACK
        else -> HubCatalogSource.NONE
    }

    /**
     * 是否用内置 fallback 清单兜底：仅在从未成功拉取过服务端订阅、且本机还没有任何频道时。
     * 一旦有过成功订阅（无论当前是否可达），都不再用 asset 覆盖服务端结果。
     */
    fun shouldSeedBundledFallback(state: HubSubscriptionState, hasChannels: Boolean): Boolean =
        !state.hasSuccessfulSubscription && !hasChannels
}
