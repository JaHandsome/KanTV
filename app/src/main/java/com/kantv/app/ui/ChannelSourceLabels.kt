package com.kantv.app.ui

import com.kantv.app.playback.PlaybackRequest
import com.kantv.app.playback.RouteSourceKind

internal object ChannelSourceLabels {
    private val badge = Regex("""(?:4K|1080p|720p|SD)(?: · [1-9][0-9]*fps)?""")

    fun labelsForRequests(requests: List<PlaybackRequest>, activeUri: String? = null): List<String> {
        var hub = 0
        var imported = 0
        return requests.map { request ->
            val label = when {
                request.routeSourceKind == RouteSourceKind.HUB -> {
                    val quality = request.mediaLabel?.takeIf(badge::matches)
                    "线路 ${++hub}" + (quality?.let { " · $it" } ?: "")
                }
                else -> "自定义线路 ${++imported}"
            }
            if (request.uri == activeUri) "✓ $label" else label
        }
    }

    /** Formats the currently playing candidate using its real 1-based position across the active lineup. */
    fun activeLabelForRequest(
        request: PlaybackRequest,
        sourceIndex: Int,
        sourceCount: Int,
    ): String {
        val ordinal = sourceIndex.coerceAtLeast(1)
        val position = if (sourceCount > 1) "$ordinal / $sourceCount" else "$ordinal"
        return if (request.routeSourceKind == RouteSourceKind.HUB) {
            val quality = request.mediaLabel?.takeIf(badge::matches)
            "线路 $position" + (quality?.let { " · $it" } ?: "")
        } else {
            "自定义线路 $position"
        }
    }
}
