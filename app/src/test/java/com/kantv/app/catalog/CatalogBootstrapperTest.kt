package com.kantv.app.catalog

import com.kantv.app.playback.OfficialWebChannelCatalog
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class CatalogBootstrapperTest {
    private class Store : CatalogBootstrapStore {
        override var officialRevision: String? = null
        override var bundledChecked = false
        override var dedupedRevision: String? = null
    }

    @Test fun foregroundRefreshWaitsThroughStartupRetryAndUpgradeClear() = runTest {
        val store = HubSubscriptionStore()
        store.recordSuccess("{}", "old", 1, 100, applied = true)
        val versions = object : AppUpgradeStore { override var lastSeenVersionCode = 1 }
        val startup = CatalogStartup()
        val heartbeat = async(start = CoroutineStart.UNDISPATCHED) {
            startup.awaitPreparation()
            versions.lastSeenVersionCode to store.state().etag
        }
        val bootstrap = CatalogBootstrapper(Store(), AppUpgradeGuard(versions, store, {}, 2))
        var attempts = 0
        startup.prepareUntilReady(
            prepare = {
                assertFalse(heartbeat.isCompleted)
                if (++attempts == 1) false else {
                    bootstrap.prepare("rev", { false }, {}, {})
                    true
                }
            },
            onFirstRetry = { assertFalse(startup.prepared) },
        )
        assertTrue(startup.prepared)
        assertEquals(2 to null, heartbeat.await())
    }

    @Test fun secondLaunchDoesNotSeedReadAssetOrRefreshOfficialAgain() = runTest {
        val store = Store()
        var present = false
        var official = 0
        var bundled = 0
        var dedupes = 0
        suspend fun run() = CatalogBootstrapper(store).prepare(
            revision = "same",
            hasChannels = { present },
            ensureOfficial = { official++; present = true },
            ensureBundled = { bundled++ },
            ensureDeduped = { dedupes++ },
        )
        assertFalse(run().reusedLocal)
        assertTrue(run().reusedLocal)
        assertEquals(1, official)
        assertEquals(1, bundled)
        assertEquals(0, dedupes)
        assertEquals("same", store.dedupedRevision)
    }

    @Test fun steadyStateDedupeRunsOnceOnUpgradeAndSkipsSubsequentStarts() = runTest {
        val store = Store().apply {
            officialRevision = "rev-1"
            bundledChecked = true
            dedupedRevision = null
        }
        var dedupes = 0
        val first = CatalogBootstrapper(store).prepare(
            revision = "rev-1",
            hasChannels = { true },
            ensureOfficial = { error("official should not rerun") },
            ensureBundled = { error("bundled should not rerun") },
            ensureDeduped = { dedupes++ },
        )
        assertTrue(first.ranDedupe)
        assertFalse(first.reusedLocal)
        assertEquals(1, dedupes)
        assertEquals("rev-1", store.dedupedRevision)

        val second = CatalogBootstrapper(store).prepare(
            revision = "rev-1",
            hasChannels = { true },
            ensureOfficial = { error("official should not rerun") },
            ensureBundled = { error("bundled should not rerun") },
            ensureDeduped = { dedupes++ },
        )
        assertFalse(second.ranDedupe)
        assertTrue(second.reusedLocal)
        assertEquals(1, dedupes)
    }

    @Test fun standaloneDedupeGuardSkipsUnchangedRevisionAndRetriesAfterFailure() = runTest {
        val store = Store()
        var calls = 0
        var failed = false
        try {
            CatalogBootstrapper(store).ensureDedupedIfNeeded("rev-2", { true }) {
                calls++
                error("db busy")
            }
        } catch (_: IllegalStateException) {
            failed = true
        }
        assertTrue(failed)
        assertNull(store.dedupedRevision)

        assertTrue(CatalogBootstrapper(store).ensureDedupedIfNeeded("rev-2", { true }) { calls++ })
        assertFalse(CatalogBootstrapper(store).ensureDedupedIfNeeded("rev-2", { true }) { calls++ })
        assertEquals(2, calls)
        assertEquals("rev-2", store.dedupedRevision)
    }

    @Test fun changedDirectoryOnlyUpdatesOfficialAndPreservesBundledDecision() = runTest {
        val store = Store().apply { officialRevision = "old"; bundledChecked = true }
        var official = 0
        var bundled = 0
        val result = CatalogBootstrapper(store).prepare("new", { true }, { official++ }, { bundled++ })
        assertEquals(1, official)
        assertEquals(0, bundled)
        assertTrue(result.updatedOfficial)
    }

    @Test fun failedPreparationDoesNotPersistSuccessAndNextLaunchRetries() = runTest {
        val store = Store()
        var threw = false
        try { CatalogBootstrapper(store).prepare("v1", { false }, { error("storage") }, {}) }
        catch (_: IllegalStateException) { threw = true }
        assertTrue(threw)
        assertNull(store.officialRevision)
        assertFalse(store.bundledChecked)
        assertFalse(CatalogBootstrapper(store).prepare("v1", { false }, {}, {}).reusedLocal)
    }

    @Test fun missingDatabaseIsRecoveredEvenWithSavedMarkers() = runTest {
        val store = Store().apply { officialRevision = "v1"; bundledChecked = true }
        var writes = 0
        CatalogBootstrapper(store).prepare("v1", { false }, { writes++ }, { writes++ })
        assertEquals(2, writes)
    }

    @Test fun officialRevisionChangesWhenInstallPolicyChanges() {
        val pages = OfficialWebChannelCatalog.pages
        val current = officialCatalogRevisionDefinition(pages, OfficialWebChannelCatalog::isInstalled)
        val noInstalledPages = officialCatalogRevisionDefinition(pages) { false }

        assertNotEquals(current, noInstalledPages)
    }
}
