package com.kantv.app.catalog

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 仅在升级检查和本地目录准备均成功后放行前台同步。重试期间列表仍可显示。 */
internal class CatalogStartup {
    private val ready = CompletableDeferred<Unit>()
    val prepared: Boolean get() = ready.isCompleted

    suspend fun awaitPreparation() = ready.await()

    suspend fun prepareUntilReady(prepare: suspend () -> Boolean, onFirstRetry: () -> Unit) {
        var attempt = 0
        while (!prepare()) {
            if (attempt == 0) onFirstRetry()
            delay(minOf(30_000L, 2_000L shl attempt.coerceAtMost(4)))
            attempt++
        }
        ready.complete(Unit)
    }
}

interface CatalogBootstrapStore {
    var retiredOfficialScrubRevision: String?
    var pendingRemovedChannelIds: Set<String>
    var bundledChecked: Boolean
    var dedupedRevision: String?
        get() = null
        set(_) {}
}

data class CatalogBootstrapResult(
    val scrubbed: Boolean,
    val checkedBundled: Boolean,
    val ranDedupe: Boolean = false,
) {
    val reusedLocal: Boolean get() = !scrubbed && !checkedBundled && !ranDedupe
}

/** No network work. Persist completion only after the associated database operation succeeds. */
class CatalogBootstrapper(
    private val store: CatalogBootstrapStore,
    private val upgradeGuard: AppUpgradeGuard? = null,
) {
    suspend fun prepare(
        revision: String,
        hasChannels: suspend () -> Boolean,
        scrub: suspend (beforeDelete: (Set<String>) -> Unit) -> ScrubResult,
        removeViewingState: suspend (Set<String>) -> Unit,
        ensureBundled: suspend () -> Unit,
        onPreparing: suspend (firstInstall: Boolean) -> Unit = {},
        ensureDeduped: (suspend () -> Unit)? = null,
    ): CatalogBootstrapResult = mutex.withLock {
        val scrubNeeded = store.retiredOfficialScrubRevision != RetiredOfficialWebCleanup.REVISION
        if (scrubNeeded) {
            // Room and SharedPreferences cannot commit atomically. Keep the IDs across a crash
            // between the Room commit and pruning viewing state, and replay before marking done.
            val pending = store.pendingRemovedChannelIds
            val result = scrub { ids -> store.pendingRemovedChannelIds = pending + ids }
            val removed = pending + result.removedChannelIds
            if (removed.isNotEmpty()) {
                removeViewingState(removed)
                store.pendingRemovedChannelIds = emptySet()
            }
            store.retiredOfficialScrubRevision = RetiredOfficialWebCleanup.REVISION
        }
        upgradeGuard?.run()
        val existing = hasChannels()
        val bundledNeeded = !existing || !store.bundledChecked
        if (bundledNeeded) {
            onPreparing(!existing && !store.bundledChecked)
            ensureBundled()
            store.bundledChecked = true
        }
        val dedupeNeeded = existing && ensureDeduped != null && store.dedupedRevision != revision
        if (dedupeNeeded) {
            ensureDeduped!!()
            store.dedupedRevision = revision
        }
        CatalogBootstrapResult(scrubNeeded, bundledNeeded, dedupeNeeded)
    }

    /**
     * Standalone steady-state guard for startup dedupe: runs [dedupe] at most once per [revision]
     * when the catalog already has channels, skipping redundant full-table decrypts on subsequent starts.
     */
    suspend fun ensureDedupedIfNeeded(
        revision: String,
        hasChannels: suspend () -> Boolean,
        dedupe: suspend () -> Unit,
    ): Boolean = mutex.withLock {
        if (store.dedupedRevision == revision || !hasChannels()) return@withLock false
        dedupe()
        store.dedupedRevision = revision
        true
    }

    private companion object { val mutex = Mutex() }
}

class SharedPreferencesBootstrapStore internal constructor(
    private val prefs: SharedPreferences,
) : CatalogBootstrapStore {
    constructor(context: Context) : this(context.getSharedPreferences("catalog_bootstrap", Context.MODE_PRIVATE))

    override var retiredOfficialScrubRevision: String?
        get() = prefs.getString("retired_official_scrub_revision", null)
        set(value) {
            val editor = prefs.edit().putString("retired_official_scrub_revision", value)
            // The old installer marked identity-policy-3 complete with the page catalogue hash.
            // Keep that work valid so this upgrade cannot merge surviving rows a second time.
            val previous = prefs.getString("official_revision", null)
            if (previous != null && dedupedRevision == previous) {
                editor.putString("deduped_revision", "identity-policy-3")
            }
            check(editor.remove("official_revision").commit())
        }
    override var pendingRemovedChannelIds: Set<String>
        get() = prefs.getStringSet("pending_removed_channel_ids", emptySet()).orEmpty()
        set(value) { check(prefs.edit().putStringSet("pending_removed_channel_ids", value).commit()) }
    override var bundledChecked: Boolean
        get() = prefs.getBoolean("bundled_checked", false)
        set(value) { check(prefs.edit().putBoolean("bundled_checked", value).commit()) }
    override var dedupedRevision: String?
        get() = prefs.getString("deduped_revision", null)
        set(value) { check(prefs.edit().putString("deduped_revision", value).commit()) }
}
