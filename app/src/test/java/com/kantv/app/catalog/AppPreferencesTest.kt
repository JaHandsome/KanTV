package com.kantv.app.catalog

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

    private fun read(bytes: ByteArray) = LegacyDataStorePreferencesReader.read(bytes)
    private fun entry(name: String, value: ByteArray) =
        field(1, field(1, name.encodeToByteArray()) + field(2, value))
    private fun string(value: String) = field(5, value.encodeToByteArray())
    private fun field(number: Int, data: ByteArray) =
        byteArrayOf((number * 8 + 2).toByte()) + length(data.size) + data

    private fun length(size: Int): ByteArray = if (size < 128) byteArrayOf(size.toByte())
        else byteArrayOf((size or 128).toByte()) + length(size ushr 7)
}
