package com.kantv.app.epg

import com.kantv.app.catalog.ChannelAlias
import com.kantv.app.catalog.ChannelAliasTable
import com.kantv.app.catalog.ChannelEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Properties

class EpgRepositoryTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test fun onlyUnambiguousHubAliasesRematchTheCachedFeed() = runTest {
        val client = FakeClient(mutableListOf(modified(xml("区域台", "新闻"))))
        val alias = ChannelAlias("区域台", "station")
        var table = ChannelAliasTable.from(listOf(alias, alias.copy(channelId = "other")), emptyList())
        val repository = DefaultEpgRepository(
            cacheDir = temporaryFolder.newFolder(),
            sourceUrls = listOf("primary"),
            client = client,
            ioDispatcher = Dispatchers.Unconfined,
            aliasTableProvider = { table },
        )
        val row = ChannelEntity("local", 0, "custom", "主频道", null, null, "", "hub:station")
        val hub = row.toEpgChannelRef().copy(aliases = setOf("原别名"))
        val local = row.copy(id = "other", identityKey = null, tvgId = "station").toEpgChannelRef()
        val channels = listOf(hub, local)
        assertTrue(repository.load(channels, nowMs = 1_000L).schedules.isEmpty())

        table = ChannelAliasTable.from(listOf(alias), emptyList())
        val guide = repository.load(channels, nowMs = 2_000L)
        assertEquals(setOf(hub.channelId), guide.schedules.keys)
        assertEquals(setOf("原别名", "区域台"), guide.schedules.getValue(hub.channelId).channel.aliases)
        table = ChannelAliasTable.EMPTY
        assertTrue(repository.load(channels, nowMs = 3_000L).schedules.isEmpty())
        assertEquals(1, client.calls.size)
        assertEquals(1, repository.parseCount)
    }

    @Test fun removesOnlyNestedLegacyCacheOnFirstLoad() = runTest {
        val files = temporaryFolder.newFolder()
        val legacy = files.resolve("epg/epg").apply { mkdirs() }
        val orphan = legacy.resolve("source-old").apply { writeText("old") }
        val active = files.resolve("epg/source-active").apply { writeText("active") }
        val repository = repository(files, FakeClient())
        assertTrue(orphan.exists())
        repository.load(emptyList())
        assertFalse(legacy.exists())
        assertEquals("active", active.readText())
        assertTrue(legacy.mkdir())
        repository.load(emptyList(), forceRefresh = true)
        assertTrue(legacy.exists())
    }

    @Test fun reusesMemoryAndFreshDiskWithoutAnotherRequest() = runTest {
        val client = FakeClient(mutableListOf(modified()))
        val directory = temporaryFolder.newFolder()
        val channel = EpgChannelRef("c1", "CCTV-1 综合", "CCTV 1")
        val first = repository(directory, client).load(listOf(channel), nowMs = 1_000)
        val cache = directory.resolve("epg")
        assertTrue(cache.listFiles().orEmpty().any { it.name.startsWith("source-") })
        val secondClient = FakeClient()
        val second = repository(directory, secondClient).load(listOf(channel), nowMs = 2_000)

        assertEquals(EpgSourceState.NETWORK, first.status.state)
        assertEquals(EpgSourceState.CACHE, second.status.state)
        assertEquals(0, secondClient.calls.size)
        assertEquals(1, second.matchStats.matchedChannels)
    }

    @Test fun memoryCacheDoesNotExtendFreshnessPastTheSourceSuccess() = runTest {
        val client = FakeClient(mutableListOf(modified(), modified()))
        val directory = temporaryFolder.newFolder()
        val channel = EpgChannelRef("c1", "CCTV-1 综合", "CCTV 1")
        val freshForMs = 1_000L
        repository(directory, client, freshForMs).load(listOf(channel), nowMs = 1_000)

        val restarted = repository(directory, client, freshForMs)
        val diskHit = restarted.load(listOf(channel), nowMs = 1_900)
        val expired = restarted.load(listOf(channel), nowMs = 1_000 + freshForMs + 1)

        assertEquals(EpgSourceState.CACHE, diskHit.status.state)
        assertEquals(1_000L, diskHit.status.lastSuccessAtMs)
        assertEquals(EpgSourceState.NETWORK, expired.status.state)
        assertEquals(2, client.calls.size)
    }

    @Test fun serialMemoryReuseAvoidsRepeatedFetchAnd304RenewsFreshness() = runTest {
        val client = FakeClient(mutableListOf(modified(), EpgHttpResult.NotModified))
        val repository = repository(temporaryFolder.newFolder(), client, freshForMs = 100)
        val channel = EpgChannelRef("c1", "CCTV-1 综合", "CCTV 1")

        repository.load(listOf(channel), nowMs = 1_000)
        val validated = repository.load(listOf(channel), forceRefresh = true, nowMs = 2_000)
        repository.load(listOf(channel), nowMs = 2_050)

        assertEquals(EpgSourceState.CACHE, validated.status.state)
        assertEquals(2_000L, validated.status.lastSuccessAtMs)
        assertEquals(2, client.calls.size)
    }

    @Test fun fallsBackToSecondSourceAndKeepsStaleScheduleOnLaterFailure() = runTest {
        val client = FakeClient(mutableListOf(
            EpgHttpResult.Failed(EpgFailureCode.NETWORK), modified(),
            EpgHttpResult.Failed(EpgFailureCode.NETWORK), EpgHttpResult.Failed(EpgFailureCode.NETWORK),
        ))
        val repository = repository(temporaryFolder.newFolder(), client)
        val channel = EpgChannelRef("c1", "CCTV-1 综合", "CCTV 1")

        val fallback = repository.load(listOf(channel), nowMs = 1_000)
        val stale = repository.load(listOf(channel), forceRefresh = true, nowMs = 2_000)

        assertEquals(listOf("primary", "fallback", "primary", "fallback"), client.calls.map { it.first })
        assertEquals(EpgSourceState.NETWORK, fallback.status.state)
        assertEquals(EpgSourceState.STALE_CACHE, stale.status.state)
        assertEquals(EpgFailureCode.NETWORK, stale.status.failure)
        assertTrue(stale.schedules.isNotEmpty())
        assertNull(stale.schedules.getValue("c1").programmes.first().catchUpPlayback)
    }

    @Test fun removedSourceCannotKeepServingItsFreshCache() = runTest {
        val directory = temporaryFolder.newFolder()
        val channel = EpgChannelRef("c1", "CCTV-1 综合", "CCTV 1")
        repository(directory, FakeClient(mutableListOf(modified()))).load(listOf(channel), nowMs = 1_000)
        val replacementClient = FakeClient(mutableListOf(modified()))
        val replacement = DefaultEpgRepository(directory, sourceUrls = listOf("replacement"),
            client = replacementClient, ioDispatcher = Dispatchers.Unconfined)
        val result = replacement.load(listOf(channel), nowMs = 2_000)
        assertEquals(EpgSourceState.NETWORK, result.status.state)
        assertEquals(listOf("replacement"), replacementClient.calls.map { it.first })
    }

    @Test fun backupFillsMissingChannelsWithoutOverwritingPrimaryAndKeepsIndependentValidators() = runTest {
        val directory = temporaryFolder.newFolder()
        val cctv1 = EpgChannelRef("c1", "CCTV-1 综合", "CCTV-1 综合")
        val cctv2 = EpgChannelRef("c2", "CCTV-2 财经", "CCTV-2 财经")
        val firstClient = FakeClient(mutableListOf(
            modified(xml("CCTV-2 财经", "主源财经"), "primary-etag"),
            modified(
                xml("CCTV-1 综合", "备用综合", "CCTV-2 财经" to "备用财经"),
                "fallback-etag",
            ),
        ))
        val first = repository(directory, firstClient).load(listOf(cctv1, cctv2), nowMs = 1_000)

        assertEquals("备用综合", first.schedules.getValue("c1").programmes.single().title)
        assertEquals("主源财经", first.schedules.getValue("c2").programmes.single().title)
        assertEquals(listOf("primary", "fallback"), firstClient.calls.map { it.first })

        val validatingClient = FakeClient(mutableListOf(EpgHttpResult.NotModified, EpgHttpResult.NotModified))
        val validated = repository(directory, validatingClient).load(
            listOf(cctv1, cctv2), forceRefresh = true, nowMs = 2_000,
        )
        assertEquals("primary-etag", validatingClient.calls[0].second)
        assertEquals("fallback-etag", validatingClient.calls[1].second)
        assertEquals(2, validated.schedules.size)
        assertEquals(EpgSourceState.CACHE, validated.status.state)
    }

    @Test fun corruptCacheValidatorIsNotResent() = runTest {
        val directory = temporaryFolder.newFolder()
        val channel = EpgChannelRef("c1", "CCTV-1 综合", "CCTV 1")
        repository(directory, FakeClient(mutableListOf(modified()))).load(listOf(channel), nowMs = 1_000)
        val metadata = directory.walkTopDown().first { it.name == "guide.properties" }
        val properties = Properties().apply { metadata.inputStream().use(::load) }
        properties.setProperty("etag", "bad\r\nX-Injected: 1")
        properties.setProperty("lastModified", "Wed, 21 Oct 2015 07:28:00 GMT\nX: 1")
        metadata.outputStream().use { properties.store(it, null) }

        val client = FakeClient(mutableListOf(modified()))
        repository(directory, client).load(listOf(channel), forceRefresh = true, nowMs = 20_000)

        assertEquals(null, client.calls.single().second)
        assertEquals(null, client.calls.single().third)
    }

    @Test fun unreachableFallbackDoesNotPoisonFreshPrimaryOrTriggerFiveMinuteStorms() = runTest {
        val directory = temporaryFolder.newFolder()
        val cctv1 = EpgChannelRef("c1", "CCTV-1 综合", "CCTV-1 综合")
        val unmatched = EpgChannelRef("c-missing", "冷门频道", "冷门频道")
        val freshForMs = 6 * 60 * 60 * 1_000L
        val cooldownMs = 5 * 60 * 1_000L
        val client = FakeClient(mutableListOf(
            modified(xml("CCTV-1 综合", "主源新闻"), "primary-etag"),
            EpgHttpResult.Failed(EpgFailureCode.NETWORK),
        ))
        val repo = DefaultEpgRepository(
            cacheDir = directory,
            sourceUrls = listOf("primary", "fallback"),
            client = client,
            ioDispatcher = Dispatchers.Unconfined,
            freshForMs = freshForMs,
            retryCooldownMs = cooldownMs,
        )

        val first = repo.load(listOf(cctv1, unmatched), nowMs = 1_000L)
        assertEquals(EpgSourceState.NETWORK, first.status.state)
        assertNull("fallback failure must not attach a stale warning to fresh primary", first.status.failure)
        assertEquals(1_000L, first.status.lastSuccessAtMs)
        assertEquals(1, first.schedules.size)
        assertEquals(listOf("primary", "fallback"), client.calls.map { it.first })

        // Even 10 minutes later (> 5m retry cooldown, < 6h primary TTL), fresh primary stays valid with 0 retries.
        val tenMinLater = repo.load(listOf(cctv1, unmatched), nowMs = 1_000L + 2 * cooldownMs)
        assertEquals(EpgSourceState.NETWORK, tenMinLater.status.state)
        assertEquals(2, client.calls.size)
    }

    @Test fun channelListChangeReusesParsedXmlWithoutRedownloadingOrReparsingAndHonorsPerSourceBackoff() = runTest {
        val directory = temporaryFolder.newFolder()
        val cctv1 = EpgChannelRef("c1", "CCTV-1 综合", "CCTV-1 综合")
        val cctv2 = EpgChannelRef("c2", "CCTV-2 财经", "CCTV-2 财经")
        val unmatched = EpgChannelRef("c-missing", "冷门频道", "冷门频道")
        val freshForMs = 6 * 60 * 60 * 1_000L
        val cooldownMs = 5 * 60 * 1_000L
        val client = FakeClient(mutableListOf(
            modified(xml("CCTV-1 综合", "综合节目", "CCTV-2 财经" to "财经节目"), "primary-etag"),
            EpgHttpResult.Failed(EpgFailureCode.NETWORK),
            EpgHttpResult.Failed(EpgFailureCode.NETWORK),
        ))
        val repo = DefaultEpgRepository(
            cacheDir = directory,
            sourceUrls = listOf("primary", "fallback"),
            client = client,
            ioDispatcher = Dispatchers.Unconfined,
            freshForMs = freshForMs,
            retryCooldownMs = cooldownMs,
        )

        val initial = repo.load(listOf(cctv1, unmatched), nowMs = 1_000L)
        assertEquals(1, initial.schedules.size)
        assertEquals(1, repo.parseCount)
        assertEquals(listOf("primary", "fallback"), client.calls.map { it.first })

        // Adding CCTV-2 changes channelSignature, yet primary must NOT re-download or re-parse,
        // and fallback must be skipped while inside its 5m per-source backoff window.
        val updated = repo.load(listOf(cctv1, cctv2, unmatched), nowMs = 1_000L + 60_000L)
        assertEquals(EpgSourceState.CACHE, updated.status.state)
        assertNull(updated.status.failure)
        assertEquals(2, updated.schedules.size)
        assertEquals("财经节目", updated.schedules.getValue("c2").programmes.single().title)
        assertEquals(1, repo.parseCount)
        assertEquals(2, client.calls.size)

        // Once fallback's 1st backoff (5m) elapses and channel list changes again, fallback tries once
        // and escalates to 3x backoff (15m) without touching primary.
        val afterFirstBackoff = repo.load(
            listOf(cctv1, cctv2, unmatched, EpgChannelRef("c3", "新增", "新增")),
            nowMs = 1_000L + cooldownMs,
        )
        assertEquals(EpgSourceState.CACHE, afterFirstBackoff.status.state)
        assertEquals(1, repo.parseCount)
        assertEquals(listOf("primary", "fallback", "fallback"), client.calls.map { it.first })

        // 10m later (< 15m escalated backoff): fallback is still skipped!
        repo.load(
            listOf(cctv1, cctv2, unmatched, EpgChannelRef("c4", "再增", "再增")),
            nowMs = 1_000L + cooldownMs + 2 * cooldownMs,
        )
        assertEquals(3, client.calls.size)
        assertEquals(1, repo.parseCount)
    }

    @Test fun notModifiedDoesNotExtendStaleDiskCacheWhenNewerMemoryEntryFailedToPersist() = runTest {
        val directory = temporaryFolder.newFolder()
        val channel = EpgChannelRef("c1", "CCTV-1 综合", "CCTV-1 综合")
        val freshForMs = 10_000L
        val client = FakeClient(mutableListOf(
            modified(xml("CCTV-1 综合", "旧节目A"), "etag-A"),
            modified(xml("CCTV-1 综合", "新节目B"), "etag-B"),
            EpgHttpResult.NotModified,
        ))
        val repo = DefaultEpgRepository(
            cacheDir = directory,
            sourceUrls = listOf("primary"),
            client = client,
            ioDispatcher = Dispatchers.Unconfined,
            freshForMs = freshForMs,
        )

        // 1. Load A at t=1_000 -> persisted to disk with etag-A and lastSuccessAtMs=1_000
        val first = repo.load(listOf(channel), nowMs = 1_000L)
        assertEquals("旧节目A", first.schedules.getValue("c1").programmes.single().title)
        val sourceDir = directory.resolve("epg").listFiles().orEmpty().single { it.name.startsWith("source-") }
        val metadataFile = sourceDir.resolve("guide.properties")
        val blockerDir = sourceDir.resolve("guide.xml.bin.tmp").apply { mkdirs() }
        blockerDir.resolve("lock").writeText("block")

        // 2. Load B at t=20_000 -> parses into memory with etag-B, but disk write fails leaving disk=A
        val second = repo.load(listOf(channel), nowMs = 20_000L)
        assertEquals("新节目B", second.schedules.getValue("c1").programmes.single().title)
        val afterFailedWrite = Properties().apply { metadataFile.inputStream().use(::load) }
        assertEquals("etag-A", afterFailedWrite.getProperty("etag"))
        assertEquals("1000", afterFailedWrite.getProperty("lastSuccessAtMs"))

        // 3. Remove disk write blocker; at t=40_000 client returns 304 for etag-B
        blockerDir.deleteRecursively()
        val revalidated = repo.load(listOf(channel), nowMs = 40_000L)
        assertEquals("etag-B", client.calls[2].second)
        assertEquals(EpgSourceState.CACHE, revalidated.status.state)
        assertEquals("新节目B", revalidated.schedules.getValue("c1").programmes.single().title)

        // Disk still holds A; its lastSuccessAtMs MUST NOT have been extended to 40_000!
        val after304 = Properties().apply { metadataFile.inputStream().use(::load) }
        assertEquals("etag-A", after304.getProperty("etag"))
        assertEquals("1000", after304.getProperty("lastSuccessAtMs"))

        // 4. After restart at t=41_000 (within freshForMs of 40_000), stale disk A must NOT be served as fresh!
        val restartClient = FakeClient(mutableListOf(modified(xml("CCTV-1 综合", "重启拉取B"), "etag-B")))
        val restarted = DefaultEpgRepository(
            cacheDir = directory,
            sourceUrls = listOf("primary"),
            client = restartClient,
            ioDispatcher = Dispatchers.Unconfined,
            freshForMs = freshForMs,
        )
        val afterRestart = restarted.load(listOf(channel), nowMs = 41_000L)
        assertEquals(1, restartClient.calls.size)
        assertEquals("etag-A", restartClient.calls.single().second)
        assertEquals(EpgSourceState.NETWORK, afterRestart.status.state)
        assertEquals("重启拉取B", afterRestart.schedules.getValue("c1").programmes.single().title)
    }

    @Test fun notModifiedExtendsDiskCacheOnlyWhenDiskValidatorsMatchValidatedRequest() = runTest {
        val directory = temporaryFolder.newFolder()
        val channel = EpgChannelRef("c1", "CCTV-1 综合", "CCTV-1 综合")
        val freshForMs = 10_000L
        val client = FakeClient(mutableListOf(
            modified(xml("CCTV-1 综合", "节目B"), "etag-B"),
            EpgHttpResult.NotModified,
        ))
        val repo = DefaultEpgRepository(
            cacheDir = directory,
            sourceUrls = listOf("primary"),
            client = client,
            ioDispatcher = Dispatchers.Unconfined,
            freshForMs = freshForMs,
        )

        repo.load(listOf(channel), nowMs = 1_000L)
        repo.load(listOf(channel), nowMs = 20_000L)

        // Matching disk entry B was refreshed to t=20_000, so restarted repo at t=25_000 serves fresh disk without network
        val restartClient = FakeClient()
        val restarted = DefaultEpgRepository(
            cacheDir = directory,
            sourceUrls = listOf("primary"),
            client = restartClient,
            ioDispatcher = Dispatchers.Unconfined,
            freshForMs = freshForMs,
        )
        val hit = restarted.load(listOf(channel), nowMs = 25_000L)
        assertEquals(0, restartClient.calls.size)
        assertEquals(EpgSourceState.CACHE, hit.status.state)
        assertEquals(20_000L, hit.status.lastSuccessAtMs)
        assertEquals("节目B", hit.schedules.getValue("c1").programmes.single().title)
    }

    private fun repository(
        directory: java.io.File,
        client: EpgHttpClient,
        freshForMs: Long = 10_000,
    ) = DefaultEpgRepository(
        cacheDir = directory,
        sourceUrls = listOf("primary", "fallback"),
        client = client,
        ioDispatcher = Dispatchers.Unconfined,
        freshForMs = freshForMs,
    )

    private fun modified(
        content: String = xml(),
        etag: String = "etag",
    ) = EpgHttpResult.Modified(content.toByteArray(), etag, "last-modified")

    private fun xml() = """
        <tv>
          <channel id="CCTV-1 综合"><display-name>CCTV-1 综合</display-name></channel>
          <programme channel="CCTV-1 综合" start="20260910100000 +0800" stop="20260910110000 +0800">
            <title>新闻</title>
          </programme>
        </tv>
    """.trimIndent()

    private fun xml(
        channel: String,
        title: String,
        vararg extraChannels: Pair<String, String>,
    ): String {
        val entries = listOf(channel to title) + extraChannels
        return buildString {
            append("<tv>")
            entries.forEach { (id, _) ->
                append("<channel id=\"").append(id).append("\"><display-name>")
                    .append(id).append("</display-name></channel>")
            }
            entries.forEach { (id, programmeTitle) ->
                append("<programme channel=\"").append(id)
                    .append("\" start=\"20260910100000 +0800\" stop=\"20260910110000 +0800\">")
                    .append("<title>").append(programmeTitle).append("</title></programme>")
            }
            append("</tv>")
        }
    }

    private class FakeClient(
        private val responses: MutableList<EpgHttpResult> = mutableListOf(),
    ) : EpgHttpClient {
        val calls = mutableListOf<Triple<String, String?, String?>>()
        override fun fetch(url: String, etag: String?, lastModified: String?): EpgHttpResult {
            calls += Triple(url, etag, lastModified)
            // Keep JVM 17 unit tests independent of Java 21 List.removeFirst linkage.
            return responses.removeAt(0)
        }
    }
}
