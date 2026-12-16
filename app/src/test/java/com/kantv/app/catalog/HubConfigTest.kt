package com.kantv.app.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.KeyGenerator

internal fun pairingTestBox() = SecretBox(
    SecretKeyCache { KeyGenerator.getInstance("AES").generateKey() },
    SharedPreferencesWrappedDekStore(FakeSharedPreferences()),
)

class HubConfigTest {
    private val default = "https://hub.example.invalid"

    @Test fun `defaults re-applied when version changed since last apply`() {
        assertTrue(HubConfig.shouldReapplyBundledDefaults(true, 24, 38, default, default))
    }

    @Test fun `defaults not re-applied on same version with valid endpoint`() {
        assertFalse(HubConfig.shouldReapplyBundledDefaults(true, 38, 38, default, default))
    }

    @Test fun `invalid stored endpoint is corrected`() {
        assertTrue(HubConfig.shouldReapplyBundledDefaults(true, 38, 38, "not an endpoint", default))
        assertTrue(HubConfig.shouldReapplyBundledDefaults(true, 38, 38, null, default))
    }

    @Test fun `first launch applies defaults`() {
        assertTrue(HubConfig.shouldReapplyBundledDefaults(false, 0, 38, null, default))
    }

    @Test fun `invalid build default is never written`() {
        assertFalse(HubConfig.shouldReapplyBundledDefaults(false, 0, 38, null, ""))
        assertFalse(HubConfig.shouldReapplyBundledDefaults(true, 38, 38, default, ""))
    }

    @Test fun `changed build endpoint replaces previous endpoint even on same version`() {
        assertTrue(HubConfig.shouldReapplyBundledDefaults(true, 38, 38, "https://old.example.invalid", default))
    }

    @Test fun legacyPreferenceNeverEnablesGenericBuildOrOverridesBundledDefault() {
        val prefs = FakeSharedPreferences()
        val old = "http://old.lan"
        prefs.edit().putString("endpoint", old).putString("user_endpoint", "http://example.com").apply()
        val generic = HubConfig(prefs, pairingTestBox(), "", "B".repeat(32)).read()
        assertEquals(HubConfigSource.NONE, generic.source)
        assertEquals("", generic.endpoint)
        assertFalse(generic.hasStoredToken)
        val bundled = HubConfig(prefs, pairingTestBox(), default, "B".repeat(32)).read()
        assertEquals(HubConfigSource.BUNDLED, bundled.source)
        assertEquals(default, bundled.endpoint)
        assertTrue(bundled.hasStoredToken)
        assertEquals(old, prefs.getString("endpoint", null))
    }

    @Test fun offlineClearRemovesUserCiphertextWithoutChangingEndpointOrFallingBack() {
        val prefs = FakeSharedPreferences()
        val config = HubConfig(prefs, pairingTestBox(), default, "B".repeat(32))
        config.saveUserConfiguration("http://box.local", HubTokenUpdate.Set("U".repeat(32)))
        config.clearFeedbackToken()
        assertFalse(prefs.contains("user_feedback_token_enc"))
        assertEquals(HubConfigSource.USER, config.read().source)
        assertEquals("http://box.local", config.read().endpoint)
        assertFalse(config.read().hasStoredToken)
    }

    @Test fun offlineClearSuppressesBundledTokenEvenForNonPairableAddressAcrossRestarts() {
        val prefs = FakeSharedPreferences()
        val endpoint = "http://example.invalid"
        val box = pairingTestBox()
        fun reopen() = HubConfig(prefs, box, endpoint, "B".repeat(32))
        assertFalse(HubEndpointPolicy.validRuntimeEndpoint(endpoint))
        assertTrue(reopen().read().hasStoredToken)
        reopen().clearFeedbackToken()
        val cleared = reopen().read()
        assertEquals(HubConfigSource.BUNDLED, cleared.source)
        assertEquals(endpoint, cleared.endpoint)
        assertFalse(cleared.hasStoredToken)
        reopen().saveUserConfiguration(default, HubTokenUpdate.Set("U".repeat(32)))
        assertEquals("U".repeat(32), reopen().read().feedbackToken)
        assertFalse(prefs.contains("user_cleared_bundled_token"))
    }

    @Test fun disconnectDropsBundledClearFlagAndKeepsServiceDisabled() {
        val prefs = FakeSharedPreferences()
        val config = HubConfig(prefs, pairingTestBox(), default, "B".repeat(32))
        config.clearFeedbackToken()
        config.disconnect()
        assertFalse(prefs.contains("user_cleared_bundled_token"))
        assertEquals(HubConfigSource.NONE, config.read().source)
        assertFalse(config.read().hasStoredToken)
    }

