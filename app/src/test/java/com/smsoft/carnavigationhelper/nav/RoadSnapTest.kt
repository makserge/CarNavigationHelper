package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RoadSnapTest {
    private val lat = 49.0
    private val lon = 12.0
    private fun mLat(m: Double) = m / 110_540.0
    private fun mLon(m: Double) = m / (111_320.0 * Math.cos(Math.toRadians(lat)))

    private fun northRoadAt(eastM: Double) =
        listOf(RoutePoint(lat - mLat(200.0), lon + mLon(eastM)), RoutePoint(lat + mLat(200.0), lon + mLon(eastM)))

    // An east-west road through the fix
    private val eastRoad = listOf(RoutePoint(lat, lon - mLon(200.0)), RoutePoint(lat, lon + mLon(200.0)))

    @Test
    fun snapsToTheRoadTheCarFollowsAndTakesItsDirection() {
        val s = RoadSnap.snap(lat, lon, 5f, 12f, 8f, listOf(northRoadAt(10.0)))!!
        assertEquals(10.0, s.distanceM, 0.3)
        assertEquals(0.0, s.bearingDeg, 0.5)
        assertEquals(lon + mLon(10.0), s.point.lon, 1e-7)
        assertEquals(lat, s.point.lat, 1e-6)
    }

    @Test
    fun theDirectionIsTheOneOfTheCarNotOfTheDrawnLine() {
        val south = RoadSnap.snap(lat, lon, 175f, 12f, 8f, listOf(northRoadAt(10.0)))!!
        assertEquals(180.0, south.bearingDeg, 0.5)
    }

    @Test
    fun aRoadAcrossTheDirectionOfTravelIsNotTheOneTheCarIsOn() {
        // Heading north: the east-west road through the fix is rejected (90 degrees), the north-south one 10 m away wins
        val s = RoadSnap.snap(lat, lon, 0f, 15f, 8f, listOf(eastRoad, northRoadAt(10.0)))!!
        assertEquals(0.0, s.bearingDeg, 0.5)
        assertEquals(10.0, s.distanceM, 0.3)
        // Only the crossing road: nothing fits, the raw fix stays
        assertNull(RoadSnap.snap(lat, lon, 0f, 15f, 8f, listOf(eastRoad)))
    }

    @Test
    fun theNearerOfTwoParallelRoadsWins() {
        val s = RoadSnap.snap(lat, lon, 20f, 15f, 8f, listOf(northRoadAt(-12.0), northRoadAt(10.0)))!!
        assertEquals(10.0, s.distanceM, 0.3)
    }

    @Test
    fun noSnapWhenSlowWithoutSpeedTooFarOrWithoutRoads() {
        assertNull(RoadSnap.snap(lat, lon, 0f, 1f, 8f, listOf(northRoadAt(10.0))))
        assertNull(RoadSnap.snap(lat, lon, 0f, null, 8f, listOf(northRoadAt(10.0))))
        assertNull(RoadSnap.snap(lat, lon, 0f, 15f, 8f, emptyList()))
        assertNull(RoadSnap.snap(lat, lon, 0f, 15f, 8f, listOf(northRoadAt(60.0))))
    }

    @Test
    fun withoutABearingTheNearestRoadIsTaken() {
        val s = RoadSnap.snap(lat, lon, null, 15f, 8f, listOf(northRoadAt(-12.0), eastRoad))
        assertNotNull(s)
        assertEquals(0.0, s!!.distanceM, 0.3)
    }

    @Test
    fun theSearchRadiusGrowsWithTheFixErrorButIsCapped() {
        assertNull(RoadSnap.snap(lat, lon, 0f, 15f, 5f, listOf(northRoadAt(25.0))))
        assertNotNull(RoadSnap.snap(lat, lon, 0f, 15f, 20f, listOf(northRoadAt(25.0))))
        assertNull(RoadSnap.snap(lat, lon, 0f, 15f, 100f, listOf(northRoadAt(40.0))))
    }
}
