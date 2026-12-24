package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.trips.FileTripJournal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ActiveTripStoreTest {
    @get:Rule
    val folder = TemporaryFolder()
    private var now = 1_000_000_000L
    private val file get() = File(folder.root, "trip.json")
    private fun store() = ActiveTripStore(FileTripJournal(file) { it.run() }) { now }
    private val far = RoutePoint(48.0, 11.0)
    private val hour = 3_600_000L

    @Test
    fun aTripSurvivesTheProcessAndIsGoneAfterClear() {
        store().save(SavedTrip(49.0, 11.0, ev = true, name = "Köln", mode = "CHEAPEST", socFrac = 0.4))
        val back = store().load()!!
        assertEquals(SavedTrip(49.0, 11.0, true, false, "Köln", "CHEAPEST", 0.4, now, 0), back)
        store().clear()
        assertNull(store().load())
    }

    @Test
    fun aDamagedFileIsNoTrip() {
        file.writeText("{\"lat\":49.0,")
        assertNull(store().load())
        file.writeText("{\"lat\":490.0,\"lon\":11.0}")
        assertNull(store().load())
    }

    @Test
    fun onlyARecentTripIsTakenUp() {
        val route = SavedTrip(49.0, 11.0, savedAtMs = now)
        val driving = route.copy(ev = true)
        val charging = driving.copy(atStop = true)
        fun ok(t: SavedTrip, ageMs: Long) = TripResume.worthTrying(t, now + ageMs) && TripResume.valid(t, now + ageMs, far)
        assertTrue(ok(route, hour / 2))
        assertFalse(ok(route, 2 * hour))
        assertTrue(ok(driving, hour))
        assertFalse(ok(driving, 3 * hour))
        assertTrue(ok(charging, 8 * hour))
        assertFalse(ok(charging, 48 * hour))
    }

    @Test
    fun aClockInThePastIsDecidedByThePositionTime() {
        val t = SavedTrip(49.0, 11.0, savedAtMs = now)
        now = 0 // no battery clock: the box starts in the past
        val s = store()
        assertTrue(TripResume.worthTrying(t, s.nowMs()))
        assertFalse(TripResume.valid(t, s.nowMs(), far))
        s.noteFixTime(t.savedAtMs + 60_000)
        assertTrue(TripResume.valid(t, s.nowMs(), far))
        s.noteFixTime(t.savedAtMs + 72 * hour)
        assertFalse(TripResume.valid(t, s.nowMs(), far))
    }

    @Test
    fun nearTheDestinationTheTripIsOver() {
        val t = SavedTrip(49.0, 11.0, savedAtMs = now)
        assertFalse(TripResume.valid(t, now, RoutePoint(49.001, 11.0)))
    }

    @Test
    fun aTripThatNeverRunsWellIsGivenUp() {
        store().save(SavedTrip(49.0, 11.0))
        repeat(TripResume.MAX_ATTEMPTS) {
            val s = store()
            val t = s.load()!!
            assertTrue(TripResume.worthTrying(t, now))
            s.beginResume(t)
            s.save(t) // saved again right after the restore: still counted
        }
        assertFalse(TripResume.worthTrying(store().load()!!, now))
        val s = store()
        s.beginResume(s.load()!!)
        s.confirmResume()
        assertEquals(0, store().load()!!.attempts)
    }

    @Test
    fun plainGpsFillsInWhileTheFusedProviderIsSilent() {
        val a = FixArbiter(0)
        assertFalse(a.useGps(1_000))
        assertTrue(a.useGps(3_000))
        a.onFused(4_000)
        assertFalse(a.useGps(5_000))
        assertFalse(a.requestAgain(23_000))
        assertTrue(a.requestAgain(24_000))
        a.onRequested(24_000)
        assertFalse(a.requestAgain(30_000))
        assertTrue(a.useGps(30_000))
    }
}
