package com.kantv.app.ui

import com.kantv.app.catalog.PlaylistSubscriptionEntity
import org.junit.Assert.assertEquals
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsOverlayPanelTest {
    @Test fun emptyListDistinguishesBundledAndLocalPlaylists() {
        val hint = "\n成功添加新 M3U 网址后，替换默认清单并开启每小时更新。\n导入本地文件只替换内容，不会联网刷新。"
        assertEquals("正在使用内置默认清单，不自动更新。$hint", subscriptionStatusText(emptyList(), "BUNDLED"))
        assertEquals("当前没有在线订阅。$hint", subscriptionStatusText(emptyList(), null))
    }

    @Test fun numberedStatusIncludesOnlyCountsStateAndLocalSuccessTime() {
        val time = 1_700_000_000_000L
        val formatted = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(time))
        val first = PlaylistSubscriptionEntity("id", "private", time, time, "SUCCESS", 7)
        val subscriptions = listOf(
            first,
            first.copy(status = "UPDATING", lastSuccessAtMs = null),
            first.copy(status = "FAILED"),
            first.copy(status = "FAILED", lastSuccessAtMs = 0, channelCount = 0),
        )
        assertEquals(
            "订阅 1 · 7 个频道\n更新成功\n最近成功：$formatted\n\n" +
                "订阅 2 · 7 个频道\n正在更新\n最近成功：尚未成功\n\n" +
                "订阅 3 · 7 个频道\n最近更新未成功，仍使用上次内容\n最近成功：$formatted\n\n" +
                "订阅 4 · 0 个频道\n等待成功更新\n最近成功：尚未成功",
            subscriptionStatusText(subscriptions, "BUNDLED"),
        )
    }
}
