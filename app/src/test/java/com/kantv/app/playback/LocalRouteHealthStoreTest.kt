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

    private val hub1 = a.copy(routeSourceKind = RouteSourceKind.HUB, hubUrlKey = "1".repeat(40))
    private val hub2 = b.copy(routeSourceKind = RouteSourceKind.HUB, hubUrlKey = "2".repeat(40))

    @Test fun hubFailureSurvivesSignedUrlRotationButExpiresAtFifteenMinutes() {
        store.recordFailure(hub1)
        val rotated = hub1.copy(uri = "https://media.invalid/renewed", requestHeaders = emptyMap())
        val original = listOf(rotated, hub2)
        val reopened = LocalRouteHealthStore(prefs) { now }
        now += 15 * 60_000L - 1
        assertEquals(original.reversed(), reopened.order(original))
        val otherChannel = original.map { it.copy(channelId = "other") }
        assertEquals(otherChannel, reopened.order(otherChannel))
        assertEquals(listOf(hub2, hub1), reopened.order(listOf(hub2, hub1)))
        val raw = prefs.all.toString()
        assertFalse(raw.contains(hub1.hubUrlKey!!))
        assertFalse(raw.contains("media.invalid"))
        assertFalse(raw.contains("header-value"))
        now++
        assertEquals(original, reopened.order(original))
    }

    @Test fun hubStableOnlyClearsItsOwnCooldownAndPreservesLocalPreference() {
        store.recordStable(hub2)
        assertTrue(prefs.all.isEmpty())
        val original = listOf(a, hub1, b, hub2, c)
        store.recordStable(b)
        store.recordFailure(hub1)
        assertEquals(listOf(hub2, b, a, c, hub1), store.order(original))
        store.recordFailure(hub2)
        store.recordStable(hub2)
        assertEquals(listOf(hub2, b, a, c, hub1), store.order(original))
        store.recordStable(hub1)
        store.recordStable(hub2)
        assertEquals(listOf(hub1, hub2, b, a, c), store.order(original))
        val state = JSONObject(prefs.getString("channel", null)!!)
        assertEquals(LocalRouteHealthPolicy.sourceFingerprint(b), state.getString("preferredFingerprint"))
    }

    @Test fun hubWithoutKeyUsesOriginalFingerprintAndNeverPromotes() {
        val first = hub1.copy(hubUrlKey = null)
        val second = hub2.copy(hubUrlKey = "")
        store.recordFailure(first)
        assertEquals(listOf(second, first), store.order(listOf(first, second)))
        val changed = first.copy(requestHeaders = emptyMap())
        assertEquals(listOf(changed, second), store.order(listOf(changed, second)))
        store.recordStable(first)
        store.recordStable(second)
        assertEquals(listOf(first, second), store.order(listOf(first, second)))
        assertFalse(JSONObject(prefs.getString("channel", null)!!).has("preferredFingerprint"))
    }

    @Test fun mixedCoolingLinesUseEarliestExpiryAndKeepTheOnlyCandidate() {
        store.recordFailure(a)
        now++
        store.recordFailure(hub2)
        now++
        store.recordFailure(hub1)
        val routes = listOf(hub1, hub2, a)
        assertEquals(listOf(hub2, hub1, a), store.order(routes))
        assertEquals(listOf(hub1), store.order(listOf(hub1)))
        now += 15 * 60_000L
        assertEquals(routes, store.order(routes))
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
        assertTrue(raw.contains(LocalRouteHealthPolicy.sourceFingerprint(a)))
        assertTrue(raw.contains(LocalRouteHealthPolicy.sourceFingerprint(c)))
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
        assertFalse(failures.has(LocalRouteHealthPolicy.sourceFingerprint(routes[1])))
        assertTrue(failures.has(LocalRouteHealthPolicy.sourceFingerprint(routes.last())))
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
