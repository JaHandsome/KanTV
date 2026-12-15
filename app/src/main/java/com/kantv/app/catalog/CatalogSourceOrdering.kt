package com.kantv.app.catalog

import com.kantv.app.playback.PlaybackRequest
import com.kantv.app.playback.SupportedWebLivePage

/** Keep the configured order within each group, with official pages available after native lines. */
object CatalogSourceOrdering {
    fun stable(sources: List<CatalogSource>): List<CatalogSource> = sources.sortedBy { it.official }

    fun nativeFirstOfficialWebFallback(requests: List<PlaybackRequest>): List<PlaybackRequest> {
        val (official, native) = requests.partition { request ->
            val page = SupportedWebLivePage.from(request.uri)
            page?.officialPlayer == true && page.playbackBlockedMessage == null
        }
        return native + official
    }
}
