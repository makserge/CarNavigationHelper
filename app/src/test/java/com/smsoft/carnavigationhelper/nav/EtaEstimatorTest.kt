package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.nav.events.EventKind
import com.smsoft.carnavigationhelper.nav.events.RoadDataFixtures
import com.smsoft.carnavigationhelper.nav.events.RoadEvent
import com.smsoft.carnavigationhelper.nav.events.RoadEventType
import com.smsoft.carnavigationhelper.nav.events.RouteEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ETA correction on the A3 Nuernberg-Wuerzburg route (107.5 km, 4700 s of the routing engine) and the speed limit overlay. */
class EtaEstimatorTest {
    private val total = 107_506.0
    private val routeSeconds = 4_699.735
    private val now = RoadDataFixtures.berlin("2026-11-26T09:45:00+01:00[Europe/Berlin]")

    // The motorway at the engine's fixed free-flow speed of 111 km/h, no posted limit
    private val motorway = listOf(SpeedLimitSegment(0.0, total, null, 111))

    private fun event(
        type: RoadEventType,
        displayType: String = "ROADWORKS",
        maxSpeed: Int? = null,
        delay: Int? = null,
        avgSpeed: Int? = null,
        kind: EventKind = EventKind.MAINLINE,
        blocked: Boolean = false,
        moving: Boolean = false,
    ) = RoadEvent(
        "x", type, "t", "", emptyList(), 0.0, 0.0, blocked, false, displayType = displayType, maxSpeedKmh = maxSpeed,
        delayMinutes = delay, averageSpeedKmh = avgSpeed, kind = kind, moving = moving,
    )

    private fun placed(e: RoadEvent, from: Double, to: Double) = RouteEvent(e, from, 0.0, to)

    @Test
    fun theRouteFixtureHasTheDocumentedTotals() {
        val summary = Json.parseToJsonElement(RoadDataFixtures.text("routes/a3_nuernberg_wuerzburg.json")).jsonObject["summary"]!!.jsonObject
        assertEquals(4_699.735, summary["time"]!!.jsonPrimitive.content.toDouble(), 0.01)
        assertEquals(107.506, summary["length"]!!.jsonPrimitive.content.toDouble(), 0.001)
    }

    @Test
    fun withoutEventsOrLimitsTheEstimateIsTheEnginesTime() {
        val e = EtaEstimator(total, routeSeconds)
        assertEquals(routeSeconds, e.estimate(0.0, routeSeconds, emptyList(), now).seconds, 1e-6)
        val withProfile = EtaEstimator(total, routeSeconds, motorway)
        assertEquals(3_000.0, withProfile.estimate(40_000.0, 3_000.0, emptyList(), now).seconds, 1e-6)
    }

    @Test
    fun twoRoadworksWithMaxEightyAddAboutTwoHundredSeconds() {
        val e = EtaEstimator(total, routeSeconds, motorway)
        val works = listOf(
            placed(event(RoadEventType.ROADWORKS, maxSpeed = 80), 20_000.0, 23_400.0), // 3.4 km
            placed(event(RoadEventType.ROADWORKS, maxSpeed = 80), 60_000.0, 72_500.0), // 12.5 km
        )
        val est = e.estimate(0.0, routeSeconds, works, now)
        assertEquals(routeSeconds + 201.0, est.seconds, 3.0)
        assertFalse(est.routeBlocked)
    }

