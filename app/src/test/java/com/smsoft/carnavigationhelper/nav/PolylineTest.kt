package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PolylineTest {
    @Test
    fun decodesTheKnownPrecision5Example() {
        // The example from the polyline format description
        val points = Polyline.decode("_p~iF~ps|U_ulLnnqC_mqNvxq`@", precision = 5)
        assertEquals(3, points.size)
        assertEquals(38.5, points[0].lat, 1e-9)
        assertEquals(-120.2, points[0].lon, 1e-9)
        assertEquals(40.7, points[1].lat, 1e-9)
        assertEquals(-120.95, points[1].lon, 1e-9)
        assertEquals(43.252, points[2].lat, 1e-9)
        assertEquals(-126.453, points[2].lon, 1e-9)
    }

    @Test
    fun encodeAndDecodeRoundTripAtPrecision6() {
        val points = listOf(
            RoutePoint(49.013412, 12.101634),
            RoutePoint(49.013499, 12.101701),
            RoutePoint(-33.868820, 151.209290),
            RoutePoint(0.0, 0.0),
            RoutePoint(-0.000001, -179.999999),
        )
        val back = Polyline.decode(Polyline.encode(points))
        assertEquals(points.size, back.size)
        for (i in points.indices) {
            assertEquals(points[i].lat, back[i].lat, 1e-9)
            assertEquals(points[i].lon, back[i].lon, 1e-9)
        }
    }

    @Test
    fun emptyStringGivesNoPoints() {
        assertTrue(Polyline.decode("").isEmpty())
    }

    @Test
    fun aCutStringDoesNotCrashAndKeepsTheCompletePoints() {
        val full = Polyline.encode(listOf(RoutePoint(49.0, 12.0), RoutePoint(49.1, 12.1)))
        val cut = full.dropLast(3)
        val points = Polyline.decode(cut)
        assertTrue(points.size <= 2)
        assertEquals(49.0, points.first().lat, 1e-9)
    }

    @Test
    fun distanceBetweenTwoCitiesIsAboutRight() {
        // Regensburg to Amberg is about 55 km in a straight line
        val d = RoutePoint(49.0134, 12.1016).distanceTo(RoutePoint(49.4425, 11.8628))
        assertTrue(d in 50_000.0..60_000.0)
    }
}
