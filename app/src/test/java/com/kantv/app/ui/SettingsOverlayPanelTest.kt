package com.kantv.app.ui

import com.kantv.app.catalog.HubRefreshOutcome
import com.kantv.app.catalog.HubSubscriptionStatus
import com.kantv.app.catalog.PlaylistSubscriptionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsOverlayPanelTest {

    private val forbiddenPrimaryJargon = listOf(
        "M3U",
        "频道枢纽",
        "回流凭据",
        "Home NAS",
        "ABI",
        "AudioSink",
        "每小时",
        "请先在设置中添加 M3U 固定网址",
    )

    @Test fun topLevelSettingsHasThreeFamilyItems() {
        assertEquals(listOf("频道列表", "软件更新", "高级管理"), settingsTopLevelItems())
        assertEquals("频道列表 · 共 88 台", channelListButtonLabel(88))
        assertEquals("频道列表", channelListButtonLabel(0))
    }

    @Test fun softwareUpdateBadgeReflectsAvailableVersion() {
        assertEquals("软件更新 · 新版本 0.3.0", softwareUpdateButtonLabel("0.3.0"))
        assertEquals("软件更新", softwareUpdateButtonLabel(null))
        assertEquals("软件更新", softwareUpdateButtonLabel("  "))
        assertEquals("安装新版本 0.3.0", softwareUpdateActionLabel("0.3.0"))
        assertEquals("检查并安装更新", softwareUpdateActionLabel(null))
    }

    @Test fun channelListRefreshWorksEvenWhenCustomSubscriptionsEmpty() {
        val texts = listOf(
            channelListRefreshResultText(HubRefreshOutcome.Applied(12L, 90, 200), hasCustomSubscriptions = false, channelCount = 90),
            channelListRefreshResultText(HubRefreshOutcome.Unchanged, hasCustomSubscriptions = false, channelCount = 90),
            channelListRefreshResultText(HubRefreshOutcome.Failed(HubSubscriptionStatus.NETWORK_TIMEOUT), hasCustomSubscriptions = false, channelCount = 90),
            channelListRefreshResultText(HubRefreshOutcome.SchemaUnsupported(3), hasCustomSubscriptions = false, channelCount = 90),
            channelListRefreshResultText(null, hasCustomSubscriptions = false, channelCount = 42),
            channelListRefreshResultText(null, hasCustomSubscriptions = true, channelCount = 55),
        )
        assertTrue(texts[0].contains("已更新") && texts[0].contains("90"))
        assertTrue(texts[1].contains("已是最新"))
        assertTrue(texts[2].contains("暂时无法连接") && texts[2].contains("保留"))
        assertTrue(texts[3].contains("软件更新"))
        assertTrue(texts[4].contains("内置频道列表"))
        assertTrue(texts[5].contains("已刷新"))
        texts.forEach { text ->
            forbiddenPrimaryJargon.forEach { jargon ->
                assertFalse("refresh result leaked '$jargon': $text", text.contains(jargon))
            }
        }
    }

    @Test fun hubChannelListStatusShowsAutoSyncAndContainsNoJargon() {
        val time = 1_700_000_000_000L
        val formatted = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(time))
        val synced = channelListStatusText(
            hubConfigured = true,
            hubLastSuccessAtMs = time,
            hubStatus = HubSubscriptionStatus.SUCCESS,
            channelCount = 120,
            subscriptions = emptyList(),
            defaultPlaylistMode = null,
        )
        assertTrue(synced.contains("自动同步已开启"))
        assertTrue(synced.contains("120 台"))
        assertTrue(synced.contains("最近同步：$formatted"))

        val nonHub = channelListStatusText(
            hubConfigured = false,
            hubLastSuccessAtMs = 0L,
            hubStatus = HubSubscriptionStatus.NEVER_FETCHED,
            channelCount = 80,
            subscriptions = emptyList(),
            defaultPlaylistMode = "BUNDLED",
        )
        assertTrue(nonHub.contains("内置频道列表"))
        assertTrue(nonHub.contains("高级管理"))

        listOf(synced, nonHub).forEach { text ->
            forbiddenPrimaryJargon.forEach { jargon ->
                assertFalse("channel list status leaked '$jargon': $text", text.contains(jargon))
            }
        }
    }

    @Test fun emptyListDistinguishesBundledAndLocalPlaylistsWithoutJargon() {
        val bundled = subscriptionStatusText(emptyList(), "BUNDLED")
        val local = subscriptionStatusText(emptyList(), null)
        assertTrue(bundled.contains("内置频道列表"))
        assertTrue(local.contains("没有自定义在线列表"))
        listOf(bundled, local).forEach { text ->
            forbiddenPrimaryJargon.forEach { jargon ->
                assertFalse("subscription status leaked '$jargon': $text", text.contains(jargon))
            }
        }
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
        val text = subscriptionStatusText(subscriptions, "BUNDLED")
        assertEquals(
            "自定义列表 1 · 7 个频道\n更新成功\n最近成功：$formatted\n\n" +
                "自定义列表 2 · 7 个频道\n正在更新\n最近成功：尚未成功\n\n" +
                "自定义列表 3 · 7 个频道\n最近更新未成功，仍使用上次内容\n最近成功：$formatted\n\n" +
                "自定义列表 4 · 0 个频道\n等待成功更新\n最近成功：尚未成功",
            text,
        )
        forbiddenPrimaryJargon.forEach { jargon ->
            assertFalse("numbered status leaked '$jargon': $text", text.contains(jargon))
        }
    }
}
