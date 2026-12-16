package com.kantv.app.catalog

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class CatalogBootstrapperTest {
    private class Store : CatalogBootstrapStore {
        override var retiredOfficialScrubRevision: String? = null
        override var pendingRemovedChannelIds = emptySet<String>()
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
                    bootstrap.prepare("rev", { false }, { ScrubResult(emptySet()) }, {}, {})
                    true
                }
            },
            onFirstRetry = { assertFalse(startup.prepared) },
        )
        assertTrue(startup.prepared)
        assertEquals(2 to null, heartbeat.await())
    }

    @Test fun alreadyScrubbedCatalogSkipsDecryptEvenWhenDedupeRevisionChanges() = runTest {
        // Previous app versions completed the web cleanup but retained empty Hub channels.
        val store = Store().apply { retiredOfficialScrubRevision = "1" }
        var scrubs = 0
        var bundled = 0
        var dedupes = 0
        suspend fun run(revision: String) = CatalogBootstrapper(store).prepare(
            revision = revision,
            hasChannels = { true },
            scrub = { scrubs++; ScrubResult(emptySet()) },
            removeViewingState = { error("nothing was deleted") },
            ensureBundled = { bundled++ },
            ensureDeduped = { dedupes++ },
        )
        assertTrue(run("first").scrubbed)
        assertTrue(run("first").reusedLocal)
        val upgraded = run("second")
        assertFalse(upgraded.scrubbed)
        assertTrue(upgraded.ranDedupe)
        assertTrue(run("second").reusedLocal)
        assertEquals(1, scrubs)
        assertEquals(1, bundled)
        assertEquals(2, dedupes)
        assertEquals("second", store.dedupedRevision)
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

    @Test fun revisionTwoHidesEmptyHubRowWithoutPruningItsViewingState() = runTest {
        val store = Store().apply { retiredOfficialScrubRevision = "1" }
        val prefs = FakeSharedPreferences().apply { edit().putBoolean("datastore_migrated", true).apply() }
        val viewing = AppPreferences({ prefs }, { error("already migrated") })
        val jade = ChannelEntity(
            HubChannelIdentity.internalId("jade"), 1, "jade", "翡翠台", null, null, "[]", "hub:jade",
        )
        val retired = jade.copy(id = "retired", identityKey = null)
        var rows = listOf(jade, retired)
        for (row in rows) {
            viewing.setFavoriteChannel(row.id, true)
            viewing.recordRecentChannel(row.id)
        }
        viewing.saveLastChannel(jade)
        CatalogBootstrapper(store).prepare(
            revision = "identity-policy-3",
            hasChannels = { rows.isNotEmpty() },
            scrub = { beforeDelete ->
                RetiredOfficialWebCleanup.scrub(CatalogSnapshot(rows, { it }, { it }), beforeDelete) { changes ->
                    assertEquals(setOf(jade.id, retired.id), changes.removedIds.toSet())
                    assertEquals(setOf(retired.id), store.pendingRemovedChannelIds)
                    rows = changes.saved.values.toList()
                }
            },
            removeViewingState = viewing::removeChannels,
            ensureBundled = {},
        )
        assertEquals("2", store.retiredOfficialScrubRevision)
        assertTrue(rows.isEmpty())
        assertTrue(store.pendingRemovedChannelIds.isEmpty())
        assertEquals(listOf(jade.id), viewing.favoriteChannelIds())
        assertEquals(listOf(jade.id), viewing.recentChannelIds())
        assertEquals(jade.id, viewing.lastChannelId())
    }

    @Test fun upgradeCleansMixedAndEmptyRowsAndOnlyTheirDeletedViewingState() = runTest {
        val bootstrap = FakeSharedPreferences().apply {
            edit().putString("official_revision", "previous-page-hash")
                .putString("deduped_revision", "previous-page-hash")
                .putBoolean("bundled_checked", true)
                .apply()
        }
        val store = SharedPreferencesBootstrapStore(bootstrap)
        val prefs = FakeSharedPreferences().apply { edit().putBoolean("datastore_migrated", true).apply() }
        val viewing = AppPreferences({ prefs }, { error("already migrated") })
        val user = CatalogSource("https://example.invalid/a", mapOf("X-Test" to "test"), false, setOf("local-import"))
        val hub = CatalogSource("https://example.invalid/b", emptyMap(), false, setOf("hub-subscription"))
        val flagged = CatalogSource("https://example.invalid/page", emptyMap(), true)
        val page = CatalogSource("https://www.gdtv.cn/tvChannelDetail/43", emptyMap(), false)
        fun row(id: String, position: Int, vararg sources: CatalogSource) = ChannelEntity(
            id, position, "CCTV1", "CCTV-1", "Group", "logo", CatalogSourceCodec.encode(sources.toList()), "cctv-1",
        )
        val mixed = row("mixed", 7, user, flagged, page, hub)
        val deleted = row("deleted", 4, flagged)
        val native = row("untouched", 10, hub)
        var rows = listOf(deleted, mixed, row("unmarked", 8, page), row("empty", 9), native)
        rows.forEach {
            viewing.recordRecentChannel(it.id)
            viewing.setFavoriteChannel(it.id, true)
        }
        viewing.saveLastChannel(deleted)
        var reads = 0
        suspend fun prepare() = CatalogBootstrapper(store).prepare(
            revision = "identity-policy-3",
            hasChannels = { rows.isNotEmpty() },
            scrub = { beforeDelete ->
                val snapshot = CatalogSnapshot(rows, { reads++; it }, { it })
                RetiredOfficialWebCleanup.scrub(snapshot, beforeDelete) { changes ->
                    assertEquals(setOf("unmarked", "empty", "deleted"), changes.removedIds.toSet())
                    assertEquals(listOf("mixed"), changes.changed.map { it.id })
                    rows = changes.saved.values.toList()
                }
            },
            removeViewingState = viewing::removeChannels,
            ensureBundled = { error("already checked") },
            ensureDeduped = { error("identities must not merge") },
        )
        assertTrue(prepare().scrubbed)
        assertFalse(bootstrap.contains("official_revision"))
        assertEquals("identity-policy-3", store.dedupedRevision)
        assertEquals(listOf(row("mixed", 7, user, hub), native), rows)
        assertSame(native, rows.last())
        assertNull(viewing.lastChannelId())
        assertNull(viewing.resolveLastChannel(rows))
        assertEquals(listOf("mixed", "untouched"), viewing.favoriteChannelIds())
        assertEquals(listOf("untouched", "mixed"), viewing.recentChannelIds())
        viewing.saveLastChannel(mixed)
        viewing.removeChannels(setOf("deleted"))
        assertEquals("mixed", viewing.lastChannelId())
        assertTrue(prepare().reusedLocal)
        assertEquals(5, reads)
        val again = RetiredOfficialWebCleanup.changes(CatalogSnapshot(rows, { it }, { error("unchanged") }))
        assertTrue(again.changed.isEmpty())
        assertTrue(again.removedIds.isEmpty())
    }

    @Test fun interruptedViewingStateCleanupReplaysRemovedIdsAfterDatabaseCommit() = runTest {
        val store = Store()
        var committed = false
        var attempts = 0
        suspend fun prepare() = CatalogBootstrapper(store).prepare(
            revision = "v1",
            hasChannels = { false },
            scrub = { beforeDelete ->
                val ids = if (committed) emptySet() else setOf("removed")
                if (ids.isNotEmpty()) beforeDelete(ids)
                committed = true
                ScrubResult(ids)
            },
            removeViewingState = { ids ->
                assertEquals(setOf("removed"), ids)
                if (++attempts == 1) error("preferences unavailable")
            },
            ensureBundled = {},
        )
        assertTrue(runCatching { prepare() }.isFailure)
        assertNull(store.retiredOfficialScrubRevision)
        assertEquals(setOf("removed"), store.pendingRemovedChannelIds)
        assertFalse(store.bundledChecked)
        assertTrue(prepare().scrubbed)
        assertTrue(store.pendingRemovedChannelIds.isEmpty())
        assertFalse(prepare().scrubbed)
        assertEquals(2, attempts)
    }

    @Test fun failedScrubDoesNotMarkSuccessOrRunLaterSteps() = runTest {
        val store = Store()
        val result = runCatching {
            CatalogBootstrapper(store).prepare("v1", { true }, { error("storage") }, {}, {})
        }
        assertTrue(result.isFailure)
        assertNull(store.retiredOfficialScrubRevision)
        assertFalse(store.bundledChecked)
    }

    @Test fun missingDatabaseStillRechecksBundledPlaylistWithoutRepeatingScrub() = runTest {
        val store = Store().apply {
            retiredOfficialScrubRevision = RetiredOfficialWebCleanup.REVISION
            bundledChecked = true
        }
        var writes = 0
        CatalogBootstrapper(store).prepare("v1", { false }, { error("already scrubbed") }, {}, { writes++ })
        assertEquals(1, writes)
    }
}
