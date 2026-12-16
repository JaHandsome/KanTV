package com.kantv.app.catalog

import androidx.core.content.edit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HubSubscriptionStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test fun metadataOnlyUpdatesDoNotOpenTheTemporaryFile() {
        val prefs = FakeSharedPreferences()
        val payload = File(temporaryFolder.root, "subscription.json")
        val store = HubSubscriptionStore(SharedPreferencesHubSubscriptionPersistence(prefs, payload))
        store.recordSuccess(LEGACY_PAYLOAD, "etag", 1L, 100L, applied = true)
        temporaryFolder.newFolder("subscription.json.tmp")
        store.recordAttempt(200L)
        store.recordNotModified(300L)
        assertEquals(300L, store.state().lastAttemptAtMs)
        assertEquals(100L, store.state().lastSuccessAtMs)
        assertEquals(HubSubscriptionStatus.NOT_MODIFIED, store.state().status)
        assertEquals(LEGACY_PAYLOAD, payload.readText())
    }

    @Test fun unchangedPayloadIsRestoredIfMissingAndNullDeletesIt() {
        val payload = File(temporaryFolder.root, "subscription.json")
        val persistence = SharedPreferencesHubSubscriptionPersistence(FakeSharedPreferences(), payload)
        val state = HubSubscriptionState(appliedPayload = LEGACY_PAYLOAD)
        persistence.write(state)
        assertTrue(payload.delete())
        persistence.write(state)
        assertEquals(LEGACY_PAYLOAD, payload.readText())
        payload.writeText("{}")
        persistence.write(state)
        assertEquals(LEGACY_PAYLOAD, payload.readText())
        persistence.write(state.copy(appliedPayload = null))
        assertFalse(payload.exists())
    }

    @Test fun failedLegacyMigrationKeepsInlinePayloadReadableUntilRetrySucceeds() {
        val prefs = FakeSharedPreferences()
        prefs.edit {
            putString("status", HubSubscriptionStatus.SUCCESS)
            putString("payload", LEGACY_PAYLOAD)
        }
        val payload = File(temporaryFolder.root, "subscription.json")
        val blocked = temporaryFolder.newFolder("subscription.json.tmp")
        val store = HubSubscriptionStore(SharedPreferencesHubSubscriptionPersistence(prefs, payload))
        assertEquals(LEGACY_PAYLOAD, store.state().appliedPayload)
        assertEquals(LEGACY_PAYLOAD, prefs.getString("payload", null))
        store.recordAttempt(25L)
        assertEquals(LEGACY_PAYLOAD, prefs.getString("payload", null))
        assertFalse(payload.exists())
        assertTrue(blocked.delete())
        assertEquals(LEGACY_PAYLOAD, store.state().appliedPayload)
        assertEquals(LEGACY_PAYLOAD, payload.readText())
        assertFalse(prefs.contains("payload"))
    }

    @Test fun failedTemporaryWritePreservesPreviousBodyAndMetadata() {
        val prefs = FakeSharedPreferences()
        val payload = File(temporaryFolder.root, "subscription.json")
        val store = HubSubscriptionStore(SharedPreferencesHubSubscriptionPersistence(prefs, payload))
        val previous = store.recordSuccess(LEGACY_PAYLOAD, "old", 9L, 100L, applied = true)
        temporaryFolder.newFolder("subscription.json.tmp")
        assertThrows(java.io.IOException::class.java) {
            store.recordSuccess("{}", "new", 10L, 200L, applied = true)
        }
        assertEquals(previous, store.state())
        assertEquals(LEGACY_PAYLOAD, payload.readText())
        temporaryFolder.newFolder("hub_subscription_pending_payload.json.tmp")
        assertThrows(java.io.IOException::class.java) {
            store.recordSuccess("{}", "new", 10L, 200L, applied = false)
        }
        assertEquals(previous, store.state())
        assertEquals(LEGACY_PAYLOAD, payload.readText())
    }

    @Test fun pendingFileIsAtomicAndSkippedOnMetadataWritesAndDeletedOnPromotion() {
        val prefs = FakeSharedPreferences()
        val payload = File(temporaryFolder.root, "hub_subscription_payload.json")
        val pending = File(temporaryFolder.root, "hub_subscription_pending_payload.json")
        fun open() = HubSubscriptionStore(SharedPreferencesHubSubscriptionPersistence(prefs, payload))
        val store = open()
        store.recordSuccess(LEGACY_PAYLOAD, "v1", 9L, 100L, applied = true)
        val next = """{"hub_schema":2,"seq":10,"channels":[]}"""
        val appliedBlock = temporaryFolder.newFolder(payload.name + ".tmp")
        val deferred = store.recordSuccess(next, "v2", 10L, 200L, applied = false, signedParamsFingerprint = "fp2")
        assertEquals(deferred, open().state())
        assertEquals(LEGACY_PAYLOAD, open().appliedPayload())
        assertEquals(LEGACY_PAYLOAD, payload.readText())
        assertEquals(next, pending.readText())
        assertEquals("fp2", deferred.signedParamsFingerprint)
        assertEquals(200L, deferred.lastSuccessAtMs)
        assertEquals(9L, deferred.lastAppliedSeq)
        assertEquals("v1", deferred.lastAppliedEtag)

        temporaryFolder.newFolder(pending.name + ".tmp")
        store.recordNotModified(300L)
        val previous = store.state()
        assertThrows(java.io.IOException::class.java) {
            store.recordSuccess("{}", "v3", 11L, 400L, applied = false)
        }
        assertEquals(previous, open().state())
        assertEquals(next, pending.readText())
        assertThrows(java.io.IOException::class.java) {
            store.recordSuccess(next, "v2", 10L, 500L, applied = true)
        }
        assertEquals(previous, open().state())

        assertTrue(appliedBlock.delete())
        val promoted = store.recordSuccess(next, "v2", 10L, 600L, applied = true)
        assertNull(promoted.pendingPayload)
        assertFalse(promoted.hasPendingApply)
        assertEquals(promoted, open().state())
        assertEquals(next, open().appliedPayload())
        assertEquals(next, payload.readText())
        assertFalse(pending.exists())
    }

    @Test fun explicitPendingBodySurvivesIdenticalValidators() {
        val store = HubSubscriptionStore()
        store.recordSuccess(LEGACY_PAYLOAD, "v1", 9L, 100L, applied = true)
        val deferred = store.recordSuccess("{}", "v1", 9L, 200L, applied = false)
        assertTrue(deferred.hasPendingApply)
        assertEquals(LEGACY_PAYLOAD, deferred.appliedPayload)
        assertEquals("{}", deferred.pendingPayload)
    }

    @Test fun failedRenameDoesNotPublishNewMetadata() {
        val prefs = FakeSharedPreferences()
        val payload = temporaryFolder.newFolder("subscription.json")
        val persistence = SharedPreferencesHubSubscriptionPersistence(prefs, payload)
        assertThrows(java.io.IOException::class.java) {
            persistence.write(HubSubscriptionState(seq = 1L, appliedPayload = "{}"))
        }
        assertTrue(payload.isDirectory)
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun `legacy inline payload is migrated to the payload file on first read`() {
        // v24 时代的落盘形状：payload 以内联键放在 prefs 里，尚无 payload 文件。
        val prefs = FakeSharedPreferences()
        prefs.edit(commit = true) {
            putString("status", HubSubscriptionStatus.SUCCESS)
            putString("etag", "\"v24\"")
            putLong("seq", 9L)
            putLong("last_attempt_at_ms", 100L)
            putLong("last_success_at_ms", 100L)
            putLong("last_applied_seq", 9L)
            putString("payload", LEGACY_PAYLOAD)
        }
        val payloadFile = File(temporaryFolder.root, "hub_subscription_payload.json")

        val state = SharedPreferencesHubSubscriptionPersistence(prefs, payloadFile).read()!!

        assertEquals(LEGACY_PAYLOAD, state.appliedPayload)
        assertEquals("\"v24\"", state.etag)
        assertEquals(9L, state.seq)
        assertTrue(state.hasSuccessfulSubscription)
        assertTrue(payloadFile.isFile)
        assertEquals(LEGACY_PAYLOAD, payloadFile.readText(Charsets.UTF_8))
        assertFalse("legacy inline key must be removed after migration", prefs.contains("payload"))
    }

    @Test fun `clear removes the prefs keys and deletes the payload file`() = runBlocking {
        val prefs = FakeSharedPreferences()
        val payloadFile = File(temporaryFolder.root, "hub_subscription_payload.json")
        val store = HubSubscriptionStore(SharedPreferencesHubSubscriptionPersistence(prefs, payloadFile))
        store.recordSuccess(LEGACY_PAYLOAD, "\"v24\"", seq = 9L, nowMs = 1_000L, applied = true)
        store.recordSuccess("{}", "v25", seq = 10L, nowMs = 2_000L, applied = false)
        val pending = File(temporaryFolder.root, "hub_subscription_pending_payload.json")
        assertTrue(pending.isFile)
        assertTrue(payloadFile.isFile)
        assertTrue(prefs.contains("status"))

        store.clear()

        assertTrue(prefs.all.isEmpty())
        assertFalse(payloadFile.exists())
        assertFalse(pending.exists())
        val state = store.state()
        assertFalse(state.hasSuccessfulSubscription)
        assertNull(state.etag)
        assertEquals(HubSubscriptionStatus.NEVER_FETCHED, state.status)
    }

    @Test fun `payload file takes precedence over a leftover legacy inline key`() {
        val prefs = FakeSharedPreferences()
        prefs.edit(commit = true) {
            putString("status", HubSubscriptionStatus.SUCCESS)
            putString("payload", LEGACY_PAYLOAD)
        }
        val payloadFile = File(temporaryFolder.root, "hub_subscription_payload.json")
        payloadFile.writeText("""{"hub_schema":1,"seq":10}""", Charsets.UTF_8)

        val state = SharedPreferencesHubSubscriptionPersistence(prefs, payloadFile).read()!!

        assertEquals("""{"hub_schema":1,"seq":10}""", state.appliedPayload)
        assertEquals("""{"hub_schema":1,"seq":10}""", payloadFile.readText(Charsets.UTF_8))
        assertFalse(prefs.contains("payload"))
    }

    @Test fun `reader instance sees payload written by another instance of the same persistence`() {
        val prefs = FakeSharedPreferences()
        val payloadFile = File(temporaryFolder.root, "hub_subscription_payload.json")
        val reader = HubSubscriptionStore(SharedPreferencesHubSubscriptionPersistence(prefs, payloadFile))
        val writer = HubSubscriptionStore(SharedPreferencesHubSubscriptionPersistence(prefs, payloadFile))

        reader.recordSuccess(LEGACY_PAYLOAD, "\"v24\"", seq = 9L, nowMs = 1_000L, applied = true)
        assertEquals(LEGACY_PAYLOAD, reader.state().appliedPayload)

        val refreshedPayload = """
            {"hub_schema":1,"seq":10,"generated_at":"2026-08-01T01:00:00+08:00","channels":[]}
        """.trimIndent()
        writer.recordSuccess(refreshedPayload, "\"v25\"", seq = 10L, nowMs = 2_000L, applied = true)

        val reread = reader.state()
        assertEquals("reader must observe the payload written by the writer instance", refreshedPayload, reread.appliedPayload)
        assertEquals(10L, reread.seq)
        assertEquals(refreshedPayload, payloadFile.readText(Charsets.UTF_8))
    }

    @Test fun `signed params fingerprint persists across store instances`() = runBlocking {
        val prefs = FakeSharedPreferences()
        val payloadFile = File(temporaryFolder.root, "hub_subscription_payload.json")
        val writer = HubSubscriptionStore(SharedPreferencesHubSubscriptionPersistence(prefs, payloadFile))
        val reader = HubSubscriptionStore(SharedPreferencesHubSubscriptionPersistence(prefs, payloadFile))

        // 旧版服务端未投递指纹：recordSuccess 不得清掉既有锚点
        writer.recordSuccess(LEGACY_PAYLOAD, "\"v24\"", seq = 9L, nowMs = 1_000L, applied = true)
        assertNull(reader.state().signedParamsFingerprint)
        writer.recordSuccess(LEGACY_PAYLOAD, "\"v24\"", seq = 9L, nowMs = 2_000L, applied = true,
            signedParamsFingerprint = "aaa111")
        writer.recordSuccess(LEGACY_PAYLOAD, "\"v24\"", seq = 9L, nowMs = 3_000L, applied = true)

        val reread = reader.state()
        assertEquals("aaa111", reread.signedParamsFingerprint)
        assertTrue("prefs 必须持久化指纹锚点", prefs.contains("signed_params_fingerprint"))

        writer.clear()
        assertNull(reader.state().signedParamsFingerprint)
    }

    @Test fun `applied etag survives a deferred success with the same seq`() {
        val prefs = FakeSharedPreferences()
        val payloadFile = File(temporaryFolder.root, "hub_subscription_payload.json")
        val writer = HubSubscriptionStore(SharedPreferencesHubSubscriptionPersistence(prefs, payloadFile))
        val reader = HubSubscriptionStore(SharedPreferencesHubSubscriptionPersistence(prefs, payloadFile))

        writer.recordSuccess(LEGACY_PAYLOAD, "\"v1\"", seq = 9L, nowMs = 1_000L, applied = true)
        writer.recordSuccess("""{"hub_schema":1,"seq":9,"channels":[]}""", "\"v2\"", seq = 9L, nowMs = 2_000L, applied = false)

        val state = reader.state()
        assertEquals("\"v2\"", state.etag)
        assertEquals("\"v1\"", state.lastAppliedEtag)
        assertEquals(9L, state.seq)
        assertEquals(9L, state.lastAppliedSeq)
        assertTrue(state.hasPendingApply)
        assertTrue(prefs.contains("last_applied_etag"))
    }

    @Test fun `repeated state reads and metadata updates hit memory cache with zero disk reads`() {
        val prefs = FakeSharedPreferences()
        val payloadFile = File(temporaryFolder.root, "hub_subscription_payload.json")
        val persistence = SharedPreferencesHubSubscriptionPersistence(prefs, payloadFile)
        val store = HubSubscriptionStore(persistence)

        store.recordSuccess(LEGACY_PAYLOAD, "\"v1\"", seq = 9L, nowMs = 1_000L, applied = true)
        val readsAfterWrite = persistence.diskReadCount

        repeat(6) {
            assertEquals(LEGACY_PAYLOAD, store.state().appliedPayload)
            assertEquals(LEGACY_PAYLOAD, store.appliedPayload())
        }
        store.recordAttempt(2_000L)
        store.recordNotModified(2_500L)
        assertEquals(LEGACY_PAYLOAD, store.state().appliedPayload)
        assertEquals(readsAfterWrite, persistence.diskReadCount)
    }

    @Test fun `failure backoff counters and retry-after persist and reset on 304 or success`() {
        val prefs = FakeSharedPreferences()
        val payloadFile = File(temporaryFolder.root, "hub_subscription_payload.json")
        val writer = HubSubscriptionStore(SharedPreferencesHubSubscriptionPersistence(prefs, payloadFile))
        val reader = HubSubscriptionStore(SharedPreferencesHubSubscriptionPersistence(prefs, payloadFile))

        writer.recordAttempt(1_000L)
        writer.recordFailure(HubSubscriptionStatus.NETWORK_TIMEOUT, 1_000L)
        assertEquals(1, reader.state().consecutiveFailures)
        assertEquals(1_000L + HubRefreshPolicy.FAILURE_BACKOFF_INITIAL_MS, reader.state().nextRetryAtMs)

        writer.recordAttempt(40_000L)
        writer.recordFailure(HubSubscriptionStatus.http(503), 40_000L, retryAfterSeconds = 60L)
        assertEquals(2, reader.state().consecutiveFailures)
        assertEquals(100_000L, reader.state().nextRetryAtMs)

        writer.recordAttempt(100_000L)
        writer.recordNotModified(100_000L)
        assertEquals(0, reader.state().consecutiveFailures)
        assertEquals(0L, reader.state().nextRetryAtMs)
    }

    private companion object {
        /** 脱敏 fixture：形状与 v24 payload 一致，不含任何真实流地址。 */
        val LEGACY_PAYLOAD = """
            {"hub_schema":1,"seq":9,"generated_at":"2026-08-01T00:00:00+08:00","channels":[]}
        """.trimIndent()
    }
}
