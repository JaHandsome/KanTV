package com.kantv.app.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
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

    // Include legacy empty rows that the current save path will no longer write.
    private fun seed(vararg rows: ChannelVariantInput): List<ChannelEntity> = rows.map { row ->
        ChannelEntity(
            row.id, row.position, row.tvgId, row.name, row.groupTitle, row.logoUrl,
            box.encrypt(CatalogSourceCodec.encode(row.sources)), row.identityKey,
        )
    }.also { box.encryptions = 0 }

    @Test fun roomSnapshotOnlyContainsPlayableNativeHubRoutes() {
        val payload = """
            {"hub_schema":2,"channels":[{"channel_id":"news","routes":[
              {"route":"dash-clearkey","url":"https://fixture.invalid/missing"},
              {"route":"dash-clearkey","url":"https://fixture.invalid/bad","clearkey":{"k":"ff","kid":"!"}},
              {"route":"dash-clearkey","url":"https://fixture.invalid/short","clearkey":{"k":"ff","kid":"00"}},
              {"route":"dash-clearkey","url":"https://fixture.invalid/wrong-scheme","drm_uuid":"not-clearkey",
               "clearkey":{"k":"${"ff".repeat(16)}","kid":"${"00".repeat(16)}"}},
              {"route":"dash-clearkey","url":"https://fixture.invalid/flat",
               "clearkey":{"k":"${"ff".repeat(16)}","kid":"${"00".repeat(16)}"}},
              {"route":"dash-clearkey","url":"https://fixture.invalid/jwk",
               "clearkey":{"keys":[{"kty":"oct","k":"_-7dzLuqmYh3ZlVEMyIRAA","kid":"ABEiM0RVZneImaq7zN3u_w"}]}},
              {"route":"hls-ts","url":"https://fixture.invalid/free"}
            ]}]}
        """.trimIndent()
        val subscription = (HubSubscriptionParser.parse(payload) as HubParseOutcome.Parsed).subscription
        val (changes, result) = box.snapshot(emptyList()).applyHubSubscription(subscription)
        val saved = CatalogSourceCodec.decode(box.decrypt(changes.saved.values.single().encryptedRequest))
        assertEquals(listOf("flat", "jwk", "free"), saved.map { it.url.substringAfterLast('/') })
        assertEquals(3, result.sourceCount)
    }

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
        val canonical = HubChannelIdentity.internalId("sports")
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
            row(canonical, cursor.nextPosition, source("shared", "hub"), source("new", "hub"))
                .copy(name = "CCTV-5 体育", identityKey = "hub:sports"),
            fromHub = true,
        )
        val changes = snapshot.changes(cursor.populated(), aliases = null)
        assertTrue(changes.mergedVariants)
        assertEquals(setOf("local", "gone", "server"), changes.removedIds.toSet())
        assertEquals(setOf(canonical, "other"), changes.saved.keys)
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

    @Test fun lastRouteLossHidesTheChannelAndNextLiveSnapshotRestoresItsId() {
        val payload = """
            {"hub_schema":2,"channels":[{"channel_id":"jade","routes":[
              {"route":"hls-ts","url":"https://fixture.invalid/jade.m3u8"}]}]}
        """.trimIndent()
        val live = (HubSubscriptionParser.parse(payload) as HubParseOutcome.Parsed).subscription
        val missing = live.copy(channels = listOf(live.channels.single().copy(
            coverage = HubCoverage.MISSING, routes = emptyList(),
        )))
        val canonical = HubChannelIdentity.internalId("jade")
        val (initial, _) = box.snapshot(emptyList()).applyHubSubscription(live)
        assertEquals(canonical, initial.changed.single().id)
        val (hidden, lost) = box.snapshot(initial.changed).applyHubSubscription(missing)
        assertTrue(hidden.saved.isEmpty())
        assertEquals(listOf(canonical), hidden.removedIds)
        assertTrue(lost.removedIds.isEmpty())
        val (_, withdrawn) = box.snapshot(initial.changed).applyHubSubscription(live.copy(channels = emptyList()))
        assertEquals(setOf(canonical), withdrawn.removedIds)
        assertEquals(0, lost.channelCount)
        val (restored, result) = box.snapshot(hidden.saved.values.toList()).applyHubSubscription(live)
        assertEquals(canonical, restored.changed.single().id)
        assertEquals(1, result.channelCount)
        assertEquals(1, result.sourceCount)
        assertEquals(0, box.emptyEncryptions)
    }

    @Test fun returningHubStationReclaimsServerOrderWithoutMovingLocalChannels() {
        val payload = """
            {"hub_schema":2,"channels":[
              {"channel_id":"a","routes":[{"route":"hls-ts","url":"https://fixture.invalid/a"}]},
              {"channel_id":"b","routes":[{"route":"hls-ts","url":"https://fixture.invalid/b"}]},
              {"channel_id":"c","routes":[{"route":"hls-ts","url":"https://fixture.invalid/c"}]}
            ]}
        """.trimIndent()
        val live = (HubSubscriptionParser.parse(payload) as HubParseOutcome.Parsed).subscription
        val missing = live.copy(channels = live.channels.map {
            if (it.channelId == "b") it.copy(coverage = HubCoverage.MISSING, routes = emptyList()) else it
        })
        val local = seed(row("local", 4, source("mine", "local-import"))).single()
        fun sync(rows: List<ChannelEntity>, sub: HubSubscription) =
            box.snapshot(rows).applyHubSubscription(sub).first.saved.values.sortedBy { it.position }
        val initial = sync(listOf(local), live)
        val hidden = sync(initial, missing)
        assertEquals(listOf("local", "a", "c"), hidden.map { it.tvgId })
        val restored = sync(hidden, live)
        assertEquals(listOf("local", "a", "b", "c"), restored.map { it.tvgId })
        assertSame(local, restored.first())
        assertEquals(restored.size, restored.map { it.position }.distinct().size)
        assertTrue(box.snapshot(restored).applyHubSubscription(live).first.changed.isEmpty())
        val reordered = sync(restored, live.copy(channels = live.channels.reversed()))
        assertEquals(listOf("local", "c", "b", "a"), reordered.map { it.tvgId })
    }

    @Test fun disconnectDiscardsEmptyHubRowsUnlessAnIndependentSourceSurvives() {
        val user = source("user", "local-import")
        val oldHub = source("removed", "hub-subscription")
        val snapshot = box.snapshot(seed(
            row("removed", 1, oldHub).copy(identityKey = "hub:removed"),
            row("shared", 2, user, oldHub).copy(identityKey = "hub:shared"),
            row("missing", 3).copy(identityKey = "hub:missing"),
        ))
        box.emptyEncryptions = 0
        val changes = snapshot.withoutHubSubscription()
        assertEquals(setOf("shared"), changes.saved.keys)
        assertEquals(listOf("removed", "missing"), changes.removedIds)
        val kept = changes.changed.single()
        assertEquals(2, kept.position)
        assertEquals(listOf(user), CatalogSourceCodec.decode(box.decrypt(kept.encryptedRequest)))
        assertEquals(0, box.emptyEncryptions)
    }

    @Test fun aliasDedupeReusesCiphertextWhenOnlyMetadataChanges() {
        val canonical = HubChannelIdentity.internalId("station")
        val shared = source("one", "feed")
        val rows = seed(
            row("local", 1, shared).copy(name = "Alias"),
            row(canonical, 3, shared).copy(name = "Long name", identityKey = "hub:station"),
        )
        val aliases = ChannelAliasTable.from(
            aliases = listOf(ChannelAlias("Alias", "station")),
            channels = listOf(ChannelIdentityRecord("station")),
        )
        val snapshot = box.snapshot(rows)
        val changes = snapshot.changes(snapshot.rows, aliases)
        assertEquals(listOf("local"), changes.removedIds)
        val kept = changes.changed.single()
        assertEquals(canonical, kept.id)
        assertEquals(1, kept.position)
        assertEquals("Alias", kept.name)
        assertEquals(rows.last().encryptedRequest, kept.encryptedRequest)
        assertEquals(2, box.decryptions)
        assertEquals(0, box.encryptions)
    }

    @Test fun missingUnsupportedAndWebOnlyHubChannelsNeverEnterTheCatalog() {
        val payload = """
            {"hub_schema":2,"seq":1,"channels":[
              {"channel_id":"missing","coverage":"missing","routes":[]},
              {"channel_id":"unsupported","coverage":"unsupported_for_client",
               "routes":[{"route":"other","url":"https://fixture.invalid/unknown"}]},
              {"channel_id":"web","routes":[{"route":"web-embed","url":"https://fixture.invalid/web"}]}
            ]}
        """.trimIndent()
        val subscription = (HubSubscriptionParser.parse(payload) as HubParseOutcome.Parsed).subscription
        val (initial, result) = box.snapshot(emptyList()).applyHubSubscription(subscription)
        assertEquals(0, result.channelCount)
        assertEquals(0, result.sourceCount)
        assertTrue(initial.saved.isEmpty())
        assertEquals(0, box.emptyEncryptions)
    }

    @Test fun retiredCleanupDropsLegacyEmptyAndWebOnlyHubRows() {
        val retired = source("retired", official = true)
        val rows = seed(
            row("missing", 1).copy(identityKey = "hub:missing"),
            row("web", 2, retired).copy(identityKey = "hub:web"),
            row("local", 7, retired),
        )
        val afterUpdate = RetiredOfficialWebCleanup.changes(box.snapshot(rows))
        assertTrue(afterUpdate.saved.isEmpty())
        assertEquals(listOf("missing", "web", "local"), afterUpdate.removedIds)
        assertEquals(0, afterUpdate.sourceCount)
    }

    @Test fun m3uRefreshKeepsHubIdentityOnlyWhileALocalSourceSurvives() {
        val missing = HubChannelIdentity.internalId("missing")
        val shared = HubChannelIdentity.internalId("shared")
        val existing = seed(
            row(missing, 1).copy(identityKey = "hub:missing"),
            row(shared, 2, source("shared", "feed")).copy(identityKey = "hub:shared"),
            row("expired", 3, source("expired", "feed")),
            row("empty", 4).copy(identityKey = "hub:"),
        )
        for (owners in listOf(emptySet(), setOf("feed"), setOf("feed", "apk-bundled-default"))) {
            val snapshot = box.snapshot(existing)
            val cursor = MergeCursor(snapshot.retained(owners))
            cursor.merge(row("new", cursor.nextPosition, source("replacement", "feed")))
            val changes = snapshot.changes(cursor.populated(), aliases = null)
            assertFalse(missing in changes.saved)
            assertEquals(owners.isEmpty(), shared in changes.saved)
            if (owners.isEmpty()) assertSame(existing[1], changes.saved.getValue(shared))
            assertEquals(owners.isEmpty(), "expired" in changes.saved)
            assertFalse("empty" in changes.saved)
            assertTrue("new" in changes.saved)
        }
    }

    @Test fun hubRefreshRekeysALegacyPlaceholderWhenItsRouteReturnsAndDropsRetiredOnes() {
        val canonical = HubChannelIdentity.internalId("missing")
        val snapshot = box.snapshot(
            seed(
                row("old", 2).copy(identityKey = "hub:missing"),
                row("retired", 3).copy(identityKey = "hub:retired"),
            ),
        )
        val cursor = MergeCursor(snapshot.retained(setOf("hub-subscription")))
        val incoming = row(canonical, cursor.nextPosition, source("back", "hub-subscription"))
            .copy(identityKey = "hub:missing")
        assertEquals(canonical, cursor.merge(incoming, fromHub = true))
        val changes = snapshot.changes(cursor.populated(), aliases = null)
        assertEquals(setOf(canonical), changes.saved.keys)
        assertEquals(2, changes.saved.getValue(canonical).position)
        assertEquals(setOf("old", "retired"), changes.removedIds.toSet())
        assertEquals(mapOf("old" to changes.saved.getValue(canonical)), changes.hubReplacements)
    }

    @Test fun aliasesBeforeFirstSyncReplaceBothLocalIdsAndPreserveAllSources() {
        val snapshot = box.snapshot(
            seed(
                row("first", 2, source("one", "user")).copy(name = "东台"),
                row("second", 9, source("two", "feed")).copy(name = "东区台"),
            ),
        )
        val aliases = ChannelAliasTable.from(
            listOf(ChannelAlias("东台", "east"), ChannelAlias("东区台", "east")),
            emptyList(),
        )
        val canonical = HubChannelIdentity.internalId("east")
        val changes = snapshot.changes(snapshot.rows, aliases)
        assertEquals(setOf(canonical), changes.saved.keys)
        assertEquals(setOf("first", "second"), changes.removedIds.toSet())
        val saved = changes.changed.single()
        assertEquals(mapOf("first" to saved, "second" to saved), changes.hubReplacements)
        assertEquals("hub:east", saved.identityKey)
        assertEquals(2, saved.position)
        assertEquals(
            listOf(source("one", "user"), source("two", "feed")),
            CatalogSourceCodec.decode(box.decrypt(saved.encryptedRequest)),
        )

        val key = "1".repeat(40)
        val payload = """
            {"hub_schema":2,"seq":1,"channels":[{"channel_id":"east","display":"东区电视",
              "routes":[{"route":"dash-clearkey","url":"https://fixture.invalid/east.mpd","url_key":"$key",
                         "clearkey":{"k":"${"a".repeat(32)}","kid":"${"b".repeat(32)}"},"media":{"label":"1080p"}}]}]}
        """.trimIndent()
        val store = HubSubscriptionStore()
        val registry = HubRouteRegistry(store)
        val subscription = (HubSubscriptionParser.parse(payload) as HubParseOutcome.Parsed).subscription
        val (synced, _) = box.snapshot(listOf(saved)).applyHubSubscription(subscription)
        store.recordSuccess(payload, "v1", 1L, 100L, applied = true)
        val channel = synced.saved.values.single()
        assertEquals(canonical, channel.id)
        assertEquals(2, channel.position)
        assertEquals("东区电视", channel.name)
        assertEquals("east", channel.tvgId)
        assertEquals(3, synced.sourceCount)
        assertEquals("east", registry.serverChannelIdForInternal(channel.id))
        val plan = registry.plansForInternal(channel.id).single()
        assertEquals(key, plan.urlKey)
        assertTrue(plan.requiresClearKey)
        assertEquals(HubClearKey("a".repeat(32), "b".repeat(32)), plan.clearKey)
        assertEquals("1080p", plan.media?.badgeLabel())
        val (again, _) = box.snapshot(listOf(channel)).applyHubSubscription(subscription)
        assertTrue(again.changed.isEmpty())
        assertTrue(again.removedIds.isEmpty())
    }

    @Test fun hubSyncUsesTheIncomingSubscriptionsAliasesBeforeTheCacheIsPublished() {
        val snapshot = box.snapshot(seed(row("local", 1, source("mine", "user")).copy(name = "东区台")))
        val payload = """
            {"hub_schema":2,"seq":1,"channels":[{"channel_id":"east","display":"东区电视","routes":[]}],
             "aliases":[{"name":"东区台","channel_id":"east"}]}
        """.trimIndent()
        val subscription = (HubSubscriptionParser.parse(payload) as HubParseOutcome.Parsed).subscription
        val (changes, result) = snapshot.applyHubSubscription(subscription)
        assertEquals(1, result.channelCount)
        assertEquals(0, result.sourceCount)
        val channel = changes.saved.values.single()
        assertEquals(HubChannelIdentity.internalId("east"), channel.id)
        assertEquals("east", channel.tvgId)
        assertEquals(1, channel.position)
        assertEquals(listOf("local"), changes.removedIds)
        assertEquals(listOf(source("mine", "user")), CatalogSourceCodec.decode(box.decrypt(channel.encryptedRequest)))
    }

    @Test fun withdrawnHubIdentityCannotClaimLocalSourcesWithTheSameKnownName() {
        val rows = seed(
            row("local", 1, source("mine", "user")).copy(name = "CCTV5", identityKey = "cctv-5"),
            row("old", 2, source("old", "hub-subscription")).copy(name = "CCTV-5 体育", identityKey = "hub:old"),
        )
        val payload = """{"hub_schema":2,"channels":[{"channel_id":"other","routes":[]}]}"""
        val subscription = (HubSubscriptionParser.parse(payload) as HubParseOutcome.Parsed).subscription
        val (changes, _) = box.snapshot(rows).applyHubSubscription(subscription)
        assertSame(rows.first(), changes.saved.values.single())
        assertEquals(listOf("old"), changes.removedIds)
        assertTrue(changes.hubReplacements.isEmpty())
    }

    @Test fun aliasMergeCannotOverwriteAnUnrelatedChannelAtTheTargetId() {
        val canonical = HubChannelIdentity.internalId("east")
        val snapshot = box.snapshot(
            seed(
                row(canonical, 0, source("unrelated", "user")).copy(identityKey = "unrelated"),
                row("a", 1, source("one", "user")),
                row("b", 2, source("two", "user")),
            ),
        )
        val aliases = ChannelAliasTable.from(
            listOf(ChannelAlias("a", "east"), ChannelAlias("b", "east")),
            emptyList(),
        )
        assertThrows(IllegalStateException::class.java) {
            snapshot.changes(snapshot.rows, aliases)
        }
        assertEquals(0, box.encryptions)
    }

    @Test fun existingSingleHubRowRepairsItsOldLocalIdWithoutWaitingForNewRoutes() {
        val snapshot = box.snapshot(seed(row("old", 4, source("mine", "local")).copy(identityKey = "hub:west")))
        val changes = snapshot.changes(snapshot.rows, aliases = null)
        val saved = changes.saved.values.single()
        assertEquals(HubChannelIdentity.internalId("west"), saved.id)
        assertEquals(listOf("old"), changes.removedIds)
        assertEquals(mapOf("old" to saved), changes.hubReplacements)
        assertEquals(4, saved.position)
        assertEquals(listOf(source("mine", "local")), CatalogSourceCodec.decode(box.decrypt(saved.encryptedRequest)))
    }

    @Test fun userAndHubRowsSharingACanonicalIdKeepBothSourcesAndEarliestPosition() {
        val canonical = HubChannelIdentity.internalId("cctv-5")
        val local = row(canonical, 1, source("user", "user")).copy(name = "CCTV5", identityKey = "cctv-5")
        val snapshot = box.snapshot(seed(local))
        val cursor = MergeCursor(snapshot.retained())
        cursor.merge(
            row(canonical, 7, source("hub", "hub-subscription"))
                .copy(name = "CCTV-5 体育", tvgId = "cctv-5", identityKey = "hub:cctv-5"),
            fromHub = true,
        )
        val changes = snapshot.changes(cursor.populated(), aliases = null)
        assertTrue(changes.removedIds.isEmpty())
        assertEquals(1, changes.saved.getValue(canonical).position)
        assertEquals("hub:cctv-5", changes.saved.getValue(canonical).identityKey)
        assertEquals(2, changes.sourceCount)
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
