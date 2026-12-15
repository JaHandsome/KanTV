package com.kantv.app.catalog

import androidx.core.content.edit
import com.kantv.app.data.ImportSummary
import com.kantv.app.playback.PlaybackActivityFlag
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HubSubscriptionStorePendingTest {
    private fun payload(name: String) =
        """{"hub_schema":2,"seq":9,"channels":[{"channel_id":"one","display":"$name"}]}"""

    @Test fun registryNeverPublishesPendingEvenOnFirstFetchOrColdStart() {
        val store = HubSubscriptionStore()
        val registry = HubRouteRegistry(store, emptyList())
        val id = HubChannelIdentity.internalId("one")
        store.recordSuccess(payload("first"), null, 9, 100, applied = false)
        assertNull(registry.subscription())
        assertNull(registry.serverChannelIdForInternal(id))
        store.recordSuccess(payload("first"), "v1", 9, 200, applied = true)
        assertEquals("first", registry.subscription()?.channels?.single()?.display)
        assertEquals("one", registry.serverChannelIdForInternal(id))
        store.recordSuccess(payload("second"), "v2", 9, 300, applied = false)
        assertEquals("first", registry.subscription()?.channels?.single()?.display)
        assertEquals("first", registry.channelForInternal(id)?.display)
        assertEquals("first", HubRouteRegistry(store, emptyList()).subscription()?.channels?.single()?.display)
        store.clear()
        assertNull(registry.channelForInternal(id))
        assertNull(registry.serverChannelIdForInternal(id))
    }

    @get:Rule
    val folder = TemporaryFolder()
    private val prefs = FakeSharedPreferences()
    private val appliedFile get() = File(folder.root, "hub_subscription_payload.json")

    private fun reopen() = HubSubscriptionStore(SharedPreferencesHubSubscriptionPersistence(prefs, appliedFile))

    @Test fun bothTwoFileLayoutsRetainTheAppliedBodyWhenWatermarksDiffer() {
        for (hasMarker in listOf(false, true)) {
            prefs.edit(commit = true) {
                putString("status", HubSubscriptionStatus.SUCCESS)
                putLong("seq", 9L)
                putLong("last_applied_seq", 8L)
                if (hasMarker) putBoolean("has_pending_payload", true)
            }
            appliedFile.writeText(payload("active"))
            val name = if (hasMarker) appliedFile.name + ".pending" else "hub_subscription_pending_payload.json"
            File(folder.root, name).writeText(payload("new"))
            val registry = HubRouteRegistry(reopen(), emptyList())
            assertEquals("active", registry.subscription()?.channels?.single()?.display)
            assertEquals(payload("new"), reopen().state().pendingPayload)
            reopen().recordNotModified(200L)
            assertEquals(payload("active"), reopen().state().appliedPayload)
            assertEquals(payload("new"), reopen().state().pendingPayload)
            reopen().clear()
            assertTrue(folder.root.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun onlyLatestPendingSurvivesRestartAndBecomesVisibleAfterRoomReturns() = runBlocking {
        val store = reopen()
        store.recordSuccess(payload("applied"), null, 9, 100, applied = true)
        store.recordSuccess(payload("middle"), null, 9, 200, applied = false)
        store.recordSuccess(payload("latest"), null, 9, 300, applied = false)
        store.recordNotModified(350)
        store.recordFailure(HubSubscriptionStatus.NETWORK_TIMEOUT, 400)
        val reader = reopen()
        val registry = HubRouteRegistry(reader, emptyList())
        assertEquals(payload("applied"), appliedFile.readText())
        assertEquals(payload("applied"), reader.state().appliedPayload)
        assertEquals(payload("latest"), reader.state().pendingPayload)
        assertTrue(reader.state().hasPendingApply)
        var count = 0
        val coordinator = HubSubscriptionCoordinator(
            store = reader,
            client = HubSubscriptionClient("https://example.invalid", HubClientIdentity(app = "test", device = "test")),
            sink = object : HubCatalogSink {
                override suspend fun applyHubSubscription(
                    subscription: HubSubscription,
                    startedAtMs: Long,
                ): CatalogImportResult {
                    assertEquals("applied", registry.subscription()?.channels?.single()?.display)
                    assertEquals("latest", subscription.channels.single().display)
                    count++
                    return CatalogImportResult.Imported(ImportSummary(1, 0, emptySet()), 1, 0)
                }
            },
        )
        PlaybackActivityFlag.acquire("pending-test")
        try {
            assertNull(coordinator.applyDeferredIfAny(500))
            assertEquals(0, count)
        } finally {
            PlaybackActivityFlag.release("pending-test")
        }
        var checks = 0
        assertNull(coordinator.applyDeferredIfAny(550) { ++checks == 2 })
        assertEquals(0, count)
        assertTrue(coordinator.applyDeferredIfAny(600) is HubRefreshOutcome.Applied)
        assertEquals("latest", registry.subscription()?.channels?.single()?.display)
        assertNull(coordinator.applyDeferredIfAny(700))
        assertEquals(1, count)
        assertNull(reopen().state().pendingPayload)
        assertEquals(payload("latest"), reopen().state().appliedPayload)
        assertEquals(300L, reopen().state().lastSuccessAtMs)
        assertEquals(listOf(appliedFile), folder.root.listFiles()?.toList())
    }

    @Test fun hostRegistriesSeeTheSameScoresAndBadgesAcrossAPendingRefresh() {
        val first = """{"hub_schema":2,"seq":9,"channels":[{"channel_id":"one","routes":[
            {"route":"flv","url":"a","score":50,"media":{"label":"4K"}},
            {"route":"hls-ts","url":"b","score":90,"media":{"label":"1080p","fps":50}}
        ]}]}"""
        val second = first.replace(":50,", ":100,")
        val id = HubChannelIdentity.internalId("one")
        val channel = ChannelEntity(id, 0, null, "one", null, null, "")
        val store = reopen()
        val main = HubRouteRegistry(store, emptyList())
        fun requests(registry: HubRouteRegistry) = buildCatalogPlaybackRequests(
            channel, emptyList(), registry.plansForInternal(id), null,
        )
        store.recordSuccess(first, "v1", 9, 100, applied = true)
        val before = requests(main)
        assertEquals(listOf("1080p · 50fps", "4K"), before.map { it.mediaLabel })
        store.recordSuccess(second, "v2", 9, 200, applied = false)
        val web = HubRouteRegistry(reopen(), emptyList())
        assertEquals(before, requests(web))
        assertEquals(before, requests(main))
        store.recordSuccess(second, "v2", 9, 300, applied = true)
        assertEquals(before.reversed(), requests(web))
        assertEquals(requests(web), requests(main))
    }

    @Test fun legacyFileWithDifferentSeqOrEtagIsQuarantinedUntilApplied() {
        for ((seq, etag) in listOf(8L to "v1", 9L to "v2")) {
            prefs.edit(commit = true) {
                putString("status", HubSubscriptionStatus.SUCCESS)
                putLong("seq", 9L)
                putLong("last_applied_seq", seq)
                putString("etag", "v1")
                putString("last_applied_etag", etag)
            }
            appliedFile.writeText(payload("pending"))
            assertNull(HubRouteRegistry(reopen(), emptyList()).subscription())
            assertEquals(payload("pending"), reopen().state().pendingPayload)
            assertNull(reopen().state().appliedPayload)
            assertFalse(appliedFile.exists())
            reopen().recordNotModified(300L)
            assertNull(HubRouteRegistry(reopen(), emptyList()).subscription())
            assertEquals(payload("pending"), reopen().state().pendingPayload)
            reopen().clear()
            assertTrue(folder.root.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun matchingLegacyWatermarksKeepExistingPayloadAndNewImmediateSuccessSupersedesPending() {
        prefs.edit(commit = true) {
            putString("status", HubSubscriptionStatus.SUCCESS)
            putLong("seq", 9L)
            putLong("last_applied_seq", 9L)
        }
        appliedFile.writeText(payload("first"))
        val store = reopen()
        assertEquals("first", HubRouteRegistry(store, emptyList()).subscription()?.channels?.single()?.display)
        assertFalse(store.state().hasPendingApply)
        store.recordSuccess(payload("pending"), "v2", 9, 200, applied = false)
        store.recordSuccess(payload("new"), "v3", 9, 300, applied = true)
        assertEquals(payload("new"), reopen().state().appliedPayload)
        assertNull(reopen().state().pendingPayload)
        assertEquals(listOf(appliedFile), folder.root.listFiles()?.toList())
        store.recordSuccess(payload("pending"), "v4", 9, 400, applied = false)
        store.clear()
        assertTrue(folder.root.listFiles().orEmpty().isEmpty())
    }
}
