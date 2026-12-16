package com.kantv.app.ui

import android.view.KeyEvent
import com.kantv.app.catalog.ChannelEntity
import com.kantv.app.importResultIfAlive
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WebReturnAndRemoteTest {
    private val target = ChannelEntity("hub", 0, null, "频道", null, null, "")

    @Test
    fun cancelDuringLookupOrDelayedReturnPreventsStaleNavigation() = runTest {
        val events = mutableListOf<String>()
        var available: ChannelEntity? = null
        var active = true
        fun start() = launch {
            PlaybackUxPolicy.waitForChannel(
                find = { available }, active = { active },
                preparing = { events += "waiting" }, unavailable = { events += "unavailable" },
                play = { events += it.id }, returnToList = { events += "list" },
            )
        }

        val wait = start()
        advanceTimeBy(500)
        wait.cancel()
        available = target
        advanceUntilIdle()
        assertEquals(listOf("waiting"), events)
        available = null
        val returning = start()
        advanceTimeBy(4_200)
        returning.cancel()
        advanceUntilIdle()
        assertEquals(listOf("waiting", "waiting", "unavailable"), events)
        start()
        advanceTimeBy(100)
        available = target
        active = false
        advanceUntilIdle()
        assertEquals("waiting", events.last())
        active = true
        available = null
        start()
        advanceTimeBy(500)
        available = target
        advanceUntilIdle()
        assertEquals(1, events.count { it == "hub" })
        assertFalse("list" in events)
    }

    @Test
    fun shrinkingListKeepsVerticalFocusMovable() {
        val pending = pendingPositionInList(30, 4)
        assertEquals(3, pending)
        assertEquals(2, verticalChannelTarget(-1, -1, 4, pending))
        assertEquals(2, verticalChannelTarget(-1, -1, 4, 30))
        assertNull(pendingPositionInList(30, 0))
        assertNull(pendingPositionInList(null, 2))
    }

    @Test
    fun initialRightOpensSearchAndBrowseActionsAndHeldLeftRetreatsOnlyOnce() {
        val gate = TvDirectionalKeyGate()
        val right = KeyEvent.KEYCODE_DPAD_RIGHT
        val left = KeyEvent.KEYCODE_DPAD_LEFT
        val first = requireNotNull(gate.effectiveRepeat(right, 1))
        assertTrue(searchResultRightOpensActions(first))
        assertEquals(ChannelBrowseNav.Decision.SHOW_ACTIONS, ChannelBrowseNav.decideKey(
            ChannelBrowseNav.Page.CHANNELS, ChannelBrowseNav.Key.RIGHT, first, focusIsChannel = true,
        ))
        assertNull(gate.effectiveRepeat(right, 2))
        gate.release(right)
        assertEquals(0, gate.effectiveRepeat(left, 1))
        assertNull(gate.effectiveRepeat(left, 2))
        assertEquals(4, gate.effectiveRepeat(KeyEvent.KEYCODE_DPAD_DOWN, 4))
        gate.reset()
        assertEquals(0, gate.effectiveRepeat(left, 1))
    }

    @Test
    fun importsPropagateCancellationAndDropResultsAfterFinish() = runTest {
        val cancelled = CancellationException("closed")
        try {
            importResultIfAlive({ true }) { throw cancelled }
            fail("cancellation was swallowed")
        } catch (actual: CancellationException) {
            assertEquals(cancelled.message, actual.message)
        }
        var alive = true
        val failure = IllegalArgumentException("bad input")
        val actualFailure = importResultIfAlive({ true }) { throw failure }?.exceptionOrNull()
        assertTrue(actualFailure is IllegalArgumentException)
        assertEquals(failure.message, actualFailure?.message)
        assertNull(importResultIfAlive({ alive }) { alive = false; 42 })
        assertNull(importResultIfAlive({ false }) { throw failure })
        assertEquals(42, importResultIfAlive({ true }) { 42 }?.getOrThrow())
    }

    @Test
    fun remoteAndDisplayChangesAreHandledByGeckoActivity() {
        val xml = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val activities = xml.getElementsByTagName("activity")
        val gecko = (0 until activities.length).map { activities.item(it).attributes }
            .single { it.getNamedItem("android:name").nodeValue == ".GeckoMirrorLiveActivity" }
        val handled = gecko.getNamedItem("android:configChanges").nodeValue.split('|')
        assertTrue(handled.containsAll(listOf(
            "keyboard", "keyboardHidden", "navigation", "orientation", "screenLayout", "screenSize",
            "smallestScreenSize", "uiMode", "density",
        )))
    }
}
