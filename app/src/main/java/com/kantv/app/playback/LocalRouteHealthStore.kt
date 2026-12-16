package com.kantv.app.playback

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONObject

data class LocalRouteHealthState(
    val preferredFingerprint: String? = null,
    val failedUntilMs: Map<String, Long> = emptyMap(),
    val updatedAtMs: Long = 0L,
)

object LocalRouteHealthPolicy {
    const val COOLDOWN_MS = 30L * 60 * 1_000
    private const val MAX_FAILURES = 16

    fun order(
        requests: List<PlaybackRequest>,
        state: LocalRouteHealthState?,
        nowMs: Long,
    ): List<PlaybackRequest> {
        val (hub, local) = requests.partition { it.routeSourceKind == RouteSourceKind.HUB }
        if (state == null || local.size < 2) return hub + local
        // 每条本地线路只计算一次摘要。稳定排序保留同档来源的订阅顺序。
        val ranked = local.map { request ->
            val fingerprint = SourcePlaybackProfileStore.fingerprint(request)
            val until = state.failedUntilMs[fingerprint]
            val rank = when {
                until != null && until > nowMs -> until
                fingerprint == state.preferredFingerprint -> Long.MIN_VALUE
                else -> nowMs
            }
            request to rank
        }
        return hub + ranked.sortedBy { it.second }.map { it.first }
    }

    internal fun updated(
        previous: LocalRouteHealthState,
        fingerprint: String,
        stable: Boolean,
        nowMs: Long,
    ): LocalRouteHealthState {
        val failures = previous.failedUntilMs.filterValues { it > nowMs }.toMutableMap()
        failures.remove(fingerprint)
        if (!stable) {
            failures[fingerprint] = nowMs + COOLDOWN_MS
            if (failures.size > MAX_FAILURES) failures.remove(failures.minBy { it.value }.key)
        }
        return LocalRouteHealthState(
            preferredFingerprint = if (stable) fingerprint else previous.preferredFingerprint,
            failedUntilMs = failures,
            updatedAtMs = nowMs,
        )
    }
}

/** 只在实际播放的稳定或失败边界写入。键是频道 ID，值只含摘要和时间。 */
class LocalRouteHealthStore internal constructor(
    private val prefs: SharedPreferences,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(context.getSharedPreferences("local_route_health", Context.MODE_PRIVATE))

    private val states by lazy {
        prefs.all.mapValuesTo(linkedMapOf()) { (_, raw) -> decode(raw as? String) }
    }

    fun order(requests: List<PlaybackRequest>): List<PlaybackRequest> {
        val local = requests.firstOrNull { it.routeSourceKind != RouteSourceKind.HUB } ?: return requests
        val state = synchronized(this) { states[local.channelId] }
        return LocalRouteHealthPolicy.order(requests, state, clock())
    }

    fun recordStable(request: PlaybackRequest) = record(request, stable = true)

    fun recordFailure(request: PlaybackRequest) = record(request, stable = false)

    @Synchronized
    private fun record(request: PlaybackRequest, stable: Boolean) {
        if (request.routeSourceKind == RouteSourceKind.HUB) return
        val id = request.channelId
        val state = LocalRouteHealthPolicy.updated(
            states.remove(id) ?: LocalRouteHealthState(),
            SourcePlaybackProfileStore.fingerprint(request), stable, clock(),
        )
        states[id] = state
        prefs.edit {
            putString(id, encode(state))
            while (states.size > MAX_CHANNELS) {
                val oldest = states.minBy { it.value.updatedAtMs }.key
                states.remove(oldest)
                remove(oldest)
            }
        }
    }

    private fun encode(state: LocalRouteHealthState): String = JSONObject()
        .put("preferredFingerprint", state.preferredFingerprint)
        .put("failedUntilMs", JSONObject(state.failedUntilMs))
        .put("updatedAtMs", state.updatedAtMs)
        .toString()

    private fun decode(raw: String?): LocalRouteHealthState {
        val json = raw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return LocalRouteHealthState()
        val failures = json.optJSONObject("failedUntilMs") ?: JSONObject()
        return LocalRouteHealthState(
            preferredFingerprint = json.optString("preferredFingerprint").takeIf(DIGEST::matches),
            failedUntilMs = failures.keys().asSequence().filter(DIGEST::matches).associateWith { failures.optLong(it) },
            updatedAtMs = json.optLong("updatedAtMs"),
        )
    }

    private companion object {
        const val MAX_CHANNELS = 200
        val DIGEST = Regex("[a-f0-9]{64}")
    }
}
