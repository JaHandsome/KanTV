package com.kantv.app.playback

import com.kantv.app.GeckoMirrorDiagnostics
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficialWebLoginSignalsTest {
    private var writes = 0
    private var restarts = 0
    private var focus = 0
    private var requests = 0

    private fun mirror(provider: OfficialWebProvider) = OfficialWebPageStateMirror(
        mirrorDiag = GeckoMirrorDiagnostics(),
        nativeProgressPolicy = NativePageProgressWatchdogPolicy(),
        recoveryBudget = 2,
        sessionAlive = { true }, pageProvider = { provider }, pageName = { "" },
        mirrorStartedAtMs = { 0L }, sessionGeneration = { 1L },
        startupPageStartedAtMs = { 0L }, startupFirstFrameAtMs = { 0L }, lastRebuildAtMs = { 0L },
        savedChannel = { false }, yicaiVerifiedAtMs = { 0L }, markYicaiVerifiedNow = { writes++ },
        requestPageFocus = { focus++ }, loadingHintOrNull = { null }, statusViewOrNull = { null },
        requestPageLogin = { requests++ }, tapLoginEntry = { _, _ -> error("unexpected tap") },
        restartWithNormalPresentation = { restarts++ }, usesMseMirror = { false },
        playbackStrategyName = { "" }, presentationModeName = { "" }, signalNativeProgress = {},
        verifyNativeVisualOutput = {}, refreshMirrorDiagnosticCounters = {}, emitDiagnosticEvent = {},
        writeDebugState = {},
    )

    @Test
    fun previewEvenAfterQrCannotVerifyLogin() {
        val page = mirror(OfficialWebProvider.YICAI)
        val preview = JSONObject().put("hasVideo", true).put("ready", 4).put("paused", false)
        page.handleLoginSignals(preview)
        page.handleLoginSignals(preview.put("panelW", 160).put("loginDialogVisible", true))
        page.handleLoginSignals(preview.put("panelW", -1).put("loginDialogVisible", false))
        assertFalse(page.loginAuthenticated)
        assertEquals(0, writes)
        assertEquals(0, restarts)
        assertTrue(page.loginMessageShown)
        assertEquals(1, requests)
        repeat(2) { page.handleLoginSignals(preview.put("authenticatedUi", true)) }
        assertTrue(page.loginAuthenticated)
        assertFalse(page.loginMessageShown)
        assertFalse(page.loginFlowActive)
        assertEquals(1, writes)
        assertEquals(1, restarts)
    }

    @Test
    fun otherProvidersNeverTakeFocusOrVerify() {
        for (provider in OfficialWebProvider.entries - OfficialWebProvider.YICAI) {
            val page = mirror(provider)
            page.handleLoginSignals(JSONObject().put("loginRequired", true).put("loginEntryX", 0).put("loginEntryY", 0))
            page.handleLoginSignals(JSONObject().put("authenticatedUi", true))
            assertFalse(page.loginMessageShown)
            assertFalse(page.loginFlowActive)
        }
        assertEquals(0, focus + requests + writes + restarts)
    }
}
