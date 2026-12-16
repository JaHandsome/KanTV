package com.kantv.app.catalog

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal interface WrappedDekStore {
    fun read(): String?
    fun write(wrappedDek: String)
}

internal class SharedPreferencesWrappedDekStore(
    private val prefs: SharedPreferences,
) : WrappedDekStore {
    override fun read(): String? = prefs.getString(KEY_WRAPPED_DEK, null)

    override fun write(wrappedDek: String) {
        check(prefs.edit().putString(KEY_WRAPPED_DEK, wrappedDek).commit()) {
            "Failed to persist wrapped DEK"
        }
    }

    private companion object {
        const val KEY_WRAPPED_DEK = "wrapped_dek_v2"
    }
}

/**
 * Encrypts stream addresses and request headers before they are stored on the device.
 *
 * Envelope encryption ("v2:"): a single 256-bit AES data-encryption key (DEK) is wrapped once by
 * the AndroidKeyStore KEK and stored encrypted in private SharedPreferences. Per-row operations
 * run in pure JVM memory (1 Keystore unwrap per process), while legacy v1 rows decrypt seamlessly.
 */
class SecretBox internal constructor(
    private val kekCache: SecretKeyCache,
    private val dekStore: WrappedDekStore?,
    private val secureRandom: SecureRandom = SecureRandom(),
    private val useProcessCache: Boolean = false,
) {
    private val instanceDekLock = Any()

    @Volatile
    private var instanceDek: SecretKey? = null

    constructor(context: Context) : this(
        kekCache = defaultKeys,
        dekStore = initStore(context),
        useProcessCache = true,
    )

    constructor() : this(
        kekCache = defaultKeys,
        dekStore = defaultDekStore,
        useProcessCache = true,
    )

    fun encrypt(value: String): String {
        val store = activeDekStore() ?: return encryptV1(value)
        val dek = loadOrCreateDek(store)
        val iv = ByteArray(IV_SIZE).also(secureRandom::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, dek, GCMParameterSpec(GCM_TAG_BITS, iv))
        val payload = iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return V2_PREFIX + Base64.getEncoder().encodeToString(payload)
    }

    fun decrypt(value: String): String {
        if (value.startsWith(V2_PREFIX)) {
            val encoded = value.substring(V2_PREFIX.length)
            require(encoded.isNotEmpty()) { "Invalid v2 encrypted value" }
            val payload = Base64.getDecoder().decode(encoded)
            require(payload.size >= IV_SIZE + GCM_TAG_BYTES) { "Invalid v2 encrypted value" }
            val store = activeDekStore() ?: error("Envelope DEK store is not initialized")
            val dek = loadExistingDek(store)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, dek, GCMParameterSpec(GCM_TAG_BITS, payload.copyOfRange(0, IV_SIZE)))
            return cipher.doFinal(payload.copyOfRange(IV_SIZE, payload.size)).toString(Charsets.UTF_8)
        }
        require(':' !in value) { "Unsupported encrypted value format" }
        return decryptV1(value)
    }

    internal fun encryptV1(value: String): String = kekCache.withKey { key ->
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        require(iv != null && iv.size == IV_SIZE) { "Unexpected Keystore IV size" }
        val payload = iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        Base64.getEncoder().encodeToString(payload)
    }

    private fun decryptV1(value: String): String {
        val payload = Base64.getDecoder().decode(value)
        require(payload.size >= IV_SIZE + GCM_TAG_BYTES) { "Invalid encrypted value" }
        return kekCache.withKey { key ->
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, payload.copyOfRange(0, IV_SIZE)))
            cipher.doFinal(payload.copyOfRange(IV_SIZE, payload.size)).toString(Charsets.UTF_8)
        }
    }

    private fun activeDekStore(): WrappedDekStore? =
        dekStore ?: if (useProcessCache) defaultDekStore else null

    private fun cachedDek(): SecretKey? =
        if (useProcessCache) processDek else instanceDek

    private fun cacheDek(key: SecretKey) {
        if (useProcessCache) processDek = key else instanceDek = key
    }

    private fun dekLock(): Any =
        if (useProcessCache) processDekLock else instanceDekLock

    private fun loadOrCreateDek(store: WrappedDekStore): SecretKey {
        cachedDek()?.let { return it }
        return synchronized(dekLock()) {
            cachedDek()?.let { return it }
            val existing = store.read()
            val resolved = if (existing != null) {
                unwrapDek(existing)
            } else {
                val raw = ByteArray(DEK_BYTES).also(secureRandom::nextBytes)
                try {
                    val wrapped = wrapDek(raw)
                    store.write(wrapped)
                    SecretKeySpec(raw, "AES")
                } finally {
                    raw.fill(0)
                }
            }
            cacheDek(resolved)
            resolved
        }
    }

    private fun loadExistingDek(store: WrappedDekStore): SecretKey {
        cachedDek()?.let { return it }
        return synchronized(dekLock()) {
            cachedDek()?.let { return it }
            val existing = store.read() ?: error("Missing wrapped DEK")
            unwrapDek(existing).also(::cacheDek)
        }
    }

    private fun wrapDek(rawDek: ByteArray): String = kekCache.withKey { kek ->
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, kek)
        val iv = cipher.iv
        require(iv != null && iv.size == IV_SIZE) { "Unexpected KEK IV size" }
        Base64.getEncoder().encodeToString(iv + cipher.doFinal(rawDek))
    }

    private fun unwrapDek(wrapped: String): SecretKey {
        val payload = Base64.getDecoder().decode(wrapped)
        require(payload.size >= IV_SIZE + DEK_BYTES + GCM_TAG_BYTES) { "Invalid wrapped DEK" }
        val raw = kekCache.withKey { kek ->
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, kek, GCMParameterSpec(GCM_TAG_BITS, payload.copyOfRange(0, IV_SIZE)))
            cipher.doFinal(payload.copyOfRange(IV_SIZE, payload.size))
        }
        return try {
            require(raw.size == DEK_BYTES) { "Unexpected DEK size" }
            SecretKeySpec(raw, "AES")
        } finally {
            raw.fill(0)
        }
    }

    companion object {
        internal const val V2_PREFIX = "v2:"
        private const val PREFS_NAME = "kantv_secret_box"
        private const val ALIAS = "kantv_stream_data_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_SIZE = 12
        private const val GCM_TAG_BYTES = 16
        private const val GCM_TAG_BITS = 128
        private const val DEK_BYTES = 32

        private val defaultKeys = SecretKeyCache(::loadKey)
        private val processDekLock = Any()

        @Volatile
        private var defaultDekStore: WrappedDekStore? = null

        @Volatile
        private var processDek: SecretKey? = null

        fun init(context: Context) {
            initStore(context)
        }

        private fun initStore(context: Context): WrappedDekStore =
            defaultDekStore ?: synchronized(processDekLock) {
                defaultDekStore ?: SharedPreferencesWrappedDekStore(
                    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                ).also { defaultDekStore = it }
            }

        private fun loadKey(): SecretKey {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(
                    KeyGenParameterSpec.Builder(
                        ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build(),
                )
                generateKey()
            }
        }
    }
}

/** Only key handles are shared. Each operation owns its Cipher and IV. */
internal class SecretKeyCache(private val load: () -> SecretKey) {
    @Volatile private var cached: SecretKey? = null

    private fun key(): SecretKey = cached ?: synchronized(this) {
        cached ?: load().also { cached = it }
    }

    fun <T> withKey(operation: (SecretKey) -> T): T {
        val current = key()
        return try {
            operation(current)
        } catch (_: InvalidKeyException) {
            synchronized(this) {
                // Another thread may already have reloaded the invalidated handle.
                if (cached === current) cached = null
            }
            operation(key())
        }
    }
}
