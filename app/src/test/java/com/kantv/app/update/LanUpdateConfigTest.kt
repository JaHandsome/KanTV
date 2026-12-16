package com.kantv.app.update

import com.kantv.app.catalog.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanUpdateConfigTest {
    private val endpoint = "http://192.168.1.2/v1/releases/latest"
    private val token = "a".repeat(32)

    @Test fun genericAndInvalidBuildsNeverConsultStoredPairingOrStatus() {
        for ((url, key) in listOf("" to token, endpoint to "", "invalid" to token, endpoint to "short")) {
            val defaults = LanUpdateConfig.bundledDefaults(url, key)
            assertNull(LanUpdateConfig.read(defaults, 2) { error("read stale pairing") })
            assertEquals("当前版本未开启自动更新", LanUpdateStatusStore.text(defaults) { error("read stale status") })
            assertNull(LanUpdateStatusStore.availableVersionName(defaults, 2) { error("read stale offer") })
            LanUpdateStatusStore.record(defaults, "attempted", 123L) { error("write stale status") }
            LanUpdateStatusStore.recordAvailableUpdate(defaults, null) { error("write stale offer") }
            assertFalse(LanUpdateConfig.shouldReapplyBundledDefaults(true, 1, 2, endpoint, token, url, key))
        }
    }

    @Test fun pairedBuildRefreshesOnlyWhenMissingChangedOrUpgraded() {
        fun refresh(applied: Boolean = true, version: Int = 2, url: String? = endpoint, key: String? = token) =
            LanUpdateConfig.shouldReapplyBundledDefaults(applied, version, 2, url, key, endpoint, token)
        assertFalse(refresh())
        assertTrue(refresh(applied = false))
        assertTrue(refresh(version = 1))
        assertTrue(refresh(url = null))
        assertTrue(refresh(key = null))
        assertTrue(refresh(url = "http://10.0.0.2/v1/releases/latest"))
        assertTrue(refresh(key = "b".repeat(32)))
    }

    @Test fun refreshPersistsThePairAndPreservesStatusOnSubsequentReads() {
        val prefs = FakeSharedPreferences()
        val defaults = LanUpdateConfig.bundledDefaults(endpoint, token)
        prefs.edit().putBoolean("defaults_applied", true).putString("token", "b".repeat(32)).apply()
        assertEquals(LanUpdateConfiguration(endpoint, token), LanUpdateConfig.read(defaults, 2) { prefs })
        assertEquals(endpoint, prefs.getString("endpoint", null))
        assertEquals(token, prefs.getString("token", null))
        prefs.edit().putString("status", "已检查").apply()
        LanUpdateConfig.read(defaults, 2) { prefs }
        assertEquals("已检查", LanUpdateStatusStore.text(defaults) { prefs.getString("status", null) })
        LanUpdateConfig.read(defaults, 3) { prefs }
        assertEquals("自动更新已就绪，尚未检查", prefs.getString("status", null))
    }

    @Test fun availableUpdateExpiresOnceInstalledVersionCatchesUp() {
        val prefs = FakeSharedPreferences()
        val defaults = LanUpdateConfig.bundledDefaults(endpoint, token)
        val manifest = LanReleaseManifest(
            applicationId = "com.kantv.app",
            versionCode = 60L,
            versionName = "0.2.44",
            apkPath = "kantv-0.2.44.apk",
            size = 1024L,
            sha256 = "a".repeat(64),
            signingCertSha256 = "b".repeat(64),
            publishedAt = "2026-12-16T10:00:00Z",
        )
        LanUpdateStatusStore.recordAvailableUpdate(defaults, manifest) { prefs }
        assertEquals("0.2.44", LanUpdateStatusStore.availableVersionName(defaults, 56L) { prefs })
        assertNull(LanUpdateStatusStore.availableVersionName(defaults, 60L) { prefs })
        assertNull(LanUpdateStatusStore.availableVersionName(defaults, 61L) { prefs })
    }
}
