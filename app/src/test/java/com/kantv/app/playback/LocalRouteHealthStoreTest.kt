package com.kantv.app.playback

import com.kantv.app.catalog.FakeSharedPreferences
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalRouteHealthStoreTest {
    private val prefs = FakeSharedPreferences()
    private var now = 1_000L
    private val store = LocalRouteHealthStore(prefs) { now }
    private val a = PlaybackRequest("channel", "https://media.invalid/a", requestHeaders = mapOf("X-Test" to "header-value"))
    private val b = a.copy(uri = "https://media.invalid/b")
    private val c = a.copy(uri = "https://media.invalid/c")

    @Test fun hubOrderAndStorageAreIndependentOfLocalHistoryEvenForSameUri() {
        val hub1 = a.copy(routeSourceKind = RouteSourceKind.HUB)
        val hub2 = b.copy(routeSourceKind = RouteSourceKind.HUB)
        store.recordFailure(hub1)
        store.recordStable(hub2)
        assertTrue(prefs.all.isEmpty())
        val original = listOf(a, hub1, b, hub2, c)
        assertEquals(listOf(hub1, hub2, a, b, c), store.order(original))
        store.recordStable(b)
        store.recordFailure(a)
        assertEquals(listOf(hub1, hub2, b, c, a), store.order(original))
        val before = prefs.all
        store.recordStable(hub1)
        store.recordFailure(hub2)
        assertEquals(before, prefs.all)
    }

    @Test fun coolingPreferredLineReturnsAfterThirtyMinutesAndStableClearsOnlyItsOwnFailure() {
        val original = listOf(a, b, c)
        store.recordStable(b)
        assertEquals(listOf(b, a, c), store.order(original))
        store.recordFailure(b)
        now += 30 * 60_000L - 1
        assertEquals(listOf(a, c, b), store.order(original))
        now++
        assertEquals(listOf(b, a, c), store.order(original))
        store.recordFailure(a)
        store.recordFailure(b)
        assertEquals(listOf(c, a, b), store.order(original))
        store.recordStable(b)
        assertEquals(listOf(b, c, a), store.order(original))
    }

    @Test fun allFailuresPlaySoonestExpiringFirstWithStableTies() {
        store.recordFailure(c)
        now++
        store.recordFailure(b)
        store.recordFailure(a)
        val requests = listOf(a, b, c)
        assertEquals(listOf(c, a, b), store.order(requests))
        now += 30 * 60_000L
        assertEquals(requests, store.order(requests))
    }

    @Test fun persistedStateContainsOnlyDigestsChannelIdAndTiming() {
        store.recordFailure(a)
        store.recordStable(c)
        val raw = prefs.all.toString()
        listOf("https", "media.invalid", "X-Test", "header-value").forEach { assertFalse(raw.contains(it)) }
        assertTrue(raw.contains(SourcePlaybackProfileStore.fingerprint(a)))
        assertTrue(raw.contains(SourcePlaybackProfileStore.fingerprint(c)))
        val reopened = LocalRouteHealthStore(prefs) { now }
        assertEquals(listOf(c, b, a), reopened.order(listOf(a, b, c)))
        val differentHeader = c.copy(requestHeaders = emptyMap())
        assertEquals(listOf(b, differentHeader), reopened.order(listOf(b, differentHeader)))
    }

    @Test fun atMostSixteenRecentFailuresAreKeptPerChannel() {
        val routes = List(18) { a.copy(uri = "https://media.invalid/$it") }
        routes.forEach { now++; store.recordFailure(it) }
        val failures = JSONObject(prefs.getString("channel", null)!!).getJSONObject("failedUntilMs")
        assertEquals(16, failures.length())
        assertFalse(failures.has(SourcePlaybackProfileStore.fingerprint(routes[1])))
        assertTrue(failures.has(SourcePlaybackProfileStore.fingerprint(routes.last())))
        val reversed = routes.reversed()
        assertEquals(listOf(routes[1], routes[0]) + routes.drop(2), store.order(reversed))
    }

    @Test fun oldestUpdatedChannelEvictedAtTwoHundredAcrossRestarts() {
        repeat(200) { now++; store.recordStable(a.copy(channelId = "ch$it")) }
        now++
        store.recordFailure(a.copy(channelId = "ch0"))
        val reopened = LocalRouteHealthStore(prefs) { ++now }
        reopened.recordStable(a.copy(channelId = "ch200"))
        assertEquals(200, prefs.all.size)
        assertTrue(prefs.contains("ch0"))
        assertFalse(prefs.contains("ch1"))
        assertTrue(prefs.contains("ch200"))
    }
}
