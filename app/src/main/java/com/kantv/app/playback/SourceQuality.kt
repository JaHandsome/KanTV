package com.kantv.app.playback

/**
 * Bounded numeric quality rank derived **only** from trusted hub metadata.
 *
 * This value describes a declared route. Automatic selection preserves server score order.
 * No quality is inferred from a URL, a file name, a MIME type or request headers.
 */
object SourceQuality {
    /** No trusted quality metadata. */
    const val NONE = -1

    private const val MAX_RANK = 8_000

    private val PROGRESSIVE = Regex("^(\\d{3,4})[pi]$")
    private val ULTRA = Regex("^([48])k$")

    fun qualityOf(value: Int): Int = value.coerceIn(NONE, MAX_RANK)

    fun isKnown(value: Int): Boolean = qualityOf(value) != NONE

    /**
     * Parses a hub quality label. `"4k"`/`"8k"` are the trusted UHD labels; a `####p`/`####i`
     * value is used as-is. Anything else is [NONE] rather than a guess.
     */
    fun parse(label: String?): Int {
        val value = label?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return NONE
        ULTRA.matchEntire(value)?.groupValues?.get(1)?.toIntOrNull()?.let { return it * 1_000 }
        val digits = PROGRESSIVE.matchEntire(value)?.groupValues?.get(1)?.toIntOrNull() ?: return NONE
        return digits.takeIf { it in 144..MAX_RANK } ?: NONE
    }
}