    @Test fun explicitPairingEncryptsAndKeepsOnlyTheSameEndpointsToken() {
        val prefs = FakeSharedPreferences()
        val box = pairingTestBox()
        val config = HubConfig(prefs, box, default, "B".repeat(32))
        val endpoint = "http://box.local"
        val token = "t".repeat(32)
        val update = HubTokenUpdate.Set(token)
        config.saveUserConfiguration(endpoint, update)
        val ciphertext = requireNotNull(prefs.getString("user_feedback_token_enc", null))
        assertTrue(ciphertext.startsWith(SecretBox.V2_PREFIX))
        assertEquals(token, box.decrypt(ciphertext))
        assertFalse(prefs.all.toString().contains(token))
        assertFalse(update.toString().contains(token))
        assertFalse(config.read().toString().contains(token))
        config.saveUserConfiguration(endpoint, HubTokenUpdate.KeepExisting)
        assertEquals(ciphertext, prefs.getString("user_feedback_token_enc", null))
        val reopened = HubConfig(prefs, box, "", "").read()
        assertEquals(endpoint, reopened.endpoint)
        assertEquals(HubConfigSource.USER, reopened.source)
        assertEquals(token, reopened.feedbackToken)
        config.saveUserConfiguration("http://new.local", HubTokenUpdate.KeepExisting)
        assertFalse(config.read().hasStoredToken)
        assertFalse(prefs.contains("user_feedback_token_enc"))
        config.saveUserConfiguration(endpoint, update)
        config.saveUserConfiguration(endpoint, HubTokenUpdate.Clear)
        assertFalse(config.read().hasStoredToken)
        assertFalse(prefs.contains("user_feedback_token_enc"))
    }

    @Test fun invalidUpdatesLeaveConfigurationUntouchedAndDecryptionFailsClosed() {
        val prefs = FakeSharedPreferences()
        val config = HubConfig(prefs, pairingTestBox(), default, "B".repeat(32))
        config.saveUserConfiguration(default, HubTokenUpdate.KeepExisting)
        assertEquals("B".repeat(32), config.read().feedbackToken)
        val before = prefs.all
        assertThrows(IllegalArgumentException::class.java) {
            config.saveUserConfiguration(default, HubTokenUpdate.Set("short"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            config.saveUserConfiguration("http://example.com", HubTokenUpdate.Clear)
        }
        assertEquals(before, prefs.all)
        prefs.edit().putString("user_feedback_token_enc", "v2:damaged").apply()
        assertEquals("", config.read().feedbackToken)
        config.saveUserConfiguration(default, HubTokenUpdate.KeepExisting)
        assertEquals("v2:damaged", prefs.getString("user_feedback_token_enc", null))
        assertFalse(config.read().hasStoredToken)
        assertEquals(HubConfigSource.USER, config.read().source)
    }

    @Test fun upgradeKeepsPairingAndDisconnectBlocksBundledDefaultUntilReconnect() = kotlinx.coroutines.test.runTest {
        val prefs = FakeSharedPreferences()
        val config = HubConfig(prefs, pairingTestBox(), default, "B".repeat(32))
        val user = "http://box.lan"
        config.saveUserConfiguration(user, HubTokenUpdate.Set("U".repeat(32)))
        val upgrade = object : AppUpgradeStore { override var lastSeenVersionCode = 1 }
        val store = HubSubscriptionStore()
        store.recordAttempt(5L)
        AppUpgradeGuard(upgrade, store, {}, currentVersionCode = 2).run()
        assertEquals(HubSubscriptionState(), store.state())
        assertEquals(user, config.read().endpoint)
        assertEquals("U".repeat(32), config.read().feedbackToken)
        config.disconnect()
        assertTrue(prefs.getBoolean("user_disconnected_bundled", false))
        assertFalse(prefs.contains("user_endpoint"))
        assertFalse(prefs.contains("user_feedback_token_enc"))
        assertEquals(HubConfigSource.NONE, config.read().source)
        config.saveUserConfiguration(default, HubTokenUpdate.KeepExisting)
        assertEquals(HubConfigSource.USER, config.read().source)
        assertFalse(config.read().hasStoredToken)
        assertFalse(prefs.getBoolean("user_disconnected_bundled", true))
    }
}