    @Test
    fun movingCrewsCountHalfAndRampsOrClosedWindowsNotAtAll() {
        val e = EtaEstimator(total, routeSeconds, motorway)
        val full = e.estimate(0.0, routeSeconds, listOf(placed(event(RoadEventType.ROADWORKS, maxSpeed = 80), 60_000.0, 72_500.0)), now).seconds - routeSeconds
        val moving = e.estimate(0.0, routeSeconds, listOf(placed(event(RoadEventType.ROADWORKS, maxSpeed = 80, moving = true), 60_000.0, 72_500.0)), now).seconds - routeSeconds
        assertEquals(full / 2, moving, 0.5)
        val ramp = placed(event(RoadEventType.ROADWORKS, maxSpeed = 80, kind = EventKind.RAMP), 60_000.0, 72_500.0)
        assertEquals(routeSeconds, e.estimate(0.0, routeSeconds, listOf(ramp), now).seconds, 1e-6)
        // works without a stated limit and without closed lanes change nothing
        assertEquals(routeSeconds, e.estimate(0.0, routeSeconds, listOf(placed(event(RoadEventType.ROADWORKS), 60_000.0, 72_500.0)), now).seconds, 1e-6)
    }

    @Test
    fun aJamDelayIsWeightedByHowSoonTheCarReachesIt() {
        val e = EtaEstimator(total, routeSeconds, motorway)
        val jam = event(RoadEventType.WARNING, delay = 9)
        // 10 km ahead (about 7 min): full 9 min
        assertEquals(540.0, e.estimate(0.0, routeSeconds, listOf(placed(jam, 10_000.0, 12_000.0)), now).seconds - routeSeconds, 0.5)
        // 55 km ahead (about 40 min): half
        assertEquals(270.0, e.estimate(0.0, routeSeconds, listOf(placed(jam, 55_000.0, 57_000.0)), now).seconds - routeSeconds, 0.5)
        // 100 km ahead (over an hour): a quarter
        assertEquals(135.0, e.estimate(0.0, routeSeconds, listOf(placed(jam, 100_000.0, 102_000.0)), now).seconds - routeSeconds, 0.5)
        // a jam behind the car is gone
        assertEquals(0.0, e.estimate(30_000.0, 3_000.0, listOf(placed(jam, 10_000.0, 12_000.0)), now).seconds - 3_000.0, 1e-6)
    }

    @Test
    fun aJamWithoutDelayUsesItsAverageSpeedAndAMainlineClosureIsOnlyFlagged() {
        val e = EtaEstimator(total, routeSeconds, motorway)
        val jam = event(RoadEventType.WARNING, avgSpeed = 10)
        // 2 km at 10 km/h instead of 111 km/h
        val expected = 2_000.0 * (3.6 / 10.0 - 3.6 / 111.0)
        assertEquals(expected, e.estimate(0.0, routeSeconds, listOf(placed(jam, 10_000.0, 12_000.0)), now).seconds - routeSeconds, 1.0)
        val closure = placed(event(RoadEventType.CLOSURE, displayType = "CLOSURE", blocked = true), 10_000.0, 12_000.0)
        val est = e.estimate(0.0, routeSeconds, listOf(closure), now)
        assertTrue(est.routeBlocked)
        assertEquals(routeSeconds, est.seconds, 1e-6)
    }

    @Test
    fun aLowerLimitThanTheFreeFlowSpeedCostsTime() {
        val seg = listOf(SpeedLimitSegment(0.0, 10_000.0, 100, 111), SpeedLimitSegment(10_000.0, total, null, 111))
        val e = EtaEstimator(total, routeSeconds, seg)
        // 10 km at 95 km/h instead of 111 km/h
        assertEquals(10_000.0 * (3.6 / 95.0 - 3.6 / 111.0), e.estimate(0.0, routeSeconds, emptyList(), now).seconds - routeSeconds, 0.5)
        // a limit above the free flow speed changes nothing
        val high = EtaEstimator(total, routeSeconds, listOf(SpeedLimitSegment(0.0, total, 130, 111)))
        assertEquals(routeSeconds, high.estimate(0.0, routeSeconds, emptyList(), now).seconds, 1e-6)
    }

