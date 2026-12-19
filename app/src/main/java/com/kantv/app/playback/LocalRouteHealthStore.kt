package com.kantv.app.playback

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.kantv.app.util.Hashing
import org.json.JSONObject

data class LocalRouteHealthState(
    val preferredFingerprint: String? = null,
    val failedUntilMs: Map<String, Long> = emptyMap(),
    val updatedAtMs: Long = 0L,
)

object LocalRouteHealthPolicy {
    const val COOLDOWN_MS = 30L * 60 * 1_000
    const val HUB_COOLDOWN_MS = 15L * 60 * 1_000
    private const val MAX_FAILURES = 16

    fun order(
        requests: List<PlaybackRequest>,
        state: LocalRouteHealthState?,
        nowMs: Long,
    ): List<PlaybackRequest> {
        if (requests.size < 2) return requests
        if (state == null) {
            val (hub, local) = requests.partition { it.routeSourceKind == RouteSourceKind.HUB }
            return hub + local
        }
        // Stable within each group. Only M3U can gain preference, and every healthy line
        // precedes cooling lines. If all failed, the earliest expiry wins.
        return requests.map { request ->
            val hub = request.routeSourceKind == RouteSourceKind.HUB
            val key = fingerprint(request)
            val until = state.failedUntilMs[key]
            val rank = when {
                until != null && until > nowMs -> until
                hub -> Long.MIN_VALUE
                key == state.preferredFingerprint -> Long.MIN_VALUE + 1
                else -> nowMs
            }
            request to rank
        }.sortedBy { it.second }.map { it.first }
    }

    /** Length-prefix the URI, type and sorted headers to keep the SHA-256 input unambiguous. */
    internal fun sourceFingerprint(request: PlaybackRequest): String {
        val identity = buildString {
            appendPart(request.uri)
            appendPart(request.mimeType.orEmpty())
            request.requestHeaders.entries
                .sortedWith(compareBy<Map.Entry<String, String>>({ it.key }, { it.value }))
                .forEach { entry ->
                    appendPart(entry.key)
                    appendPart(entry.value)
                }
        }
        return Hashing.sha256Hex(identity.toByteArray(Charsets.UTF_8))
    }

    private fun StringBuilder.appendPart(value: String) {
        append(value.length).append(':').append(value)
    }

    internal fun fingerprint(request: PlaybackRequest): String {
        val key = request.hubUrlKey
        if (request.routeSourceKind != RouteSourceKind.HUB || key.isNullOrBlank()) {
            return sourceFingerprint(request)
        }
        // channelId is the stable internal projection of channel_id. Never hash a rotating
        // signed URL when the server already supplied its identity.
        return Hashing.sha256Hex("hub:${request.channelId}:$key".toByteArray())
    }

    internal fun updated(
        previous: LocalRouteHealthState,
        request: PlaybackRequest,
        stable: Boolean,
        nowMs: Long,
    ): LocalRouteHealthState {
        val hub = request.routeSourceKind == RouteSourceKind.HUB
        val fingerprint = fingerprint(request)
        val failures = previous.failedUntilMs.filterValues { it > nowMs }.toMutableMap()
        failures.remove(fingerprint)
        if (!stable) {
            failures[fingerprint] = nowMs + if (hub) HUB_COOLDOWN_MS else COOLDOWN_MS
            if (failures.size > MAX_FAILURES) failures.remove(failures.minBy { it.value }.key)
        }
        return LocalRouteHealthState(
            preferredFingerprint = if (stable && !hub) fingerprint else previous.preferredFingerprint,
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
        val channel = requests.firstOrNull()?.channelId ?: return requests
        val state = synchronized(this) { states[channel] }
        return LocalRouteHealthPolicy.order(requests, state, clock())
    }

    fun isCoolingDown(request: PlaybackRequest): Boolean {
        val state = synchronized(this) { states[request.channelId] } ?: return false
        val until = state.failedUntilMs[LocalRouteHealthPolicy.fingerprint(request)] ?: return false
        return until > clock()
    }

    fun recordStable(request: PlaybackRequest) = record(request, stable = true)

    fun recordFailure(request: PlaybackRequest) = record(request, stable = false)

    @Synchronized
    private fun record(request: PlaybackRequest, stable: Boolean) {
        val id = request.channelId
        val previous = states[id] ?: LocalRouteHealthState()
        val state = LocalRouteHealthPolicy.updated(
            previous, request, stable, clock(),
        )
        if (stable && request.routeSourceKind == RouteSourceKind.HUB &&
            previous.failedUntilMs == state.failedUntilMs
        ) return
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
