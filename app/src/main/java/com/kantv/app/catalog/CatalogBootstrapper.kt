package com.kantv.app.catalog

import android.content.Context
import com.kantv.app.util.Hashing
import com.kantv.app.playback.OfficialWebChannelCatalog
import com.kantv.app.playback.SupportedWebLivePage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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
    var officialRevision: String?
    var bundledChecked: Boolean
    var dedupedRevision: String?
        get() = null
        set(_) {}
}

data class CatalogBootstrapResult(
    val updatedOfficial: Boolean,
    val checkedBundled: Boolean,
    val ranDedupe: Boolean = false,
) {
    val reusedLocal: Boolean get() = !updatedOfficial && !checkedBundled && !ranDedupe
}

/** No network work. Persist completion only after the associated database operation succeeds. */
class CatalogBootstrapper(
    private val store: CatalogBootstrapStore,
    private val upgradeGuard: AppUpgradeGuard? = null,
) {
    suspend fun prepare(
        revision: String,
        hasChannels: suspend () -> Boolean,
        ensureOfficial: suspend () -> Unit,
        ensureBundled: suspend () -> Unit,
        onPreparing: suspend (firstInstall: Boolean) -> Unit = {},
        ensureDeduped: (suspend () -> Unit)? = null,
    ): CatalogBootstrapResult = mutex.withLock {
        upgradeGuard?.run()
        val existing = hasChannels()
        val officialNeeded = !existing || store.officialRevision != revision
        val bundledNeeded = !existing || !store.bundledChecked
        if (officialNeeded || bundledNeeded) onPreparing(!existing)
        if (officialNeeded) {
            ensureOfficial()
            store.officialRevision = revision
            // ensureOfficialWebChannels() already runs the full identity-safe variant dedupe.
            store.dedupedRevision = revision
        }
        if (bundledNeeded) {
            ensureBundled()
            store.bundledChecked = true
        }
        val dedupeNeeded = !officialNeeded && existing && ensureDeduped != null && store.dedupedRevision != revision
        if (dedupeNeeded) {
            ensureDeduped!!()
            store.dedupedRevision = revision
        }
        CatalogBootstrapResult(officialNeeded, bundledNeeded, dedupeNeeded)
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

class SharedPreferencesBootstrapStore(context: Context) : CatalogBootstrapStore {
    private val prefs = context.getSharedPreferences("catalog_bootstrap", Context.MODE_PRIVATE)
    override var officialRevision: String?
        get() = prefs.getString("official_revision", null)
        set(value) { check(prefs.edit().putString("official_revision", value).commit()) }
    override var bundledChecked: Boolean
        get() = prefs.getBoolean("bundled_checked", false)
        set(value) { check(prefs.edit().putBoolean("bundled_checked", value).commit()) }
    override var dedupedRevision: String?
        get() = prefs.getString("deduped_revision", null)
        set(value) { check(prefs.edit().putString("deduped_revision", value).commit()) }
}

object OfficialCatalogRevision {
    // The install decision is part of the revision so a whitelist correction also runs against
    // an existing database instead of being skipped as an unchanged directory.
    val current: String by lazy {
        val definition = officialCatalogRevisionDefinition(
            OfficialWebChannelCatalog.pages,
            OfficialWebChannelCatalog::isInstalled,
        )
        Hashing.sha256Hex(definition.toByteArray(Charsets.UTF_8))
    }
}

internal fun officialCatalogRevisionDefinition(
    pages: List<SupportedWebLivePage>,
    isInstalled: (SupportedWebLivePage) -> Boolean,
): String = "identity-policy-3\n" + pages.joinToString("\n") {
    listOf(it.tvgId, it.name, it.url, it.groupTitle, isInstalled(it).toString()).joinToString("\u001F")
}
