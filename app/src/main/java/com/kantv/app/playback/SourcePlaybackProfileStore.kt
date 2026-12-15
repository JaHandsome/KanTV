package com.kantv.app.playback

import com.kantv.app.util.Hashing
import java.nio.charset.StandardCharsets

/** The single rendering kernel available to [AdaptivePlaybackEngine]. */
enum class PlaybackKernel {
    MEDIA3,
}

/** Pure source identity. Only the digest is used by playback diagnostics. */
object SourcePlaybackProfileStore {
    /** Length-prefix the URI, type and sorted headers to keep the SHA-256 input unambiguous. */
    fun fingerprint(request: PlaybackRequest): String {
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
        return Hashing.sha256Hex(identity.toByteArray(StandardCharsets.UTF_8))
    }

    /** Diagnostics use the same full digest without exposing the URI or headers. */
    fun sourceHash(request: PlaybackRequest): String = fingerprint(request)

    private fun StringBuilder.appendPart(value: String) {
        append(value.length).append(':').append(value)
    }
}
