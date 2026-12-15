package com.kantv.app.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.InvalidKeyException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.AEADBadTagException
import javax.crypto.spec.SecretKeySpec

class SecretKeyCacheTest {
    @Test fun concurrentFirstUseLoadsOneHandle() {
        val loads = AtomicInteger()
        val cache = SecretKeyCache {
            loads.incrementAndGet()
            SecretKeySpec(ByteArray(16), "AES")
        }
        val pool = Executors.newFixedThreadPool(8)
        val start = CyclicBarrier(8)
        try {
            val handles = List(8) {
                pool.submit<java.security.Key> {
                    start.await(5, TimeUnit.SECONDS)
                    cache.withKey { it }
                }
            }.map { it.get(10, TimeUnit.SECONDS) }
            handles.forEach { assertSame(handles.first(), it) }
            assertEquals(1, loads.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun invalidKeyReloadsOnceAndBadCiphertextDoesNotReload() {
        var loads = 0
        val cache = SecretKeyCache {
            loads++
            SecretKeySpec(ByteArray(16), "AES")
        }
        val first = cache.withKey { it }
        val next = cache.withKey { if (it === first) throw InvalidKeyException() else it }
        assertSame(next, cache.withKey { it })
        assertEquals(2, loads)
        assertThrows(AEADBadTagException::class.java) { cache.withKey<Unit> { throw AEADBadTagException() } }
        assertEquals(2, loads)
        assertThrows(InvalidKeyException::class.java) { cache.withKey<Unit> { throw InvalidKeyException() } }
        assertEquals(3, loads)
    }
}
