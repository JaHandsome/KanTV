package com.kantv.app.catalog

import com.kantv.app.collectChannelUpdates
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppPreferencesTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private val key = "last_successful_channel"

    @Test fun foregroundChannelEmissionReadsMigratedFavoritesAndRecentsBeforeRendering() = runTest {
        val prefs = FakeSharedPreferences()
        val store = AppPreferences({ prefs }, { temporaryFolder.root.resolve("missing") })
        val id = HubChannelIdentity.internalId("east")
        val channel = ChannelEntity(id, 2, "east", "东区台", null, null, "", "hub:east")
        var favorites = store.setFavoriteChannel("local", true)
        var recents = store.recordRecentChannel("local")
        val rendered = mutableListOf<Pair<List<String>, List<String>>>()
        val observer = CatalogPublication.update {
            // Room may invalidate channels while the writer is still migrating preference ids.
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                CatalogPublication.observe(flowOf(listOf(channel))).collectChannelUpdates(
                    refreshRecentsAndFavoritesCache = {
                        recents = store.recentChannelIds()
                        favorites = store.favoriteChannelIds()
                    },
                    render = { rendered.add(favorites to recents) },
                )
            }
            assertTrue(rendered.isEmpty())
            store.replaceHubChannelIds(mapOf("local" to channel))
            job
        }
        observer.join()
        assertEquals(listOf(listOf(id) to listOf(id)), rendered)
    }

    @Test fun readsSingleStringAndIgnoresUnrelatedEntriesInEitherOrder() {
        val channel = entry(key, string("channel-1"))
        assertEquals("channel-1", read(channel))
        assertEquals("channel-1", read(entry("old", string("before")) + channel + entry("other", string("after"))))
        assertNull(read(entry("other", string(key))))
        assertEquals("channel-1", read(field(1, field(2, string("channel-1")) + field(1, key.encodeToByteArray()))))
    }

    @Test fun readsUtf8AndMultiByteVarintLengthsAtEveryLevel() {
        for (id in listOf("凤凰中文臺 📺", "a".repeat(127), "界".repeat(50), "a".repeat(16_384))) {
            assertEquals(id, read(entry(key, string(id))))
        }
    }

    @Test fun skipsAllOtherPreferenceTypesWithoutReadingNestedStringsAsChannels() {
        val otherTypes = listOf(
            byteArrayOf(8, 1), // boolean
            byteArrayOf(21) + ByteArray(4), // float
            byteArrayOf(24, -84, 2), // int
            byteArrayOf(32) + ByteArray(9) { -1 } + byteArrayOf(1), // negative long
            field(6, field(1, "set".encodeToByteArray())),
            byteArrayOf(57) + ByteArray(8), // double
            field(8, string("opaque")),
        )
        for (other in otherTypes) {
            assertNull(read(entry(key, other)))
            assertEquals("ok", read(entry("unrelated", other) + entry(key, string("ok"))))
        }
    }

    @Test fun rejectsTruncationOverflowInvalidUtf8AndInvalidTagsWithoutPartialRecovery() {
        val channel = entry(key, string("中".repeat(60)))
        for (size in channel.indices) assertNull(read(channel.copyOf(size)))
        val broken = listOf(
            byteArrayOf(0), byteArrayOf(11), byteArrayOf(10, -128),
            byteArrayOf(10, -1, -1, -1, -1, 15), ByteArray(10) { -1 },
            entry(key, byteArrayOf(42, 2, 65)), entry(key, byteArrayOf(42, 1, -1)),
            entry(key, byteArrayOf(8, -128)), entry(key, byteArrayOf(21, 0)), entry(key, byteArrayOf(57, 0)),
        )
        for (bytes in broken) {
            assertNull(read(bytes))
            assertNull(read(channel + bytes))
        }
    }

    @Test fun migratesOnceDeletesOldFileAndSharesTheSavedChannelAcrossInstances() = runTest {
        val prefs = FakeSharedPreferences()
        val file = temporaryFolder.newFile("viewing_state.preferences_pb")
        file.writeBytes(entry(key, string("原频道")))
        val first = AppPreferences({ prefs }, { file })
        assertEquals("原频道", first.lastChannelId())
        assertFalse(file.exists())
        assertEquals("原频道", prefs.getString(key, null))
        val second = AppPreferences({ prefs }, { error("migration repeated") })
        second.saveLastChannelId("new")
        assertEquals("new", first.lastChannelId())
        assertEquals("new", second.lastChannelId())
    }

    @Test fun staleFileCannotReplaceExistingPreferenceAndMissingFileIsCheckedOnlyOnce() = runTest {
        val prefs = FakeSharedPreferences()
        val file = temporaryFolder.root.resolve("missing")
        val store = AppPreferences({ prefs }, { file })
        assertNull(store.lastChannelId())
        file.writeBytes(entry(key, string("old")))
        assertNull(store.lastChannelId())
        assertTrue(file.isFile)
        val alreadySaved = FakeSharedPreferences().apply { edit().putString(key, "new").apply() }
        assertEquals("new", AppPreferences({ alreadySaved }, { file }).lastChannelId())
    }

    @Test fun recentChannelsMaintainLruOrderCappedAtTen() = runTest {
        val prefs = FakeSharedPreferences()
        val store = AppPreferences({ prefs }, { temporaryFolder.root.resolve("missing") })
        assertEquals(emptyList<String>(), store.recentChannelIds())

        for (i in 1..12) {
            store.recordRecentChannel("ch-$i")
        }
        assertEquals((12 downTo 3).map { "ch-$it" }, store.recentChannelIds())

        // Re-watching an older channel promotes it to front without duplicates.
        val promoted = store.recordRecentChannel("ch-5")
        assertEquals(10, promoted.size)
        assertEquals("ch-5", promoted.first())
        assertEquals(listOf("ch-5", "ch-12", "ch-11", "ch-10", "ch-9", "ch-8", "ch-7", "ch-6", "ch-4", "ch-3"), promoted)

        // Blank IDs are ignored and persisted state is shared across instances.
        assertEquals(promoted, store.recordRecentChannel("   "))
        val reopened = AppPreferences({ prefs }, { temporaryFolder.root.resolve("missing") })
        assertEquals(promoted, reopened.recentChannelIds())

        reopened.clearRecentChannels()
        assertEquals(emptyList<String>(), store.recentChannelIds())
    }

    @Test fun favoriteChannelsPreserveOrderAndToggleIdempotently() = runTest {
        val prefs = FakeSharedPreferences()
        val store = AppPreferences({ prefs }, { temporaryFolder.root.resolve("missing") })
        assertEquals(emptyList<String>(), store.favoriteChannelIds())
        assertFalse(store.isFavoriteChannel("ch-1"))

        assertTrue(store.toggleFavoriteChannel("ch-1"))
        assertTrue(store.toggleFavoriteChannel("ch-2"))
        assertTrue(store.toggleFavoriteChannel("凤凰中文臺 📺"))
        assertEquals(listOf("ch-1", "ch-2", "凤凰中文臺 📺"), store.favoriteChannelIds())
        assertTrue(store.isFavoriteChannel("ch-2"))

        // Idempotent set does not duplicate.
        assertEquals(listOf("ch-1", "ch-2", "凤凰中文臺 📺"), store.setFavoriteChannel("ch-2", favorite = true))

        // Toggle removes and preserves remaining order.
        assertFalse(store.toggleFavoriteChannel("ch-2"))
        assertFalse(store.isFavoriteChannel("ch-2"))
        assertEquals(listOf("ch-1", "凤凰中文臺 📺"), store.favoriteChannelIds())

        // Corrupt persisted value degrades safely to empty list.
        prefs.edit().putString("favorite_channel_ids", "{broken").apply()
        assertEquals(emptyList<String>(), store.favoriteChannelIds())
    }

    @Test fun hubReplacementsPreserveLastChannelAndListOrderWithoutDuplicateIds() = runTest {
        val prefs = FakeSharedPreferences()
        val store = AppPreferences({ prefs }, { temporaryFolder.root.resolve("missing") })
        val canonical = HubChannelIdentity.internalId("east")
        val channel = ChannelEntity(canonical, 2, "east", "东区台", null, null, "", "hub:east")
        store.saveLastChannelId("one")
        for (id in listOf("one", "another", "two", canonical, "last")) {
            store.recordRecentChannel(id)
            store.toggleFavoriteChannel(id)
        }
        val replacements = mapOf("one" to channel, "two" to channel)
        repeat(2) { store.replaceHubChannelIds(replacements) }
        assertEquals(canonical, store.lastChannelId())
        assertEquals(listOf(canonical, "another", "last"), store.favoriteChannelIds())
        assertEquals(listOf("last", canonical, "another"), store.recentChannelIds())
        val movedAgain = channel.copy(id = "changed")
        assertEquals(movedAgain, store.resolveLastChannel(listOf(movedAgain)))
    }

    @Test fun resolveLastChannelSurvivesPrimaryIdMigrationViaChannelIdentity() = runTest {
        val prefs = FakeSharedPreferences()
        val store = AppPreferences({ prefs }, { temporaryFolder.root.resolve("missing") })
        val officialCctv1 = ChannelEntity(
            id = "official-stable-id-1",
            position = 0,
            tvgId = "official-ysp-cctv1",
            name = "CCTV-1 综合",
            groupTitle = "央视",
            logoUrl = null,
            encryptedRequest = "",
            identityKey = "cctv-1",
        )
        val hubCctv1 = ChannelEntity(
            id = HubChannelIdentity.internalId("CCTV1"),
            position = 0,
            tvgId = "CCTV1",
            name = "CCTV-1 综合",
            groupTitle = "央视",
            logoUrl = null,
            encryptedRequest = "",
            identityKey = HubChannelIdentity.identityKey("CCTV1"),
        )
        val unrelated = ChannelEntity(
            id = "other-id",
            position = 1,
            tvgId = "CCTV2",
            name = "CCTV-2 财经",
            groupTitle = "央视",
            logoUrl = null,
            encryptedRequest = "",
            identityKey = "cctv-2",
        )

        // Saved as official-web channel -> restored when catalog migrates to Hub ID.
        store.saveLastChannel(officialCctv1)
        assertEquals(hubCctv1, store.resolveLastChannel(listOf(unrelated, hubCctv1)))

        // Saved as Hub channel -> restored back to official-web ID if Hub offline.
        store.saveLastChannel(hubCctv1)
        assertEquals(officialCctv1, store.resolveLastChannel(listOf(unrelated, officialCctv1)))

        // Saved custom hub identity -> restored across ID change via shouldMerge.
        val customOld = ChannelEntity("old-custom", 0, null, "特色台", null, null, "", identityKey = "hub:custom-1")
        val customNew = ChannelEntity("new-custom", 0, null, "特色台", null, null, "", identityKey = "hub:custom-1")
        store.saveLastChannel(customOld)
        assertEquals(customNew, store.resolveLastChannel(listOf(unrelated, customNew)))

        // Saving a raw ID clears stale identity so unrelated channels are never falsely matched.
        store.saveLastChannelId("gone-id")
        assertNull(store.resolveLastChannel(listOf(unrelated, customNew)))
    }

    private fun read(bytes: ByteArray) = LegacyDataStorePreferencesReader.read(bytes)
    private fun entry(name: String, value: ByteArray) =
        field(1, field(1, name.encodeToByteArray()) + field(2, value))
    private fun string(value: String) = field(5, value.encodeToByteArray())
    private fun field(number: Int, data: ByteArray) =
        byteArrayOf((number * 8 + 2).toByte()) + length(data.size) + data

    private fun length(size: Int): ByteArray = if (size < 128) byteArrayOf(size.toByte())
        else byteArrayOf((size or 128).toByte()) + length(size ushr 7)
}
