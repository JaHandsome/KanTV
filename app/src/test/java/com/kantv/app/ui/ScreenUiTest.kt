package com.kantv.app.ui

import com.kantv.app.compactStatusText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenUiTest {
    @Test fun channelStripKeepsChineseNamesReadableAndNeverCrowdsThePicture() {
        assertEquals(0, channelPanelWidth(0, 2f))
        assertEquals(0, channelPanelWidth(-1, 2f))
        // 1080p TV：1920px @2x ≈ 260dp，中文台名保持单行完整。
        assertEquals(518, channelPanelWidth(1920, 2f))
        // 4K：3840px @2x 封顶 300dp。
        assertEquals(600, channelPanelWidth(3840, 2f))
        // 窄屏：始终给右侧画面留出 56dp。
        for (width in listOf(480, 640, 960, 1280)) {
            val strip = channelPanelWidth(width, 2f)
            assertTrue(strip in 1..(width - 112))
        }
    }

    @Test fun loadingCapsuleKeepsProgressWithoutInstructionsOrRepeatedCopy() {
        assertEquals("正在打开 CCTV-1", compactStatusText("正在打开 CCTV-1", "正在加载，请稍候"))
        assertEquals("正在缓冲", compactStatusText("正在缓冲", "请稍候"))
        assertEquals("已自动恢复", compactStatusText("已自动恢复", "继续播放"))
        assertEquals("正在自动重试 · 第 2 次尝试", compactStatusText("这个频道还没起来，正在自动重试", "第 2 次尝试 · 已等待 6 秒"))
        assertEquals("网络已断开 · 约 5 秒后自动再试", compactStatusText("网络已断开", "约 5 秒后自动再试 · 按确认可换台"))
    }
}
