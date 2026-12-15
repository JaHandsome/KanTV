package com.kantv.app

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Test

class GeckoMirrorLiveActivityTest {
    @Test fun loginRestartForwardsResultInTheSameTaskAndPreservesOtherFlags() {
        val other = Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_SINGLE_TOP
        val flags = normalPresentationRestartFlags(other or Intent.FLAG_ACTIVITY_NEW_TASK)
        assertEquals(other or Intent.FLAG_ACTIVITY_FORWARD_RESULT, flags)
        assertEquals(flags, normalPresentationRestartFlags(flags))
        assertEquals(Intent.FLAG_ACTIVITY_FORWARD_RESULT, normalPresentationRestartFlags(0))
    }
}
