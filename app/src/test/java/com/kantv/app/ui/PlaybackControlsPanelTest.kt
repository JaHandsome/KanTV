package com.kantv.app.ui

import com.kantv.app.playback.PlaybackDiagnostics
import com.kantv.app.playback.PlaybackRequest
import com.kantv.app.playback.PlaybackTrackInfo
import com.kantv.app.playback.PlaybackTrackKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackControlsPanelTest {
    private val empty = PlaybackDiagnostics().run {
        beginSource(1, "internal-id", 2, 3)
        requireNotNull(currentSnapshot())
    }
    private val audio = PlaybackTrackInfo(
        PlaybackTrackKind.AUDIO, "aac", "audio/mp4a-latm", "zh",
        channelCount = 2, sampleRate = 48000, selected = true,
    )

    private val routes = listOf(PlaybackRequest("internal-id", "one"), PlaybackRequest("internal-id", "two"))

    @Test fun singleCandidateAndUnselectableTracksLeaveOnlyFavorite() {
        val tracks = listOf(
            audio,
            audio.copy(selectionId = "a"),
            audio.copy(selectionId = "a"),
            audio.copy(selectionId = "b", supported = false),
            audio.copy(kind = PlaybackTrackKind.SUBTITLE),
            audio.copy(kind = PlaybackTrackKind.SUBTITLE, selectionId = "c", supported = false),
        )
        // The native session advertises three sources, but only the repository's candidates count.
        assertEquals(3, empty.sourceCount)
        assertTrue(switchChoices(routes.take(1), "one", empty.copy(tracks = tracks)).isEmpty())
        assertTrue(switchChoices(emptyList(), null, null).isEmpty())
        assertEquals("☆ 收藏", favoriteToggleLabel(false))
        assertEquals("★ 已收藏", favoriteToggleLabel(true))
    }

    @Test fun nativeChoicesRetainSessionSelectionAndOnlyExposeSupportedIds() {
        val tracks = listOf(
            audio.copy(selectionId = "a"),
            audio.copy(selectionId = "b", selected = false),
            audio.copy(selectionId = "bad", supported = false),
            audio.copy(kind = PlaybackTrackKind.SUBTITLE, selectionId = "s"),
        )
        val choices = switchChoices(routes, "two", empty.copy(tracks = tracks))
        assertEquals(listOf(SwitchTab.ROUTES, SwitchTab.AUDIO, SwitchTab.SUBTITLES), choices.keys.toList())
        val audioChoices = choices.getValue(SwitchTab.AUDIO).map { it as SwitchChoice.Track }
        assertEquals(listOf("a", "b"), audioChoices.map { it.id })
        assertTrue(audioChoices.first().label.startsWith("✓ 音轨 1"))
        assertTrue(audioChoices.all { it.sessionId == empty.sessionId && it.kind == PlaybackTrackKind.AUDIO })
        val subs = choices.getValue(SwitchTab.SUBTITLES).map { it as SwitchChoice.Track }
        assertEquals(listOf(null, "s"), subs.map { it.id })
        assertEquals("关闭字幕", subs.first().label)
        assertTrue(subs.last().label.startsWith("✓ 字幕 1"))
    }

    @Test fun twoSupportedAudioChoicesAloneAreSufficient() {
        val tracks = listOf(audio.copy(selectionId = "a"), audio.copy(selectionId = "b", selected = false))
        val choices = switchChoices(routes.take(1), "one", empty.copy(tracks = tracks))
        assertEquals(listOf(SwitchTab.AUDIO), choices.keys.toList())
        assertEquals(2, choices.values.single().size)
    }

    @Test fun justOneSupportedSubtitleGivesOffAndOnWithoutOtherCategories() {
        val subtitle = audio.copy(kind = PlaybackTrackKind.SUBTITLE, selectionId = "s", selected = false)
        val choices = switchChoices(emptyList(), null, empty.copy(tracks = listOf(subtitle)))
        assertEquals(listOf(SwitchTab.SUBTITLES), choices.keys.toList())
        assertEquals("✓ 关闭字幕", choices.values.single().first().label)
        assertEquals(2, choices.values.single().size)
    }

    @Test fun bothHostsUseTheSameStableManualSelectionEvenAfterRoutesChange() {
        val web = switchChoices(routes, "two", null)
        val native = switchChoices(routes, "two", empty)
        assertEquals(web, native)
        assertEquals(listOf(SwitchTab.ROUTES), web.keys.toList())
        val choice = web.getValue(SwitchTab.ROUTES).last() as SwitchChoice.Route
        assertEquals("✓ 自定义线路 2", choice.label)
        assertEquals(routes.last(), choice.target.resolveIn(routes.reversed()))
        assertNull(choice.target.resolveIn(routes.take(1)))
        assertFalse(choice.label.contains("two"))
    }

    @Test fun multiRouteChannelPrefersRoutesOverPreRenderedAudioWhenRoutesFinishLoading() {
        val tracks = listOf(audio.copy(selectionId = "a"), audio.copy(selectionId = "b", selected = false))
        val sections = switchChoices(routes, "two", empty.copy(tracks = tracks))
        assertEquals(
            SwitchTab.ROUTES,
            selectControlTab(sections, currentTab = SwitchTab.AUDIO, favoriteFocused = false, preferRoutes = true),
        )
        assertEquals(
            SwitchTab.AUDIO,
            selectControlTab(sections, currentTab = SwitchTab.AUDIO, favoriteFocused = false, preferRoutes = false),
        )
        assertEquals(
            SwitchTab.ROUTES,
            selectControlTab(sections, currentTab = SwitchTab.AUDIO, favoriteFocused = true, preferRoutes = false),
        )
    }

    @Test fun sourceLabelsKeepActualCandidateIndexOnBackupRoute() {
        val hubCandidate2 = com.kantv.app.playback.PlaybackRequest(
            channelId = "c1",
            uri = "https://example.invalid/backup.m3u8",
            routeSourceKind = com.kantv.app.playback.RouteSourceKind.HUB,
            mediaLabel = "1080p · 50fps",
        )
        val hubCandidate3 = com.kantv.app.playback.PlaybackRequest(
            channelId = "c1",
            uri = "https://example.invalid/backup3.m3u8",
            routeSourceKind = com.kantv.app.playback.RouteSourceKind.HUB,
            mediaLabel = null,
        )
        val customCandidate2 = com.kantv.app.playback.PlaybackRequest(
            channelId = "c1",
            uri = "https://example.invalid/custom2.m3u8",
        )
        val official = com.kantv.app.playback.PlaybackRequest(
            channelId = "c1",
            uri = "https://www.gdtv.cn/tvChannelDetail/43",
        )

        val label2 = ChannelSourceLabels.activeLabelForRequest(hubCandidate2, sourceIndex = 2, sourceCount = 3)
        val label3 = ChannelSourceLabels.activeLabelForRequest(hubCandidate3, sourceIndex = 3, sourceCount = 3)
        val custom2 = ChannelSourceLabels.activeLabelForRequest(customCandidate2, sourceIndex = 2, sourceCount = 3)
        val officialLabel = ChannelSourceLabels.activeLabelForRequest(official, sourceIndex = 2, sourceCount = 3)

        assertEquals("线路 2 / 3 · 1080p · 50fps", label2)
        assertEquals("线路 3 / 3", label3)
        assertEquals("自定义线路 2 / 3", custom2)
        assertEquals("广东荔枝网", officialLabel)
    }
}