    @Test
    fun aDriverTenPercentSlowerForFifteenMinutesStretchesTheRemainingTimeBySevenPercent() {
        val e = EtaEstimator(total, routeSeconds, motorway)
        var t = now
        var pos = 0.0
        val slow = 111.0 / 3.6 * 0.9
        repeat(31) {
            e.onFix(t, pos, slow)
            t += 30_000L
            pos += slow * 30.0
        }
        // time ratio 1/0.9 = 1.111, shrunk with the weight 0.7: 1.078
        assertEquals(1.0 + 0.7 * (1.0 / 0.9 - 1.0), e.speedFactor(), 0.002)
        val est = e.estimate(pos, 3_000.0, emptyList(), t)
        assertEquals(3_000.0 * e.speedFactor(), est.seconds, 1.0)
    }

    @Test
    fun theSpeedFactorIsClampedNeedsDataAndIgnoresStops() {
        val e = EtaEstimator(total, routeSeconds, motorway)
        assertEquals(1.0, e.speedFactor(), 0.0)
        // standing still and crawling are not counted
        for (i in 0 until 40) e.onFix(now + i * 30_000L, 0.0, if (i % 2 == 0) 0.0 else 5.0)
        assertEquals(1.0, e.speedFactor(), 0.0)
        // far too slow: clamped at 1.15
        val s = EtaEstimator(total, routeSeconds, motorway)
        for (i in 0 until 40) s.onFix(now + i * 30_000L, 0.0, 31.0 / 3.6)
        assertEquals(1.15, s.speedFactor(), 1e-9)
        // the factor fades out over the distance: a very long remaining time is stretched less than proportionally
        val k = s.speedFactor()
        val long = s.estimate(0.0, 4 * 3600.0, emptyList(), now + 40 * 30_000L).seconds
        assertTrue(long < 4 * 3600.0 * k)
        assertTrue(long > 4 * 3600.0)
    }

    @Test
    fun theLimitOverlayPutsTheRoadworksLimitOverTheStretchOnly() {
        val base = listOf(SpeedLimitSegment(0.0, 10_000.0, null, 111))
        val night = event(RoadEventType.ROADWORKS, maxSpeed = 80)
        val ev = listOf(placed(night, 2_000.0, 5_000.0))
        val out = SpeedLimits.overlay(base, ev, now)
        assertEquals(null, SpeedLimits.limitAt(out, 1_000.0))
        assertEquals(80, SpeedLimits.limitAt(out, 3_000.0))
        assertEquals(null, SpeedLimits.limitAt(out, 6_000.0))
        assertEquals(80, out.first { it.startMeters == 2_000.0 }.freeFlowKmh)
        // the lower of the map limit and the works limit counts
        val map = listOf(SpeedLimitSegment(0.0, 10_000.0, 60, 111))
        assertEquals(60, SpeedLimits.limitAt(SpeedLimits.overlay(map, ev, now), 3_000.0))
        // events that are not active or are ramp works leave it alone
        val future = placed(night.copy(future = true), 2_000.0, 5_000.0)
        val ramp = placed(night.copy(kind = EventKind.RAMP), 2_000.0, 5_000.0)
        assertEquals(base, SpeedLimits.overlay(base, listOf(future, ramp), now))
    }

    @Test
    fun theTraceAttributesFixtureKeepsTheFreeFlowSpeedWhereTheLimitIsUnlimited() {
        val segments = SpeedLimits.parse(RoadDataFixtures.text("valhalla/trace_attributes_a3_nuernberg_wuerzburg_first60edges_plus_motorway.json"))
        assertTrue(segments.isNotEmpty())
        // "unlimited" gives no limit but the motorway speed stays for the ETA
        assertTrue(segments.any { it.limitKmh == null && it.freeFlowKmh == 111 })
        assertTrue(segments.any { it.freeFlowKmh == 45 || it.freeFlowKmh == 90 })
        assertTrue(segments.any { it.limitKmh == 30 })
        // and the request asks for it
        val request = SpeedLimits.requestJson(listOf(RoutePoint(49.0, 11.0), RoutePoint(49.1, 11.1)))!!
        assertTrue(request.contains("edge.speed\""))
    }
}
