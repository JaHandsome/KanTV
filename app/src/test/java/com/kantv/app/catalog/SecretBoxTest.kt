package com.kantv.app.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException
import java.util.Base64
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class SecretBoxTest {
    private class MemoryDekStore(
        @Volatile var stored: String? = null,
    ) : WrappedDekStore {
        val writes = AtomicInteger()

        override fun read(): String? = stored

        override fun write(wrappedDek: String) {
            writes.incrementAndGet()
            stored = wrappedDek
        }
    }

    private fun newKek(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun box(kek: SecretKey, dekStore: WrappedDekStore?, kekUses: AtomicInteger? = null): SecretBox {
        val cache = SecretKeyCache {
            kekUses?.incrementAndGet()
            kek
        }
        return SecretBox(
            kekCache = cache,
            dekStore = dekStore,
            useProcessCache = false,
        )
    }

    @Test fun v2RoundTripSupportsEmptyUtf8LargePayloadsAndUniqueIvs() {
        val kek = newKek()
        val store = MemoryDekStore()
        val secretBox = box(kek, store)

        val samples = listOf(
            "",
            "https://example.invalid/stream.m3u8?token=abc",
            """[{"url":"https://example.invalid/中文频道.m3u8","headers":{"Referer":"https://example.invalid"}}]""",
            "x".repeat(16_384),
        )
        for (plain in samples) {
            val encrypted = secretBox.encrypt(plain)
            assertTrue("expected v2 prefix", encrypted.startsWith(SecretBox.V2_PREFIX))
            assertEquals(plain, secretBox.decrypt(encrypted))
        }

        val first = secretBox.encrypt("same-input")
        val second = secretBox.encrypt("same-input")
        assertNotEquals("each v2 encryption must use a fresh random IV", first, second)
        assertEquals("same-input", secretBox.decrypt(first))
        assertEquals("same-input", secretBox.decrypt(second))
        assertEquals(1, store.writes.get())
        assertNotNull(store.stored)
    }

    @Test fun legacyV1RowsDecryptSeamlesslyAndNextEncryptWritesV2() {
        val kek = newKek()
        val store = MemoryDekStore()
        val legacyBox = box(kek, dekStore = null)
        val v1Ciphertext = legacyBox.encrypt("https://example.invalid/legacy.m3u8")
        assertFalse(v1Ciphertext.startsWith(SecretBox.V2_PREFIX))

        val upgradedBox = box(kek, store)
        assertEquals("https://example.invalid/legacy.m3u8", upgradedBox.decrypt(v1Ciphertext))

        val reEncrypted = upgradedBox.encrypt("https://example.invalid/legacy.m3u8")
        assertTrue(reEncrypted.startsWith(SecretBox.V2_PREFIX))
        assertEquals("https://example.invalid/legacy.m3u8", upgradedBox.decrypt(reEncrypted))
        assertEquals("https://example.invalid/legacy.m3u8", upgradedBox.decrypt(v1Ciphertext))
    }

    @Test fun envelopeUnwrapsOnceAcross200RowsAndReusesPersistedDekAcrossRestart() {
        val kek = newKek()
        val store = MemoryDekStore()
        val firstLoads = AtomicInteger()
        val firstProcess = box(kek, store, firstLoads)

        val encrypted = List(200) { i ->
            firstProcess.encrypt("""[{"url":"https://example.invalid/ch$i.m3u8","official":false}]""")
        }
        assertEquals(1, firstLoads.get())
        assertEquals(1, store.writes.get())

        val secondLoads = AtomicInteger()
        val restartedProcess = box(kek, store, secondLoads)
        val started = System.nanoTime()
        encrypted.forEachIndexed { i, row ->
            assertEquals(
                """[{"url":"https://example.invalid/ch$i.m3u8","official":false}]""",
                restartedProcess.decrypt(row),
            )
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertEquals(1, secondLoads.get())
        assertEquals(1, store.writes.get())
        assertTrue("200 in-memory v2 decrypts took ${elapsedMs}ms", elapsedMs < 2_000L)
    }

    @Test fun corruptedAndTamperedCiphertextsAndWrappedDekFailClosed() {
        val kek = newKek()
        val store = MemoryDekStore()
        val secretBox = box(kek, store)
        val validV2 = secretBox.encrypt("sensitive-payload")
        val validV1 = secretBox.encryptV1("legacy-payload")

        // Truncated, empty, bad base64, and unknown version prefix
        for (bad in listOf("v2:", "v2:!!!", "v2:" + Base64.getEncoder().encodeToString(ByteArray(27)), "v3:abc", "!!!")) {
            assertThrows(IllegalArgumentException::class.java) { secretBox.decrypt(bad) }
        }

        // Flip a byte in v2 IV, ciphertext, and auth tag -> AEADBadTagException
        val v2Bytes = Base64.getDecoder().decode(validV2.removePrefix(SecretBox.V2_PREFIX))
        for (index in listOf(0, 12, v2Bytes.lastIndex)) {
            val tampered = v2Bytes.clone().also { it[index] = (it[index].toInt() xor 0x01).toByte() }
            val encoded = SecretBox.V2_PREFIX + Base64.getEncoder().encodeToString(tampered)
            assertThrows(AEADBadTagException::class.java) { secretBox.decrypt(encoded) }
        }

        // Flip a byte in v1 ciphertext -> AEADBadTagException
        val v1Bytes = Base64.getDecoder().decode(validV1)
        v1Bytes[v1Bytes.lastIndex] = (v1Bytes[v1Bytes.lastIndex].toInt() xor 0xFF).toByte()
        assertThrows(AEADBadTagException::class.java) {
            secretBox.decrypt(Base64.getEncoder().encodeToString(v1Bytes))
        }

        // Missing DEK fails closed on v2 decrypt without creating a new DEK
        val emptyStore = MemoryDekStore()
        assertThrows(IllegalStateException::class.java) { box(kek, emptyStore).decrypt(validV2) }
        assertEquals(0, emptyStore.writes.get())

        // Tampered wrapped DEK fails closed and MUST NOT overwrite the stored DEK
        val dekBytes = Base64.getDecoder().decode(store.stored!!)
        dekBytes[dekBytes.lastIndex] = (dekBytes[dekBytes.lastIndex].toInt() xor 0x01).toByte()
        val tamperedWrapped = Base64.getEncoder().encodeToString(dekBytes)
        val corruptedStore = MemoryDekStore(tamperedWrapped)
        val brokenBox = box(kek, corruptedStore)
        assertThrows(GeneralSecurityException::class.java) { brokenBox.decrypt(validV2) }
        assertThrows(GeneralSecurityException::class.java) { brokenBox.encrypt("must-not-overwrite-dek") }
        assertEquals(0, corruptedStore.writes.get())
        assertEquals(tamperedWrapped, corruptedStore.stored)
    }

    @Test fun concurrentFirstEncryptCreatesOnlyOneWrappedDek() {
        val kek = newKek()
        val store = MemoryDekStore()
        val secretBox = box(kek, store)
        val pool = Executors.newFixedThreadPool(8)
        val start = CyclicBarrier(8)
        try {
            val results = List(8) { index ->
                pool.submit<String> {
                    start.await(5, TimeUnit.SECONDS)
                    secretBox.encrypt("row-$index")
                }
            }.map { it.get(10, TimeUnit.SECONDS) }

            assertEquals(1, store.writes.get())
            val verifier = box(kek, store)
            results.forEachIndexed { index, ciphertext ->
                assertEquals("row-$index", verifier.decrypt(ciphertext))
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
