package com.kantv.app.ui

import com.kantv.app.playback.ContainerInfoSource
import com.kantv.app.playback.KernelSelectionReason
import com.kantv.app.playback.PlaybackDiagnostics
import com.kantv.app.playback.PlaybackKernel
import com.kantv.app.playback.PlaybackTrackInfo
import com.kantv.app.playback.PlaybackTrackKind
import com.kantv.app.playback.StreamDeliveryReason
import com.kantv.app.playback.StreamDeliveryStrategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test fun trackDetailsKeepTheirOrderAndOmitUnknownValues() {
        val video = PlaybackTrackInfo(
            PlaybackTrackKind.VIDEO, "avc", "video/avc", " ",
            width = 1920, height = 1080, frameRate = 25f, supported = false,
        )
        assertEquals("视频：video/avc · 编码 avc · 1920×1080 · ${"%.2f".format(25f)}fps · 设备声明不支持", formatTrack(video))
        assertEquals("音频：audio/mp4a-latm · 编码 aac · 2声道 · 48000Hz · zh · 当前使用", formatTrack(audio))
        assertEquals("字幕：已识别", formatTrack(PlaybackTrackInfo(PlaybackTrackKind.SUBTITLE, null, null, null)))
    }

    @Test fun snapshotBeforeDetectionShowsWaitingLabelsAndNoInternalId() {
        val text = formatDiagnosticSnapshot("测试频道", empty)
        assertTrue(text.startsWith("频道：测试频道\n播放源：2/3\n当前内核：尚未选择\n选择原因：等待识别"))
        assertTrue(text.contains("容器：尚未识别\n视频解码路径：尚未选择\n首次出画：尚未出画"))
        assertTrue(text.endsWith("最近错误码：无\n轨道：\n  尚未读取到轨道"))
        assertFalse(text.contains(empty.channelId))
    }

    @Test fun snapshotFormatsPlaybackAndTrackFacts() {
        val snapshot = empty.copy(
            kernel = PlaybackKernel.MEDIA3,
            kernelReason = KernelSelectionReason.DEFAULT,
            streamDeliveryStrategy = StreamDeliveryStrategy.DIRECT,
            streamDeliveryReason = StreamDeliveryReason.DEFAULT,
            containerInfoSource = ContainerInfoSource.PLAYER_DETECTED,
            containerMimeType = "video/mp2t",
            firstFrameMs = 205,
            tracks = listOf(audio),
        )
        val text = formatDiagnosticSnapshot("测试频道", snapshot)
        assertTrue(text.contains("当前内核：Media3\n选择原因：新源默认尝试\n取流策略：直接读取"))
        assertTrue(text.contains("容器（播放器识别）：video/mp2t\n视频解码路径：等待 Media3 解码器初始化\n首次出画：205 毫秒"))
        assertTrue(text.endsWith("轨道：\n  ${formatTrack(audio)}"))
    }

    @Test fun releasePlaybackInfoShowsThreePlainViewerLinesWithoutDiagnosticJargon() {
        val video = PlaybackTrackInfo(
            PlaybackTrackKind.VIDEO, "avc", "video/avc", null,
            width = 1920, height = 1080, frameRate = 50f, selected = true,
        )
        val snapshot = empty.copy(
            kernel = PlaybackKernel.MEDIA3,
            tracks = listOf(video, audio),
        )
        val releaseInfo = formatPlaybackInfoText(
            channelName = "CCTV-1 综合",
            snapshot = snapshot,
            diagnosticDetail = false,
            activeSourceLabel = "✓ 线路 1 · 1080p",
        )
        val lines = releaseInfo.lines()
        assertEquals(3, lines.size)
        assertEquals("画质：1080p · 50fps", lines[0])
        assertTrue(lines[1].startsWith("声音："))
        assertEquals("线路：线路 1 · 1080p", lines[2])
        for (jargon in listOf("Media3", "AudioSink", "channelConfig", "tunneling", "offload", "TS", "AudioTrack")) {
            assertFalse("release info leaked jargon: $jargon", releaseInfo.contains(jargon))
        }

        val debugInfo = formatPlaybackInfoText("CCTV-1 综合", snapshot, diagnosticDetail = true)
        assertTrue(debugInfo.contains("AudioSink"))
    }

    @Test fun controlsSummaryAndFavoriteToggleLabelsAreConsistentAndPlain() {
        assertEquals("收藏", favoriteToggleLabel(false))
        assertEquals("已收藏", favoriteToggleLabel(true))
        assertEquals("CCTV-1 · 中文", controlsSummaryText("CCTV-1", "中文"))
        assertEquals("CCTV-1 · 正在识别音轨", controlsSummaryText("CCTV-1", null))
        assertFalse(controlsSummaryText("CCTV-1", "中文").contains("媒体播放"))
    }

    @Test fun releasePlaybackInfoReflectsActualCandidateIndexWhenOnBackupRoute() {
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

        val info = formatPlaybackInfoText(
            channelName = "CCTV-1",
            snapshot = empty,
            diagnosticDetail = false,
            activeSourceLabel = label2,
        )
        assertTrue(info.endsWith("线路：线路 2 / 3 · 1080p · 50fps"))
    }
}
