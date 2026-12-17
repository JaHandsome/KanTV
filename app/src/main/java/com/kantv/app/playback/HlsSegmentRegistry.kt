package com.kantv.app.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.upstream.ParsingLoadable
import java.net.URI

private val NON_TS_EXTENSIONS = setOf(
    "m4s", "mp4", "m4a", "m4v", "cmfv", "cmfa", "cmf", "aac", "mp3", "vtt", "webvtt",
    "m3u8", "m3u", "mpd", "flv", "webm", "mkv", "mov", "srt", "ttml",
)

/** Keep separate live windows for variant and audio playlists. A refresh replaces its whole window. */
@OptIn(UnstableApi::class)
internal class HlsSegmentRegistry {
    private class Window(val durations: Map<String, Long>, val initializations: Set<String>)

    private val windows = linkedMapOf<String, Window>()
    private var closed = false

    @Synchronized
    fun update(playlist: HlsMediaPlaylist, sessionKeys: Boolean = false) {
        if (closed) return
        val base = playlist.baseUri ?: return
        windows.remove(base)
        val ordinary = !sessionKeys && playlist.playlistType == HlsMediaPlaylist.PLAYLIST_TYPE_UNKNOWN &&
            !playlist.hasEndTag && playlist.protectionSchemes == null && playlist.lastSeenInitSegment == null &&
            playlist.partTargetDurationUs == C.TIME_UNSET && playlist.trailingParts.isEmpty() &&
            playlist.tags.none { tag ->
                tag.startsWith("#EXT-X-PART") || tag.startsWith("#EXT-X-PRELOAD-HINT") ||
                    tag.startsWith("#EXT-X-I-FRAMES-ONLY") || tag.startsWith("#EXT-X-KEY:") ||
                    tag.startsWith("#EXT-X-MAP:") || tag.startsWith("#EXT-X-BYTERANGE:")
            }
        val durations = mutableMapOf<String, Long>()
        val initializations = mutableSetOf<String>()
        for (segment in playlist.segments.takeLast(64)) {
            segment.initializationSegment?.let { resolve(base, it.url)?.let(initializations::add) }
            val uri = resolve(base, segment.url) ?: continue
            // An ambiguous or unsafe occurrence of the same URI vetoes the entire match.
            val safe = ordinary && segment.initializationSegment == null && segment.parts.isEmpty() &&
                segment.fullSegmentEncryptionKeyUri == null && segment.encryptionIV == null &&
                segment.drmInitData == null && !segment.hasGapTag && segment.byteRangeOffset == 0L &&
                segment.byteRangeLength == C.LENGTH_UNSET.toLong() && segment.durationUs >= 1_000 &&
                // Some live TS endpoints use image suffixes or no extension at all.
                uri.substringBefore('?').substringBefore('#').substringAfterLast('/')
                    .substringAfterLast('.', "").lowercase() !in NON_TS_EXTENSIONS
            durations[uri] = if (safe && uri !in durations) segment.durationUs / 1_000 else 0
        }
        if (windows.size >= 8) windows.remove(windows.keys.first())
        windows[base] = Window(durations, initializations)
    }

    @Synchronized
    fun isInitialization(uri: String): Boolean = windows.values.any { uri in it.initializations }

    @Synchronized
    fun durationMs(uri: String): Long? {
        var duration: Long? = null
        for (window in windows.values) {
            if (uri in window.initializations) return null
            val match = window.durations[uri] ?: continue
            if (match <= 0 || duration != null && duration != match) return null
            duration = match
        }
        return duration
    }

    @Synchronized
    fun close() {
        closed = true
        windows.clear()
    }

    private fun resolve(base: String, reference: String): String? = try {
        URI.create(base).resolve(reference).toString()
    } catch (_: IllegalArgumentException) {
        null
    }
}

@OptIn(UnstableApi::class)
internal class RegisteringHlsParserFactory(
    private val segments: HlsSegmentRegistry,
    private val delegate: HlsPlaylistParserFactory = DefaultHlsPlaylistParserFactory(),
) : HlsPlaylistParserFactory {
    override fun createPlaylistParser() = observe(delegate.createPlaylistParser(), false)

    override fun createPlaylistParser(
        multivariantPlaylist: HlsMultivariantPlaylist,
        previousMediaPlaylist: HlsMediaPlaylist?,
    ) = observe(
        delegate.createPlaylistParser(multivariantPlaylist, previousMediaPlaylist),
        multivariantPlaylist.sessionKeyDrmInitData.isNotEmpty() ||
            multivariantPlaylist.tags.any { it.startsWith("#EXT-X-SESSION-KEY:") },
    )

    private fun observe(parser: ParsingLoadable.Parser<HlsPlaylist>, sessionKeys: Boolean) =
        ParsingLoadable.Parser<HlsPlaylist> { uri, input ->
            parser.parse(uri, input).also { if (it is HlsMediaPlaylist) segments.update(it, sessionKeys) }
        }
}
