package com.kantv.app.playback

import android.net.FixtureUri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.upstream.ParsingLoadable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal const val TEST_TS = "https://example.invalid/live/one.ts"

@OptIn(UnstableApi::class)
internal fun tsSegment(
    url: String = TEST_TS,
    durationUs: Long = 5_000_000,
    key: String? = null,
    init: HlsMediaPlaylist.Segment? = null,
    length: Long = -1,
    gap: Boolean = false,
) = HlsMediaPlaylist.Segment(
    url, init, "", durationUs, 0, 0, null, key, null, 0, length, gap, emptyList(),
)

@OptIn(UnstableApi::class)
internal fun livePlaylist(
    segments: List<HlsMediaPlaylist.Segment> = listOf(tsSegment()),
    base: String = "https://example.invalid/live/list.m3u8",
    type: Int = HlsMediaPlaylist.PLAYLIST_TYPE_UNKNOWN,
    ended: Boolean = false,
    tags: List<String> = emptyList(),
    partTarget: Long = C.TIME_UNSET,
) = HlsMediaPlaylist(
    type, base, tags, C.TIME_UNSET, false, 0, false, 0, 0, 3, 5_000_000, partTarget,
    true, ended, false, null, segments, emptyList(),
    HlsMediaPlaylist.ServerControl(C.TIME_UNSET, false, C.TIME_UNSET, C.TIME_UNSET, false),
    emptyMap(), emptyList(), null,
)

@OptIn(UnstableApi::class)
class HlsSegmentRegistryTest {
    private val registry = HlsSegmentRegistry()

    @Test fun clearLiveSegmentsMayUseImageOrExtensionlessPathsButNotKnownOtherFormats() {
        val allowed = listOf("one.ts", "two.jpg?q=1", "three.PNG?file=.mp4", "folder.name/four", "five?q=.m4s")
        val denied = listOf(
            "m4s", "MP4", "m4a", "m4v", "cmfv", "cmfa", "cmf", "aac", "mp3", "vtt", "webvtt", "m3u8",
            "flv", "mpd",
        ).map { "clip.$it?file=.ts#part" }
        registry.update(livePlaylist((allowed + denied).map { tsSegment(it) }))
        for (path in allowed) assertEquals(path, 5_000L, registry.durationMs("https://example.invalid/live/$path"))
        for (path in denied) assertNull(path, registry.durationMs("https://example.invalid/live/$path"))
        registry.update(livePlaylist(listOf(tsSegment("two.jpg?q=1", key = "key"), tsSegment("four", gap = true))))
        assertNull(registry.durationMs("https://example.invalid/live/two.jpg?q=1"))
        assertNull(registry.durationMs("https://example.invalid/live/four"))
    }

    @Test fun initialAndRefreshParsersReturnTheDelegateResultAndReplaceStaleEntries() {
        val initial = livePlaylist(listOf(tsSegment("one.ts")))
        val refresh = livePlaylist(listOf(tsSegment("../two.TS?q=1", durationUs = 4_999_999)))
        val delegate = object : HlsPlaylistParserFactory {
            override fun createPlaylistParser() = ParsingLoadable.Parser<HlsPlaylist> { _, _ -> initial }
            override fun createPlaylistParser(
                multivariantPlaylist: HlsMultivariantPlaylist,
                previousMediaPlaylist: HlsMediaPlaylist?,
            ): ParsingLoadable.Parser<HlsPlaylist> {
                assertSame(initial, previousMediaPlaylist)
                return ParsingLoadable.Parser { _, _ -> refresh }
            }
        }
        val factory = RegisteringHlsParserFactory(registry, delegate)
        val uri = FixtureUri.of("https://example.invalid/live/list.m3u8")
        assertSame(initial, factory.createPlaylistParser().parse(uri, "".byteInputStream()))
        assertEquals(5_000L, registry.durationMs(TEST_TS))
        val parser = factory.createPlaylistParser(HlsMultivariantPlaylist.EMPTY, initial)
        assertSame(refresh, parser.parse(uri, "".byteInputStream()))
        assertNull(registry.durationMs(TEST_TS))
        assertEquals(4_999L, registry.durationMs("https://example.invalid/two.TS?q=1"))
        registry.close()
        registry.update(initial)
        assertNull(registry.durationMs(TEST_TS))
        assertNull(registry.durationMs("https://example.invalid/two.TS?q=1"))
    }

    @Test fun onlyWholeClearLiveTransportStreamSegmentsAreEligible() {
        for (unsafe in listOf(
            livePlaylist(type = HlsMediaPlaylist.PLAYLIST_TYPE_VOD),
            livePlaylist(type = HlsMediaPlaylist.PLAYLIST_TYPE_EVENT),
            livePlaylist(ended = true),
            livePlaylist(partTarget = 1_000_000),
            livePlaylist(tags = listOf("#EXT-X-PRELOAD-HINT:TYPE=PART")),
            livePlaylist(tags = listOf("#EXT-X-PART:DURATION=0.5")),
            livePlaylist(tags = listOf("#EXT-X-KEY:METHOD=SAMPLE-AES")),
            livePlaylist(listOf(tsSegment(key = "key"))),
            livePlaylist(listOf(tsSegment(length = 123))),
            livePlaylist(listOf(tsSegment(init = tsSegment("init.ts")))),
            livePlaylist(listOf(tsSegment(durationUs = 0))),
            livePlaylist(listOf(tsSegment(gap = true))),
            livePlaylist(listOf(tsSegment(), tsSegment(gap = true))),
        )) {
            registry.update(livePlaylist())
            registry.update(unsafe)
            assertNull(registry.durationMs(TEST_TS))
        }
        registry.update(livePlaylist(), sessionKeys = true)
        assertNull(registry.durationMs(TEST_TS))
        registry.update(livePlaylist(listOf(tsSegment(init = tsSegment("init.ts")), tsSegment("a.mp4?v=b.ts"))))
        assertTrue(registry.isInitialization("https://example.invalid/live/init.ts"))
        assertNull(registry.durationMs("https://example.invalid/live/a.mp4?v=b.ts"))
    }

    @Test fun boundedIndependentRenditionWindows() {
        registry.update(livePlaylist((0..64).map { tsSegment("$it.ts") }))
        assertNull(registry.durationMs("https://example.invalid/live/0.ts"))
        assertEquals(5_000L, registry.durationMs("https://example.invalid/live/64.ts"))
        repeat(8) { registry.update(livePlaylist(base = "https://example.invalid/$it.m3u8")) }
        assertNull(registry.durationMs("https://example.invalid/live/64.ts"))
        assertEquals(5_000L, registry.durationMs(TEST_TS))
    }
}
