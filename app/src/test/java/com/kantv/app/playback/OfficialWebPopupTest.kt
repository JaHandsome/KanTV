package com.kantv.app.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficialWebPopupTest {
    @Test
    fun providerMatchCannotBypassHttps() {
        for (scheme in listOf("javascript", "about", "http", null)) {
            assertFalse(
                "PW-01 accepted $scheme despite HTTPS requirement",
                OfficialWebLoginPolicy.allowsTopLevelNavigation(
                    OfficialWebProvider.YICAI, sameProviderPage = true, loginFlowActive = true,
                    scheme, "www.yicai.com", -1, "/tv",
                ),
            )
        }
    }

    @Test
    fun popupAndNewSessionRequireApprovedAddress() {
        fun allowed(uri: String, login: Boolean = true) =
            OfficialWebLoginPolicy.allowsNavigation(OfficialWebProvider.YICAI, login, uri)

        assertTrue(allowed("https://www.yicai.com/tv", login = false))
        assertTrue(allowed("https://yicai.smgbb.cn/api/setcookie"))
        assertFalse(allowed("https://yicai.smgbb.cn/api/setcookie", login = false))
        listOf(
            "about:blank", "javascript:void(0)", "http://www.yicai.com/tv", "https://www.yicai.com.invalid/tv",
            "https://www.yangshipin.cn/tv/home", "https://www.yicai.com:8443/tv", "https://user@yicai.smgbb.cn/api/setcookie",
            "https://yicai.smgbb.cn/api%2Fsetcookie", "https://[",
        ).forEach { assertFalse(it, allowed(it)) }
    }
}
