package com.kantv.app

import android.content.Intent
import com.kantv.app.catalog.AppPreferences
import com.kantv.app.catalog.ChannelEntity
import com.kantv.app.catalog.FakeSharedPreferences
import com.kantv.app.playback.OfficialWebChannelCatalog
import com.kantv.app.playback.SupportedWebLivePage
import com.kantv.app.ui.ChannelBrowsePanel
import com.kantv.app.ui.PlaybackUxPolicy
import com.kantv.app.ui.buildBrowseGroupEntries
import com.kantv.app.ui.resolveBrowseGroupChannels
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GeckoMirrorLiveActivityTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test fun loginRestartForwardsResultInTheSameTaskAndPreservesOtherFlags() {
        val other = Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_SINGLE_TOP
        val flags = normalPresentationRestartFlags(other or Intent.FLAG_ACTIVITY_NEW_TASK)
        assertEquals(other or Intent.FLAG_ACTIVITY_FORWARD_RESULT, flags)
        assertEquals(flags, normalPresentationRestartFlags(flags))
        assertEquals(Intent.FLAG_ACTIVITY_FORWARD_RESULT, normalPresentationRestartFlags(0))
    }

    @Test fun geckoFallbackStrictlyRefusesSelfChannelIdAndEquivalentIdentity() {
        val cctv1Page = requireNotNull(SupportedWebLivePage.from("https://www.yangshipin.cn/tv/home#kantv-cctv1"))
        val storedCctv1Id = OfficialWebChannelCatalog.installedPages
            .first { it.tvgId == cctv1Page.tvgId }
            .let { com.kantv.app.data.StableChannelId.create(it.tvgId, null, "") }

        assertFalse(canFallbackToPreviousChannel(null, "ch-a", cctv1Page.tvgId, cctv1Page))
        assertFalse(canFallbackToPreviousChannel("  ", "ch-a", cctv1Page.tvgId, cctv1Page))
        // Exact channel ID match
        assertFalse(canFallbackToPreviousChannel("ch-a", "ch-a", cctv1Page.tvgId, cctv1Page))
        // Same tvgId
        assertFalse(canFallbackToPreviousChannel(cctv1Page.tvgId, "ch-a", cctv1Page.tvgId, cctv1Page))
        // Stored official channel ID mapping to the same official page
        assertFalse(canFallbackToPreviousChannel(storedCctv1Id, "hub:cctv1", cctv1Page.tvgId, cctv1Page))
        // Same knownKey (e.g. "CCTV-1")
        assertFalse(canFallbackToPreviousChannel("CCTV-1", "hub:cctv1", cctv1Page.tvgId, cctv1Page))
        // Distinct channel is allowed
        assertTrue(canFallbackToPreviousChannel("hub:cctv2", "hub:cctv1", cctv1Page.tvgId, cctv1Page))
    }

    @Test fun geckoActionsAndControlsExposeSharedFavoriteToggleAndBrowsePreferences() = runTest {
        assertEquals(listOf("看这个频道", "加入收藏", "查看节目单", "切换线路"), geckoChannelActionLabels(isFavorite = false))
        assertEquals(listOf("看这个频道", "取消收藏", "查看节目单", "切换线路"), geckoChannelActionLabels(isFavorite = true))
        assertEquals(listOf("加入收藏", "重新连接", "频道与节目表", "设置", "继续看电视"), geckoControlsActionLabels(hasChannelId = true, isFavorite = false))
        assertEquals(listOf("取消收藏", "重新连接", "频道与节目表", "设置", "继续看电视"), geckoControlsActionLabels(hasChannelId = true, isFavorite = true))
        assertEquals(listOf("重新连接", "频道与节目表", "设置", "继续看电视"), geckoControlsActionLabels(hasChannelId = false, isFavorite = false))

        val fakePrefs = FakeSharedPreferences()
        val prefs = AppPreferences(
            preferences = { fakePrefs },
            legacyFile = { temporaryFolder.root.resolve("missing.pb") },
        )
        val cctv1 = ChannelEntity("official:cctv1", 0, "CCTV1", "CCTV-1 综合", "央视", null, "", "cctv-1")
        val cctv2 = ChannelEntity("hub:cctv2", 1, "CCTV2", "CCTV-2 财经", "央视", null, "", "cctv-2")

        // Recording only on playback success saves BOTH full identity (migrates across IDs) AND recents
        val recents = PlaybackUxPolicy.persistSuccessfulChannelPlayback(prefs, cctv1)
        assertEquals(listOf("official:cctv1"), recents)
        val migratedCctv1 = cctv1.copy(id = "hub:cctv1")
        assertEquals(migratedCctv1, prefs.resolveLastChannel(listOf(migratedCctv1, cctv2)))

        // Shared favorites and recents drive browse groups identically in Gecko host
        val favorites = prefs.setFavoriteChannel(cctv2.id, true)
        val groups = buildBrowseGroupEntries(listOf(cctv1, cctv2), prefs.recentChannelIds(), favorites)
        assertEquals(ChannelBrowsePanel.GROUP_RECENTS, groups[0].title)
        assertEquals(ChannelBrowsePanel.GROUP_FAVORITES, groups[1].title)
        assertEquals(
            listOf(cctv2.id),
            resolveBrowseGroupChannels(listOf(cctv1, cctv2), ChannelBrowsePanel.GROUP_FAVORITES, prefs.recentChannelIds(), favorites).map { it.id },
        )
    }
}
