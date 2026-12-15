package com.kantv.app.catalog

import com.kantv.app.playback.PlaybackRequest
import com.kantv.app.playback.SupportedWebLivePage

/** Keep the configured order within each group, with official pages available after native lines. */
object CatalogSourceOrdering {
    fun stable(sources: List<CatalogSource>): List<CatalogSource> = sources.sortedBy { it.official }

    internal fun sourceTier(page: SupportedWebLivePage?): Int = when {
        page?.playbackBlockedMessage != null -> 2
        page?.officialPlayer == true -> 1
        else -> 0
    }

    fun nativeFirstOfficialWebFallback(requests: List<PlaybackRequest>): List<PlaybackRequest> {
        val tiers = List(3) { mutableListOf<PlaybackRequest>() }
        for (request in requests) {
            tiers[sourceTier(SupportedWebLivePage.from(request.uri))].add(request)
        }
        return tiers.flatten()
    }
}
