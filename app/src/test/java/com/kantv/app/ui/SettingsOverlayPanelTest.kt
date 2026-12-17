package com.kantv.app.ui

import com.kantv.app.catalog.HubConfigSource
import com.kantv.app.catalog.HubEndpointError
import com.kantv.app.catalog.HubPairingResult
import com.kantv.app.catalog.HubRefreshOutcome
import com.kantv.app.catalog.HubSubscriptionStatus
import com.kantv.app.catalog.PlaylistRefreshSummary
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

    @Test fun advancedSettingsDoNotOfferDiagnosticReports() {
        val source = java.io.File("src/main/java/com/kantv/app/ui/SettingsOverlayPanel.kt").readText()
        assertFalse(source.contains("诊断状态"))
        assertFalse(source.contains("DiagnosticSettingsActivity"))
    }

    @Test fun topLevelSettingsIncludesFamilyService() {
        assertEquals(listOf("频道列表", "家庭服务", "软件更新", "高级管理"), settingsTopLevelItems())
        assertEquals("频道列表 · 共 88 台", channelListButtonLabel(88))
        assertEquals("频道列表", channelListButtonLabel(0))
    }

    @Test fun familyServiceEntryShowsConnectionStateWithoutJargon() {
        assertEquals("家庭服务 · 已连接", familyServiceButtonLabel(true))
        assertEquals("家庭服务 · 未连接", familyServiceButtonLabel(false))
        assertEquals("已连接", familyServiceStatusLabel(HubConfigSource.USER))
        assertEquals("应用内置", familyServiceStatusLabel(HubConfigSource.BUNDLED))
        assertEquals("未连接", familyServiceStatusLabel(HubConfigSource.NONE))
        assertEquals("●", familyServiceStatusDot(HubConfigSource.USER))
        assertEquals("○", familyServiceStatusDot(HubConfigSource.NONE))
    }

    @Test fun familyServiceStatusLineShowsAddressAndFeedbackState() {
        assertEquals(
            "hub.local:8420 · 播放反馈已开启",
            familyServiceDetailText(HubConfigSource.USER, "hub.local:8420", hasToken = true),
        )
        assertEquals(
            "192.168.1.10:8420 · 播放反馈未开启",
            familyServiceDetailText(HubConfigSource.BUNDLED, "192.168.1.10:8420", hasToken = false),
        )
        assertEquals(
            "尚未填写服务地址",
            familyServiceDetailText(HubConfigSource.NONE, "  ", hasToken = false),
        )
        listOf(
            familyServiceButtonLabel(true),
            familyServiceButtonLabel(false),
            familyServiceDetailText(HubConfigSource.USER, "hub.local:8420", true),
            familyServiceDetailText(HubConfigSource.NONE, "", false),
            HUB_ADDRESS_HINT,
            settingsTopLevelItems().joinToString(" "),
        ).forEach { text ->
            forbiddenPrimaryJargon.forEach { jargon ->
                assertFalse("family service copy leaked '$jargon': $text", text.contains(jargon))
            }
        }
    }

    @Test fun connectedEmptyServiceExplainsWhyThereAreNoChannels() {
        val connected = HubPairingResult.Connected(endpointChanged = true, hasStoredToken = false)
        val empty = hubPairingResultText(connected, hasChannels = false)
        assertEquals("家庭服务已连接，当前暂无可播频道", empty)
        forbiddenPrimaryJargon.forEach { assertFalse(empty.contains(it)) }
        assertEquals("家庭服务已连接，频道已同步", hubPairingResultText(connected, hasChannels = true))
    }

    @Test fun pairingExplainsCleartextAndDistinguishesNetworkAndProtocolFailures() {
        val endpointError = HubPairingResult.InvalidEndpoint(HubEndpointError.CLEARTEXT_PUBLIC_HOST)
        assertTrue(hubPairingResultText(endpointError).contains("HTTPS"))
        assertTrue(hubPairingResultText(HubPairingResult.InvalidToken).contains("32"))
        assertTrue(hubPairingResultText(HubPairingResult.Timeout).contains("超时"))
        assertTrue(hubPairingResultText(HubPairingResult.Unreachable).contains("网络"))
        assertTrue(hubPairingResultText(HubPairingResult.NotHub).contains("订阅"))
        assertTrue(hubPairingResultText(HubPairingResult.SchemaUnsupported(3)).contains("更新应用"))
    }

    @Test fun softwareUpdateBadgeReflectsAvailableVersion() {
        assertEquals("软件更新 · 新版本 0.3.0", softwareUpdateButtonLabel("0.3.0"))
        assertEquals("软件更新", softwareUpdateButtonLabel(null))
        assertEquals("软件更新", softwareUpdateButtonLabel("  "))
        assertEquals("安装新版本 0.3.0", softwareUpdateActionLabel("0.3.0"))
        assertEquals("检查并安装更新", softwareUpdateActionLabel(null))
    }

    @Test fun channelListRefreshWorksEvenWhenCustomSubscriptionsEmpty() {
        val noCustom = PlaylistRefreshSummary()
        val customOk = PlaylistRefreshSummary(total = 2, succeeded = 2, failed = 0)
        val texts = listOf(
            channelListRefreshResultText(HubRefreshOutcome.Applied(12L, 90, 200), customRefresh = noCustom, channelCount = 90),
            channelListRefreshResultText(HubRefreshOutcome.Unchanged, customRefresh = noCustom, channelCount = 90),
            channelListRefreshResultText(HubRefreshOutcome.Failed(HubSubscriptionStatus.NETWORK_TIMEOUT), customRefresh = noCustom, channelCount = 90),
            channelListRefreshResultText(HubRefreshOutcome.SchemaUnsupported(3), customRefresh = noCustom, channelCount = 90),
            channelListRefreshResultText(null, customRefresh = noCustom, channelCount = 42),
            channelListRefreshResultText(null, customRefresh = customOk, channelCount = 55),
        )
        assertTrue(texts[0].contains("已更新") && texts[0].contains("90"))
        assertTrue(texts[1].contains("已是最新"))
        assertTrue(texts[2].contains("暂时无法连接") && texts[2].contains("保留"))
        assertTrue(texts[3].contains("软件更新"))
        assertTrue(texts[4].contains("内置频道列表"))
        assertTrue(texts[5].contains("已刷新") && texts[5].contains("2 个成功"))
        texts.forEach { text ->
            forbiddenPrimaryJargon.forEach { jargon ->
                assertFalse("refresh result leaked '$jargon': $text", text.contains(jargon))
            }
        }
    }

    @Test fun channelListRefreshReportsActualCustomSubscriptionFailuresAndPartialUpdates() {
        val customOk = PlaylistRefreshSummary(total = 2, succeeded = 2, failed = 0)
        val customPartial = PlaylistRefreshSummary(total = 3, succeeded = 2, failed = 1)
        val customFailed = PlaylistRefreshSummary(total = 2, succeeded = 0, failed = 2)

        // Offline non-Hub: must report failure, NEVER falsely claim "已刷新"
        val offlineCustomOnly = channelListRefreshResultText(null, customFailed, channelCount = 40)
        assertTrue(offlineCustomOnly.contains("失败") && offlineCustomOnly.contains("2 个") && offlineCustomOnly.contains("保留"))
        assertFalse(offlineCustomOnly.contains("已刷新"))

        // Partial non-Hub failure: report exact succeeded/failed counts
        val partialCustomOnly = channelListRefreshResultText(null, customPartial, channelCount = 45)
        assertTrue(partialCustomOnly.contains("部分") && partialCustomOnly.contains("2 个成功") && partialCustomOnly.contains("1 个失败"))

        // Hub 304 (Unchanged) + custom failed: must NOT misreport custom list success
        val hub304CustomFailed = channelListRefreshResultText(HubRefreshOutcome.Unchanged, customFailed, channelCount = 90)
        assertTrue(hub304CustomFailed.contains("已是最新") && hub304CustomFailed.contains("失败"))
        assertFalse(hub304CustomFailed.contains("已刷新自定义列表"))

        // Hub 304 (Unchanged) + custom succeeded
        val hub304CustomOk = channelListRefreshResultText(HubRefreshOutcome.Unchanged, customOk, channelCount = 90)
        assertTrue(hub304CustomOk.contains("已是最新") && hub304CustomOk.contains("已刷新自定义列表"))

        // Hub Applied + custom partial failure
        val hubAppliedCustomPartial = channelListRefreshResultText(HubRefreshOutcome.Applied(5L, 90, 200), customPartial, channelCount = 90)
        assertTrue(hubAppliedCustomPartial.contains("已更新") && hubAppliedCustomPartial.contains("2 个成功") && hubAppliedCustomPartial.contains("1 个失败"))

        // Hub Failed + custom succeeded vs both failed
        val hubFailedCustomOk = channelListRefreshResultText(HubRefreshOutcome.Failed(HubSubscriptionStatus.NETWORK_IO), customOk, channelCount = 50)
        assertTrue(hubFailedCustomOk.contains("暂时无法连接") && hubFailedCustomOk.contains("已刷新"))
        val bothFailed = channelListRefreshResultText(HubRefreshOutcome.Failed(HubSubscriptionStatus.NETWORK_IO), customFailed, channelCount = 50)
        assertTrue(bothFailed.contains("均未更新") && bothFailed.contains("保留"))

        listOf(
            offlineCustomOnly,
            partialCustomOnly,
            hub304CustomFailed,
            hub304CustomOk,
            hubAppliedCustomPartial,
            hubFailedCustomOk,
            bothFailed,
        ).forEach { text ->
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
        assertEquals("当前共 80 台 · 使用内置频道列表", nonHub)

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
