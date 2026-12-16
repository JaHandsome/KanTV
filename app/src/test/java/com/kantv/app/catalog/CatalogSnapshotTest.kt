package com.kantv.app.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogSnapshotTest {
    private class CountingBox {
        private val payloads = mutableMapOf<String, String>()
        var encryptions = 0
        var decryptions = 0
        var emptyEncryptions = 0

        fun encrypt(value: String): String {
            if (value == "[]") emptyEncryptions++
            encryptions++
            val handle = "row-${payloads.size}"
            payloads[handle] = value
            return handle
        }

        fun decrypt(handle: String): String {
            decryptions++
            return payloads.getValue(handle)
        }

        fun snapshot(rows: List<ChannelEntity>) = CatalogSnapshot(rows, ::decrypt, ::encrypt)
    }

    private val box = CountingBox()

    private fun source(tag: String, vararg owners: String, official: Boolean = false) =
        CatalogSource("https://fixture.invalid/$tag", emptyMap(), official, owners.toSet())

    private fun row(id: String, position: Int, vararg sources: CatalogSource) = ChannelVariantInput(
        id = id, position = position, name = "Station $id", tvgId = id, groupTitle = null,
        logoUrl = null, sources = sources.toList(),
    )

    private fun seed(vararg rows: ChannelVariantInput): List<ChannelEntity> =
        box.snapshot(emptyList()).changes(rows.toList(), aliases = null, dedupe = false).saved.values.toList()
            .also { box.encryptions = 0 }

    @Test fun eachStoredRowDecryptsOnceAndOnlyFinalChangesEncrypt() {
        val count = 100
        val existing = List(count) { row("$it", it, source("$it", "feed")) }
        val stored = seed(*existing.toTypedArray())
        val snapshot = box.snapshot(stored)
        val cursor = MergeCursor(snapshot.retained(setOf("feed")))
        existing.forEachIndexed { index, input ->
            val tag = if (index % 2 == 0) "replacement-$index" else "$index"
            cursor.merge(input.copy(position = cursor.nextPosition, sources = listOf(source(tag, "feed"))))
        }
        cursor.merge(row("new", cursor.nextPosition, source("new", "feed")))
        val changes = snapshot.changes(cursor.populated(), aliases = null)
        assertEquals(count, box.decryptions)
        assertEquals(count / 2 + 1, box.encryptions)
        assertEquals(box.encryptions, changes.changed.size)
        assertEquals(0, box.emptyEncryptions)
        assertTrue(changes.removedIds.isEmpty())
        assertSame(stored[1], changes.saved["1"])
        assertEquals(2, changes.saved.getValue("2").position)
        assertEquals(count, changes.saved.getValue("new").position)
    }

    @Test fun ownerRemovalAndHubBridgePreservePositionOwnershipAndSourceOrder() {
        val shared = source("shared", "local", "feed")
        val legacy = source("legacy")
        val existing = seed(
            row("local", 2, shared, legacy).copy(name = "CCTV5", identityKey = "cctv-5"),
            row("server", 6, source("stale", "feed")).copy(name = "CCTV-5 体育", identityKey = "hub:sports"),
            row("gone", 9, source("expired", "feed")),
            row("other", 10, source("other", "local")).copy(name = "CCTV5+", identityKey = "cctv-5plus"),
        )
        val snapshot = box.snapshot(existing)
        val cursor = MergeCursor(snapshot.retained(setOf("feed")))
        cursor.merge(
            row("new-id", cursor.nextPosition, source("shared", "hub"), source("new", "hub"))
                .copy(name = "CCTV-5 体育", identityKey = "hub:sports"),
            fromHub = true,
        )
        val changes = snapshot.changes(cursor.populated(), aliases = null)
        assertTrue(changes.mergedVariants)
        assertEquals(setOf("local", "gone"), changes.removedIds.toSet())
        assertEquals(setOf("server", "other"), changes.saved.keys)
        assertEquals(4, box.decryptions)
        assertEquals(1, box.encryptions)
        assertEquals(0, box.emptyEncryptions)
        val kept = changes.changed.single()
        assertEquals(2, kept.position)
        assertEquals("CCTV5", kept.name)
        assertEquals("hub:sports", kept.identityKey)
        assertEquals(
            listOf(source("shared", "hub", "local"), source("new", "hub"), legacy),
            CatalogSourceCodec.decode(box.decrypt(kept.encryptedRequest)),
        )
    }

    @Test fun emptyHubRowsAreDiscardedUnlessAnIndependentSourceSurvives() {
        val user = source("user", "local-import")
        val oldHub = source("removed", "hub-subscription")
        val snapshot = box.snapshot(seed(
            row("removed", 1, oldHub).copy(identityKey = "hub:removed"),
            row("shared", 2, user, oldHub).copy(identityKey = "hub:shared"),
        ))
        val cursor = MergeCursor(snapshot.retained(setOf("hub-subscription")))
        for (id in listOf("missing", "removed", "shared")) {
            cursor.merge(row(id, cursor.nextPosition).copy(identityKey = "hub:$id"), fromHub = true)
        }
        val changes = snapshot.changes(cursor.populated(), aliases = null)
        assertEquals(setOf("shared"), changes.saved.keys)
        assertEquals(listOf("removed"), changes.removedIds)
        val kept = changes.changed.single()
        assertEquals(2, kept.position)
        assertEquals(listOf(user), CatalogSourceCodec.decode(box.decrypt(kept.encryptedRequest)))
        assertEquals(0, box.emptyEncryptions)
    }

    @Test fun aliasDedupeReusesCiphertextWhenOnlyMetadataChanges() {
        val shared = source("one", "feed")
        val rows = seed(
            row("local", 1, shared).copy(name = "Alias"),
            row("server", 3, shared).copy(name = "Long name", identityKey = "hub:station"),
        )
        val aliases = ChannelAliasTable.from(
            aliases = listOf(ChannelAlias("Alias", "station")),
            channels = listOf(ChannelIdentityRecord("station")),
        )
        val snapshot = box.snapshot(rows)
        val changes = snapshot.changes(snapshot.rows, aliases)
        assertEquals(listOf("local"), changes.removedIds)
        val kept = changes.changed.single()
        assertEquals("server", kept.id)
        assertEquals(1, kept.position)
        assertEquals("Alias", kept.name)
        assertEquals(rows.last().encryptedRequest, kept.encryptedRequest)
        assertEquals(2, box.decryptions)
        assertEquals(0, box.encryptions)
    }

    @Test fun existingRequestJsonRoundTripsOwnershipHeadersAndLegacyProtection() {
        val input = """[{"url":"https://fixture.invalid/one","headers":{"X-Fixture":"sample"},"official":false,"owners":["a","b"],"legacyUnowned":true}]"""
        val decoded = CatalogSourceCodec.decode(input)
        assertEquals(setOf("a", "b"), decoded.single().owners)
        assertTrue(decoded.single().legacyUnowned)
        assertEquals(mapOf("X-Fixture" to "sample"), decoded.single().headers)
        val encoded = CatalogSourceCodec.encode(decoded)
        assertEquals(decoded, CatalogSourceCodec.decode(encoded))
        val serialized = org.json.JSONArray(encoded).getJSONObject(0)
        assertEquals("https://fixture.invalid/one", serialized.getString("url"))
        assertEquals("sample", serialized.getJSONObject("headers").getString("X-Fixture"))
        assertFalse(serialized.getBoolean("official"))
        assertTrue(serialized.getBoolean("legacyUnowned"))
        val owners = serialized.getJSONArray("owners")
        assertEquals(listOf("a", "b"), List(owners.length()) { owners.getString(it) })
    }

    @Test fun duplicateBucketUsesEarliestIdentityAndMetadataWithoutEncryptingLosers() {
        val rows = seed(
            row("first", 1, source("one", "a")).copy(identityKey = "service", groupTitle = "early"),
            row("later", 5, source("two", "b")).copy(identityKey = "service"),
        )
        val snapshot = box.snapshot(rows)
        val cursor = MergeCursor(snapshot.retained())
        val id = cursor.merge(row("incoming", 6, source("one", "c")).copy(identityKey = "service"))
        val changes = snapshot.changes(cursor.populated(), aliases = null)
        assertEquals("first", id)
        assertEquals("early", changes.changed.single().groupTitle)
        assertEquals(listOf("later"), changes.removedIds)
        assertEquals(2, box.decryptions)
        assertEquals(1, box.encryptions)
        assertFalse(changes.mergedVariants)
        val encrypted = changes.changed.single().encryptedRequest
        assertEquals(
            listOf(source("one", "a", "c"), source("two", "b")),
            CatalogSourceCodec.decode(box.decrypt(encrypted)),
        )
    }
}
