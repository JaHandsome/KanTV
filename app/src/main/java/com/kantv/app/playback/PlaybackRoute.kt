package com.kantv.app.playback

import com.kantv.app.catalog.RetiredOfficialWebCleanup

data class PlaybackRoute(
    val channelId: String,
    val requests: List<PlaybackRequest>,
) {
    init {
        require(requests.isNotEmpty() && requests.all { it.channelId == channelId })
        require(requests.none { RetiredOfficialWebCleanup.matches(it.uri) })
    }
}

data class RouteSession(val sessionId: Long, val route: PlaybackRoute)

class RouteSelectionToken internal constructor(
    internal val selectionGeneration: Long,
    val channelId: String,
)

fun interface PlaybackEngineFactory {
    fun create(): PlaybackEngine
}
