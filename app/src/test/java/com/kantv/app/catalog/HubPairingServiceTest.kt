package com.kantv.app.catalog

import com.kantv.app.data.ImportSummary
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class HubPairingServiceTest {
    private val prefs = FakeSharedPreferences()
    private val config = HubConfig(prefs, pairingTestBox(), "http://bundled.lan", "")
    private val store = HubSubscriptionStore()
    private val registry = HubRouteRegistry(store)
    private val aliases = ChannelAliasCache()
    private val applied = mutableListOf<Long>()
    private var removedIds = emptySet<String>()
    private var afterPublish: () -> Unit = {}
    private val sink = object : HubCatalogSink {
        override suspend fun applyHubSubscription(
            subscription: HubSubscription,
            startedAtMs: Long,
            publish: () -> Unit,
        ): CatalogImportResult {
            publish()
            afterPublish()
            applied += subscription.seq
            return CatalogImportResult.Imported(ImportSummary(1, 0, emptySet()), 1, 1, removedIds)
        }
    }

    private fun payload(seq: Long, schema: Int = 2) =
        """{"hub_schema":$schema,"seq":$seq,"channels":[{"channel_id":"ch$seq","display":"Demo"}]}"""

    private fun response(seq: Long, schema: Int = 2) =
        HubHttpResponse(200, contentType = "application/json", body = payload(seq, schema).toByteArray())

    private val requests = mutableListOf<String>()
    private var fetch: () -> HubHttpResponse = { response(1) }

    private fun client(endpoint: String) = HubSubscriptionClient(
        endpoint, HubClientIdentity(app = "test", device = "test"),
        transport = object : HubHttpTransport {
            override fun get(uri: String, ifNoneMatch: String?): HubHttpResponse {
                requests += uri
                assertNull(ifNoneMatch)
                return fetch()
            }
        },
    )

    private val service = HubPairingService(config, store, registry, aliases, ::client, sink)

    @Test fun failedVerificationNeverChangesConfigurationCatalogOrCache() = runBlocking {
        val token = "x".repeat(32)
        config.saveUserConfiguration("http://old.lan", HubTokenUpdate.Set(token))
        store.recordSuccess(payload(7), "old", 7, 42, applied = true)
        val previous = store.state()
        val saved = prefs.all
        val keep = HubTokenUpdate.KeepExisting
        assertEquals(
            HubPairingResult.InvalidEndpoint(HubEndpointError.CLEARTEXT_PUBLIC_HOST),
            service.connectAndSync("http://example.com", keep),
        )
        assertEquals(HubPairingResult.InvalidToken, service.connectAndSync("tv", HubTokenUpdate.Set("bad")))
        assertTrue(requests.isEmpty())
        suspend fun attempt() = service.connectAndSync("box.lan", keep)
        fetch = { HubHttpResponse(404) }
        assertEquals(HubPairingResult.NotHub, attempt())
        fetch = { HubHttpResponse(304) }
        assertEquals(HubPairingResult.NotHub, attempt())
        fetch = { HubHttpResponse(200, body = "{}".toByteArray()) }
        assertEquals(HubPairingResult.NotHub, attempt())
        fetch = { response(42, schema = 99) }
        assertEquals(HubPairingResult.SchemaUnsupported(99), attempt())
        fetch = { throw SocketTimeoutException() }
        assertEquals(HubPairingResult.Timeout, attempt())
        fetch = { throw ConnectException() }
        assertEquals(HubPairingResult.Unreachable, attempt())
        assertEquals(saved, prefs.all)
        assertEquals(previous, store.state())
        assertTrue(applied.isEmpty())
        assertTrue(requests.none { token in it })
    }

    @Test fun switchingEndpointUsesVerifiedResponseOnceAndResetsOldRouteAndValidators() = runBlocking {
        store.recordSuccess(payload(7), "old", 7, 42, applied = true, signedParamsFingerprint = "old")
        assertEquals(7L, registry.subscription()?.seq)
        val result = service.connectAndSync("box.lan:8420/live.m3u", HubTokenUpdate.Set("t".repeat(32)))
        assertEquals(HubPairingResult.Connected(endpointChanged = true, hasStoredToken = true), result)
        assertEquals("http://box.lan:8420", config.read().endpoint)
        assertTrue(requests.single().startsWith("http://box.lan:8420/api/hub/v1/subscription?"))
        assertFalse(requests.single().contains("t".repeat(32)))
        assertEquals(listOf(1L), applied)
        assertEquals(1L, registry.subscription()?.seq)
        assertNull(registry.channelForInternal(HubChannelIdentity.internalId("ch7")))
        assertEquals("ch1", aliases.current().channelIdForIdentity("Demo"))
        assertNull(store.state().etag)
        assertNull(store.state().signedParamsFingerprint)
        val generation = store.generation
        fetch = { response(2) }
        assertEquals(HubPairingResult.Connected(false, true),
            service.connectAndSync("box.lan:8420", HubTokenUpdate.KeepExisting))
        assertEquals(generation, store.generation)
        assertEquals(2L, registry.subscription()?.seq)
    }

    @Test fun failedSwitchRestoresConfigurationRoutesAndAliasesWithoutAnOrphanedAttempt() = runBlocking {
        service.connectAndSync("old.lan", HubTokenUpdate.Set("t".repeat(32)))
        val oldConfig = prefs.all
        val oldState = store.state()
        val oldAliases = aliases.current()
        val worker = store.mutate { store.recordAttempt(42L) }
        fetch = { response(2) }
        afterPublish = {
            assertEquals("http://new.lan", config.read().endpoint)
            assertEquals(2L, registry.subscription()?.seq)
            assertEquals("ch2", aliases.current().channelIdForIdentity("Demo"))
            throw java.io.IOException("Room commit failed")
        }
        val failure = runCatching { service.connectAndSync("new.lan", HubTokenUpdate.Clear) }.exceptionOrNull()
        assertTrue(failure is java.io.IOException)
        assertEquals(oldConfig, prefs.all)
        assertEquals(1L, registry.subscription()?.seq)
        assertEquals(oldAliases, aliases.current())
        assertNull(store.complete(worker) { "stale" })
        assertEquals(oldState, store.state())
    }

    @Test fun successfulPairingRejectsAnOlderResponseFromTheSameAddress() = runBlocking {
        val worker = store.mutate { store.recordAttempt(Long.MAX_VALUE) }
        service.connectAndSync("bundled.lan", HubTokenUpdate.KeepExisting)
        assertNull(store.complete(worker) { "stale" })
        assertEquals(1L, registry.subscription()?.seq)
    }

    @Test fun onlyEndpointSwitchReturnsDeletedChannelsForViewingStateCleanup() = runBlocking {
        val prefs = FakeSharedPreferences().apply { edit().putBoolean("datastore_migrated", true).apply() }
        val viewing = AppPreferences({ prefs }, { error("already migrated") })
        config.saveUserConfiguration("http://old.lan", HubTokenUpdate.KeepExisting)
        viewing.saveLastChannelId("old")
        for (id in listOf("old", "shared")) {
            viewing.recordRecentChannel(id)
            viewing.setFavoriteChannel(id, true)
        }
        removedIds = setOf("old")
        val switched = service.connectAndSync("new.lan", HubTokenUpdate.KeepExisting) as HubPairingResult.Connected
        assertEquals(setOf("old"), switched.removedIds)
        viewing.removeChannels(switched.removedIds)
        assertNull(viewing.lastChannelId())
        assertEquals(listOf("shared"), viewing.recentChannelIds())
        assertEquals(listOf("shared"), viewing.favoriteChannelIds())
        val same = service.connectAndSync("new.lan", HubTokenUpdate.KeepExisting) as HubPairingResult.Connected
        assertTrue(same.removedIds.isEmpty())
    }

    @Test fun disconnectRemovesOnlyHubOwnersAndOrphanedViewingState() = runBlocking {
        service.connectAndSync("tv", HubTokenUpdate.Set("t".repeat(32)))
        assertEquals(1L, registry.subscription()?.seq)
        val hub = CatalogSource("https://example.invalid/a", emptyMap(), false, setOf("hub-subscription"))
        val m3u = hub.copy(url = "https://example.invalid/b", owners = setOf("m3u"))
        val shared = hub.copy(owners = hub.owners + "local-import")
        val legacy = hub.copy(legacyUnowned = true)
        fun row(id: String, vararg sources: CatalogSource) = ChannelEntity(
            id, 0, null, id, null, null, CatalogSourceCodec.encode(sources.toList()),
        )
        var rows = listOf(row("hub", hub), row("mixed", hub, m3u), row("shared", shared), row("legacy", legacy), row("user", m3u))
        val viewingPrefs = FakeSharedPreferences().apply { edit().putBoolean("datastore_migrated", true).apply() }
        val viewing = AppPreferences({ viewingPrefs }, { error("already migrated") })
        viewing.saveLastChannel(rows.first())
        for (id in listOf("hub", "mixed")) {
            viewing.recordRecentChannel(id)
            viewing.setFavoriteChannel(id, true)
        }
        val removed = service.disconnect(
            removeSources = {
                val changes = CatalogSnapshot(rows, { it }, { it }).withoutHubSubscription()
                rows = changes.saved.values.toList()
                changes.removedIds.toSet()
            },
            removeChannels = viewing::removeChannels,
        )
        assertEquals(setOf("hub"), removed)
        assertEquals(listOf("mixed", "shared", "legacy", "user"), rows.map { it.id })
        val sources = rows.map { CatalogSourceCodec.decode(it.encryptedRequest).single() }
        assertEquals(listOf(m3u, hub.copy(owners = setOf("local-import")), legacy.copy(owners = emptySet()), m3u), sources)
        assertNull(viewing.lastChannelId())
        assertEquals(listOf("mixed"), viewing.recentChannelIds())
        assertEquals(listOf("mixed"), viewing.favoriteChannelIds())
        assertNull(registry.subscription())
        assertTrue(aliases.current().isEmpty)
        assertEquals(HubSubscriptionState(), store.state())
        assertEquals(HubConfigSource.NONE, config.read().source)
        assertFalse(config.read().hasStoredToken)
    }

    @Test fun lateWorkerResponseCannotRestoreDisconnectedHub() = runBlocking {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        fetch = {
            entered.countDown()
            check(finish.await(5, TimeUnit.SECONDS))
            response(3)
        }
        val coordinator = HubSubscriptionCoordinator(store, client(config.read().endpoint), sink)
        val job = async(kotlinx.coroutines.Dispatchers.IO) { coordinator.forceSync() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            service.disconnect({ emptySet() }, {})
        } finally {
            finish.countDown()
        }
        assertEquals(HubRefreshOutcome.Skipped("STALE"), job.await())
        assertEquals(HubSubscriptionState(), store.state())
        assertTrue(applied.isEmpty())
    }
}
