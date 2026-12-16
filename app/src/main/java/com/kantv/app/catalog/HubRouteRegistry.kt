package com.kantv.app.catalog

import com.kantv.app.playback.HubRoutePlan
import com.kantv.app.playback.HubRouteSelector

/**
 * 已应用的枢纽订阅（内存视图）。
 *
 * 职责：把「服务端下发的 route 元数据」暴露给播放层与回流层。
 * - 播放层用它构造带 route / url_key / ClearKey 的播放请求。
 * - 回流层用它取 url_key（只上报哈希）。
 *
 * 只读本地已持久化的服务端 payload，**不**产生任何新数据。
 */
class HubRouteRegistry(
    private val store: HubSubscriptionStore,
) {
    private var memoPayload: String? = null
    private var memoSubscription: HubSubscription? = null
    private var memoByInternal: Map<String, HubChannel> = emptyMap()

    @Synchronized
    fun reset() {
        memoPayload = null
        memoSubscription = null
        memoByInternal = emptyMap()
    }

    /** 仅解析已应用的正文。播放中拉取的新订阅即使已经落盘，也不能用于换源。 */
    @Synchronized
    fun subscription(): HubSubscription? {
        val payload = store.appliedPayload() ?: run {
            reset()
            return null
        }
        if (payload == memoPayload) return memoSubscription
        val parsed = (HubSubscriptionParser.parse(payload) as? HubParseOutcome.Parsed)?.subscription
        memoPayload = payload
        memoSubscription = parsed
        memoByInternal = parsed?.channels?.associateBy { HubChannelIdentity.internalId(it.channelId) }.orEmpty()
        return parsed
    }

    fun serverChannelIdForInternal(internalChannelId: String): String? =
        channelForInternal(internalChannelId)?.channelId

    @Synchronized
    fun channelForInternal(internalChannelId: String): HubChannel? {
        subscription()
        return memoByInternal[internalChannelId]
    }

    /** 某频道的可播放线路（按服务端 score 降序，且只保留本机 caps 覆盖的 route）。 */
    fun plansForInternal(internalChannelId: String, caps: List<String> = HubCaps.declared): List<HubRoutePlan> {
        val channel = channelForInternal(internalChannelId) ?: return emptyList()
        return HubRouteSelector.plans(channel, caps)
    }
}
