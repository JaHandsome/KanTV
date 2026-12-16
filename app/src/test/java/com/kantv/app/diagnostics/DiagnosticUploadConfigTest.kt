package com.kantv.app.diagnostics

import org.junit.Assert.*
import org.junit.Test

class DiagnosticUploadConfigTest {
    @Test fun onlyCanonicalLanReportEndpointsAreAccepted() {
        listOf("http://192.168.1.10:18769/v1/reports", "https://10.0.2.2/v1/reports",
            "http://172.16.1.2/v1/reports").forEach { assertTrue(it, DiagnosticUploadConfig.validEndpoint(it)) }
        listOf("http://example.com/v1/reports", "http://8.8.8.8/v1/reports", "http://192.168.1.1@evil.test/v1/reports",
            "http://192.168.1.1/v1/reports?token=x", "http://192.168.1.1/v1/reports#x",
            "http://192.168.1.1:0/v1/reports", "http://192.168.1.1:65536/v1/reports",
            "http://192.168.1.1/other", "file:///v1/reports", "http://010.0.0.1/v1/reports",
            "http://127.0.0.1/v1/reports").forEach { assertFalse(it, DiagnosticUploadConfig.validEndpoint(it)) }
    }

    @Test fun onlyBoundedUrlSafeUploadTokensAreAccepted() {
        assertTrue(DiagnosticUploadConfig.validToken("a".repeat(32)))
        assertTrue(DiagnosticUploadConfig.validToken("A0_-".repeat(32)))
        assertFalse(DiagnosticUploadConfig.validToken("a".repeat(31)))
        assertFalse(DiagnosticUploadConfig.validToken("a".repeat(129)))
        assertFalse(DiagnosticUploadConfig.validToken("a".repeat(31) + "+"))
    }

    private val endpoint = "http://192.168.1.10:18769/v1/reports"
    private val token = "a".repeat(32)

    private fun refresh(
        defaultsApplied: Boolean = true,
        enabled: Boolean = true,
        currentEndpoint: String = endpoint,
        currentToken: String = token,
        appliedVersionCode: Int = 2,
        defaultEndpoint: String = endpoint,
        defaultToken: String = token,
    ) = DiagnosticUploadConfig.shouldRefreshBundledDefaults(
        defaultsApplied, enabled, currentEndpoint, currentToken, appliedVersionCode, 2, defaultEndpoint, defaultToken,
    )

    @Test fun upgradeAndPairRotationRefreshValidConfiguration() {
        assertTrue(refresh(appliedVersionCode = 0))
        assertTrue(refresh(appliedVersionCode = 1))
        assertTrue(refresh(defaultEndpoint = "https://10.0.2.2/v1/reports"))
        assertTrue(refresh(defaultToken = "b".repeat(32)))
        assertTrue(refresh(enabled = false))
        assertTrue(refresh(defaultsApplied = false))
        assertFalse(refresh(appliedVersionCode = 1, defaultEndpoint = ""))
        assertFalse(refresh(appliedVersionCode = 1, defaultToken = "short"))
    }

    @Test fun pairedUpgradeRepairsOldAppliedMarkerWithEmptyConfiguration() {
        assertTrue(refresh(
            defaultsApplied = true,
            enabled = false,
            currentEndpoint = "",
            currentToken = "",
        ))
        assertTrue(refresh(
            defaultsApplied = true,
            enabled = true,
            currentEndpoint = "http://192.168.1.10:18769/v1/reports",
            currentToken = "short",
        ))
    }

    @Test fun validEnabledPairedConfigurationIsNotRewritten() {
        assertFalse(refresh(
            defaultsApplied = true,
            enabled = true,
            currentEndpoint = "http://192.168.1.10:18769/v1/reports",
            currentToken = "a".repeat(32),
        ))
    }
}
