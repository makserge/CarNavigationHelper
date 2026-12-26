package com.smsoft.carnavigationhelper.trips

import com.smsoft.carnavigationhelper.nav.LocationFix
import com.smsoft.carnavigationhelper.nav.Polyline
import com.smsoft.carnavigationhelper.nav.RoutePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TripRecorderTest {
    private val t0 = 1_700_000_000_000L
    private val metersPerDegree = 111_195.0

    private class MemoryJournal : TripJournal {
        var text: String? = null
        var writes = 0
        override fun write(text: String) {
            this.text = text
            writes++
        }
        override fun read() = text
        override fun clear() {
            text = null
        }
    }

    private class FakeEnergy(var now: EnergySnapshot?) : TripEnergySource {
        var end: EnergySnapshot? = null
        override fun snapshot() = now
        override fun endSnapshot() = end ?: now
    }

    private fun fix(sec: Int, meters: Double, accuracy: Float? = 5f, lon: Double = 10.0) =
        LocationFix(RoutePoint(48.0 + meters / metersPerDegree, lon), 20f, t0 + sec * 1000L, accuracy)

    /** Drives north at [speed] m/s for [seconds] seconds, one fix per second. */
    private fun drive(r: TripRecorder, seconds: Int, speed: Double = 20.0, from: Int = 0) {
        for (s in 0..seconds) r.onFix(fix(from + s, s * speed))
    }

    @Test
    fun distanceTimeAndCoordinates() {
        var result: Trip? = null
        val r = TripRecorder(newId = { "6f1c2d3e-0000-4000-8000-000000000001" }, onTrip = { result = it })
        r.begin()
        drive(r, 100)
        val trip = r.finish()
        assertNotNull(trip)
        assertEquals(trip, result)
        assertEquals(2000.0, trip!!.distanceM, 20.0)
        assertEquals(100L, trip.durationS)
        assertEquals(t0, trip.startedAtMs)
        assertEquals(t0 + 100_000, trip.endedAtMs)
        assertEquals(48.0, trip.startLat, 1e-9)
        assertEquals(48.0 + 2000 / metersPerDegree, trip.endLat, 1e-4)
        assertNull(trip.energyKwh)
        assertNull(trip.socStart)
        assertNull(trip.avgConsumptionKwhPer100Km)
        val shape = Polyline.decode(trip.shape!!)
        // a point at least every 25 m (every second fix at 20 m steps)
        assertTrue(shape.size in 45..90)
    }

    @Test
    fun poorAccuracyIsIgnored() {
        val r = TripRecorder()
        r.begin()
        r.onFix(fix(0, 0.0))
        // wildly wrong and inaccurate: ignored, not even counted as a jump
        r.onFix(LocationFix(RoutePoint(48.5, 10.0), 0f, t0 + 1000, 500f))
        for (s in 1..60) r.onFix(fix(s, s * 20.0))
        val trip = r.finish()!!
        assertEquals(1200.0, trip.distanceM, 15.0)
    }

    @Test
    fun jumpsAreIgnored() {
        val r = TripRecorder()
        r.begin()
        for (s in 0..30) r.onFix(fix(s, s * 20.0))
        // 10 km away one second later: 10 km/s
        r.onFix(fix(31, 10_000.0))
        for (s in 32..70) r.onFix(fix(s, s * 20.0))
        val trip = r.finish()!!
        assertEquals(1400.0, trip.distanceM, 20.0)
    }

    @Test
    fun repeatedJumpsMoveTheBaselineWithoutAddingDistance() {
        val r = TripRecorder()
        r.begin()
        for (s in 0..30) r.onFix(fix(s, s * 20.0))
        // really teleported (for example a bad first fix): after five fixes the new place is accepted
        for (s in 31..80) r.onFix(fix(s, 50_000.0 + (s - 31) * 20.0))
        val trip = r.finish()!!
        // 600 m before, then roughly 45 * 20 m after the baseline moved, never the 50 km
        assertTrue(trip.distanceM < 2000.0)
    }

    @Test
    fun shortTripsAreDropped() {
        var delivered = 0
        val r = TripRecorder(onTrip = { delivered++ })
        // 200 m
        r.begin()
        for (s in 0..100) r.onFix(fix(s, s * 2.0))
        assertNull(r.finish())
        // 870 m but only 29 seconds
        r.begin()
        for (s in 0..29) r.onFix(fix(s, s * 30.0))
        assertNull(r.finish())
        // no fixes at all
        r.begin()
        assertNull(r.finish())
        assertEquals(0, delivered)
        // not recording: nothing happens
        assertNull(r.finish())
    }

    @Test
    fun shapeIsLimitedTo2000Points() {
        val r = TripRecorder()
        r.begin()
        // 7000 s at 30 m/s: 210 km, 8400 points at 25 m
        for (s in 0..7000) r.onFix(fix(s, s * 30.0))
        val trip = r.finish()!!
        val shape = Polyline.decode(trip.shape!!)
        assertEquals(2000, shape.size)
        assertEquals(48.0, shape.first().lat, 1e-5)
        assertEquals(trip.endLat, shape.last().lat, 1e-5)
    }

    @Test
    fun journalIsWrittenEveryThirtySecondsAndRecovered() {
        val journal = MemoryJournal()
        val r = TripRecorder(journal = journal, newId = { "6f1c2d3e-0000-4000-8000-000000000002" })
        r.begin()
        for (s in 0..95) r.onFix(fix(s, s * 20.0))
        // at 30, 60 and 90 seconds
        assertEquals(3, journal.writes)
        // killed here: the next start finishes the trip at the last journaled fix (90 s)
        val trip = TripRecorder.recover(journal)
        assertNotNull(trip)
        assertEquals("6f1c2d3e-0000-4000-8000-000000000002", trip!!.id)
        assertEquals(90L, trip.durationS)
        assertEquals(1800.0, trip.distanceM, 20.0)
        assertNotNull(trip.shape)
        // The journal stays until the trip is stored: the host clears it with clearIfTrip
        assertNotNull(journal.read())
        journal.clearIfTrip(trip.id)
        assertNull(journal.read())
        assertNull(TripRecorder.recover(journal))
    }

    @Test
    fun journalStaysAfterFinishUntilTheTripIsStored() {
        val journal = MemoryJournal()
        val r = TripRecorder(journal = journal)
        r.begin()
        drive(r, 100)
        assertNotNull(journal.text)
        val trip = r.finish()
        assertNotNull(trip)
        assertNotNull(journal.text)
        // another trip's id does not clear it
        journal.clearIfTrip("00000000-0000-4000-8000-0000000000ff")
        assertNotNull(journal.text)
        journal.clearIfTrip(trip!!.id)
        assertNull(journal.text)
    }

    @Test
    fun journalOfATooShortTripIsClearedOnFinish() {
        val journal = MemoryJournal()
        val r = TripRecorder(journal = journal)
        r.begin()
        drive(r, 40, speed = 1.0)
        journal.write("old")
        assertNull(r.finish())
        assertNull(journal.text)
    }

    @Test
    fun brokenJournalIsIgnored() {
        val journal = MemoryJournal().apply { text = "{not json" }
        assertNull(TripRecorder.recover(journal))
        assertNull(journal.text)
    }

    @Test
    fun energyFromSnapshots() {
        val energy = FakeEnergy(EnergySnapshot(socPercent = 80.0, energyCounterKwh = 100.0, outsideTempC = 10.0))
        val r = TripRecorder(energy = energy)
        r.begin()
        for (s in 0..200) r.onFix(fix(s, s * 25.0))
        energy.now = EnergySnapshot(socPercent = 75.0, energyCounterKwh = 101.0, outsideTempC = 12.0)
        val trip = r.finish()!!
        assertEquals(80.0, trip.socStart!!, 1e-9)
        assertEquals(75.0, trip.socEnd!!, 1e-9)
        assertEquals(1.0, trip.energyKwh!!, 1e-9)
        assertEquals(11.0, trip.extTempC!!, 1e-9)
        // 1 kWh over about 5 km
        assertEquals(1.0 / (trip.distanceM / 1000.0) * 100.0, trip.avgConsumptionKwhPer100Km!!, 1e-6)
        assertEquals(20.0, trip.avgConsumptionKwhPer100Km!!, 0.5)
    }

    @Test
    fun odometerDistanceIsPreferredAndMissingDataStaysNull() {
        val energy = FakeEnergy(EnergySnapshot(odometerKm = 1000.0))
        val r = TripRecorder(energy = energy)
        r.begin()
        for (s in 0..200) r.onFix(fix(s, s * 25.0))
        energy.now = EnergySnapshot(odometerKm = 1005.5)
        val trip = r.finish()!!
        assertEquals(5500.0, trip.distanceM, 1e-6)
        assertNull(trip.socStart)
        assertNull(trip.socEnd)
        assertNull(trip.energyKwh)
        assertNull(trip.avgConsumptionKwhPer100Km)
        assertNull(trip.extTempC)
    }

    @Test
    fun implausibleEnergyIsLeftOut() {
        val energy = FakeEnergy(EnergySnapshot(socPercent = 180.0, energyCounterKwh = 0.0))
        val r = TripRecorder(energy = energy)
        r.begin()
        drive(r, 100)
        energy.now = EnergySnapshot(socPercent = 150.0, energyCounterKwh = 5000.0)
        val trip = r.finish()!!
        assertNull(trip.socStart)
        assertNull(trip.socEnd)
        assertNull(trip.energyKwh)
        assertNull(trip.avgConsumptionKwhPer100Km)
        assertNull(TripSerializer.validate(trip))
    }

    @Test
    fun aTripEndedWithoutLiveDataTakesTheLastKnownEndValuesAndFlagsThemAsEstimated() {
        val energy = FakeEnergy(EnergySnapshot(socPercent = 80.0, odometerKm = 1000.0, batteryKwh = 58.0))
        val r = TripRecorder(energy = energy)
        r.begin()
        for (s in 0..200) r.onFix(fix(s, s * 25.0))
        energy.now = null                                              // unfocused: nothing live
        energy.end = EnergySnapshot(socPercent = 70.0, odometerKm = 1005.0, batteryKwh = 58.0, estimatedAgeMs = 7 * 60_000L)
        val trip = r.finish()!!
        assertEquals(70.0, trip.socEnd!!, 1e-9)
        assertEquals(5000.0, trip.distanceM, 1e-6)                     // odometer difference
        assertEquals(10.0 / 100.0 * 58.0, trip.energyKwh!!, 1e-9)
        assertTrue(trip.endEstimated)
        assertEquals(420L, trip.endEstimateAgeS)
    }

    private fun assertNoEnergy(trip: Trip) {
        assertNull(trip.energyKwh)
        assertNull(trip.avgConsumptionKwhPer100Km)
    }

    @Test
    fun chargingWhileStandingLeavesOutEnergyButKeepsSoc() {
        val journal = MemoryJournal()
        val energy = FakeEnergy(EnergySnapshot(socPercent = 40.0, energyCounterKwh = 100.0))
        val r = TripRecorder(energy = energy, journal = journal)
        r.begin()
        for (s in 0..100) r.onFix(fix(s, s * 20.0))
        energy.now = EnergySnapshot(socPercent = 39.0, energyCounterKwh = 101.0, charging = true)
        // Standing (below MIN_STEP_M) with poor accuracy: both filtered, the sample still happens and is journaled
        for (s in 101..130) r.onFix(fix(s, 2000.0, accuracy = 500f))
        assertTrue(journal.text!!.contains("\"charged\":true"))
        energy.now = EnergySnapshot(socPercent = 70.0, energyCounterKwh = 71.0)
        for (s in 131..200) r.onFix(fix(s, 2000.0 + (s - 130) * 20.0))
        val trip = r.finish()!!
        assertNoEnergy(trip)
        assertEquals(40.0, trip.socStart!!, 1e-9)
        assertEquals(70.0, trip.socEnd!!, 1e-9)
    }

    @Test
    fun aSlowSocRiseWhileStandingCountsAsCharging() {
        val energy = FakeEnergy(EnergySnapshot(socPercent = 40.0, odometerKm = 1000.0, batteryKwh = 58.0))
        val r = TripRecorder(energy = energy)
        r.begin()
        for (s in 0..100) r.onFix(fix(s, s * 20.0))
        for (s in 101..200) {
            energy.now = EnergySnapshot(socPercent = 40.0 + (s - 100) * 0.03, odometerKm = 1002.0, batteryKwh = 58.0)
            r.onFix(fix(s, 2000.0))
        }
        energy.now = EnergySnapshot(socPercent = 38.0, odometerKm = 1005.0, batteryKwh = 58.0)
        assertNoEnergy(r.finish()!!)
    }

    @Test
    fun aSocRiseSeenOnlyAtTheEstimatedEndCountsAsCharging() {
        val energy = FakeEnergy(EnergySnapshot(socPercent = 40.0, odometerKm = 1000.0, batteryKwh = 58.0))
        val r = TripRecorder(energy = energy)
        r.begin()
        for (s in 0..100) r.onFix(fix(s, s * 20.0))
        energy.now = EnergySnapshot(socPercent = 38.0, odometerKm = 1002.0, batteryKwh = 58.0)
        for (s in 101..120) r.onFix(fix(s, 2000.0))
        energy.now = null
        energy.end = EnergySnapshot(socPercent = 60.0, odometerKm = 1002.0, batteryKwh = 58.0, estimatedAgeMs = 60_000L)
        val trip = r.finish()!!
        assertNoEnergy(trip)
        assertEquals(60.0, trip.socEnd!!, 1e-9)
        assertTrue(trip.endEstimated)
    }

    @Test
    fun regenerationOnADescentIsNotCharging() {
        val energy = FakeEnergy(EnergySnapshot(socPercent = 50.0, odometerKm = 1000.0, batteryKwh = 58.0))
        val r = TripRecorder(energy = energy)
        r.begin()
        // 8 km downhill, 1 % of SOC gained per 2 km
        for (s in 0..400) {
            energy.now = EnergySnapshot(socPercent = 50.0 + s / 100, odometerKm = 1000.0 + s / 50, batteryKwh = 58.0)
            r.onFix(fix(s, s * 20.0))
        }
        assertEquals(-4.0 / 100.0 * 58.0, r.finish()!!.energyKwh!!, 1e-9)
    }

    @Test
    fun aRecoveredTripKeepsTheChargedFlagAndOldJournalsHaveNone() {
        val journal = MemoryJournal()
        val energy = FakeEnergy(EnergySnapshot(charging = true))
        val r = TripRecorder(energy = energy, journal = journal)
        r.begin()
        for (s in 0..95) r.onFix(fix(s, s * 20.0))
        assertTrue(journal.text!!.contains("\"charged\":true"))
        assertNotNull(TripRecorder.recover(journal))
        val old = """{"id":"a","startMs":0,"lastMs":1,"startLat":48.0,"startLon":10.0,"endLat":48.0,"endLon":10.0,"distanceM":1.0,"shape":null}"""
        assertEquals(false, kotlinx.serialization.json.Json.decodeFromString(OpenTrip.serializer(), old).charged)
    }

    @Test
    fun aLiveEndIsNotFlagged() {
        val energy = FakeEnergy(EnergySnapshot(socPercent = 80.0))
        val r = TripRecorder(energy = energy)
        r.begin()
        for (s in 0..200) r.onFix(fix(s, s * 25.0))
        energy.now = EnergySnapshot(socPercent = 75.0)
        val trip = r.finish()!!
        assertEquals(false, trip.endEstimated)
        assertNull(trip.endEstimateAgeS)
    }
}
