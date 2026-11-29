package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.RoutePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EventFilterTest {

    /** A straight route north from 49.0, 11.0: 101 points, 0.001 degrees (111.2 m) apart, 11.1 km long. */
    private val shape = (0..100).map { RoutePoint(49.0 + it * 0.001, 11.0) }

    private fun event(id: String, lat: Double, lon: Double = 11.0, future: Boolean = false) =
        RoadEvent(id, RoadEventType.WARNING, id, "", emptyList(), lat, lon, false, future)

    @Test
    fun distanceAlongRouteAndSorting() {
        val events = listOf(event("far", 49.08), event("near", 49.02), event("mid", 49.05))
        val result = EventFilter.filter(events, shape, 0.0)
        assertEquals(listOf("near", "mid", "far"), result.map { it.event.identifier })
        assertEquals(2224.0, result[0].distanceAlongMeters, 5.0)
        assertEquals(5560.0, result[1].distanceAlongMeters, 5.0)
        assertEquals(0.0, result[1].offsetMeters, 1.0)
    }

    @Test
    fun keepsOnlyPointEventsWithin40MetersOfTheLine() {
        // 0.0003 degrees of longitude at 49 N are about 22 m, 0.002 are about 146 m
        val events = listOf(event("beside", 49.05, 11.0003), event("farAside", 49.05, 11.002), event("online", 49.06))
        val result = EventFilter.filter(events, shape, 0.0)
        assertEquals(listOf("beside", "online"), result.map { it.event.identifier })
        assertEquals(22.0, result[0].offsetMeters, 3.0)
    }

    @Test
    fun dropsEventsBehindTheCar() {
        val events = listOf(event("behind", 49.02), event("ahead", 49.06))
        val result = EventFilter.filter(events, shape, 3000.0)
        assertEquals(listOf("ahead"), result.map { it.event.identifier })
    }

    @Test
    fun eventsBeforeStartOrAfterEndOutsideReachAreDropped() {
        val events = listOf(event("beforeStart", 48.99), event("afterEnd", 49.11), event("justAfterEnd", 49.1003))
        val result = EventFilter.filter(events, shape, 0.0)
        assertEquals(listOf("justAfterEnd"), result.map { it.event.identifier })
        assertEquals(11_120.0, result[0].distanceAlongMeters, 5.0)
    }

    @Test
    fun collapsesDuplicatesByIdentifier() {
        val events = listOf(event("same", 49.03), event("same", 49.03), event("other", 49.04), event("same", 49.07))
        val result = EventFilter.filter(events, shape, 0.0)
        assertEquals(listOf("same", "other"), result.map { it.event.identifier })
        assertEquals(3336.0, result[0].distanceAlongMeters, 5.0)
    }

    @Test
    fun futureEventsAreLeftOutUnlessAsked() {
        val events = listOf(event("now", 49.02), event("later", 49.03, future = true))
        assertEquals(listOf("now"), EventFilter.project(events, shape).map { it.event.identifier })
        assertEquals(2, EventFilter.project(events, shape, includeFuture = true).size)
    }

    @Test
    fun emptyInputsGiveEmptyResults() {
        assertTrue(EventFilter.filter(emptyList(), shape, 0.0).isEmpty())
        assertTrue(EventFilter.filter(listOf(event("a", 49.02)), emptyList(), 0.0).isEmpty())
        assertTrue(EventFilter.filter(listOf(event("a", 49.02)), listOf(RoutePoint(49.0, 11.0)), 0.0).isEmpty())
    }

    @Test
    fun routeThatTurnsUsesTheNearestPart() {
        // North 1.1 km, then east 1.1 km
        val l = (0..10).map { RoutePoint(49.0 + it * 0.001, 11.0) } +
            (1..10).map { RoutePoint(49.01, 11.0 + it * 0.0015) }
        val e = EventFilter.filter(listOf(event("onEast", 49.01, 11.009)), l, 0.0).single()
        assertEquals(1112.0 + 6 * 109.4, e.distanceAlongMeters, 10.0)
        assertEquals(0.0, e.offsetMeters, 1.0)
    }

    private fun geoEvent(id: String, points: List<RoutePoint>) =
        RoadEvent(id, RoadEventType.ROADWORKS, id, "", emptyList(), points.first().lat, points.first().lon, false, false, points)

    @Test
    fun longRouteWithManyEventsIsMatchedFast() {
        // 300 km straight north, 20000 shape points (15 m apart)
        val long = (0 until 20_000).map { RoutePoint(48.0 + it * 0.000135, 11.0) }
        val rnd = java.util.Random(7)
        val events = ArrayList<RoadEvent>()
        for (i in 0 until 400) {
            val start = rnd.nextInt(19_000)
            when (i % 4) {
                // along the route, 20 m aside, same direction, 1 to 6 km long
                0, 1 -> events += geoEvent("on$i", (start until start + 70 + rnd.nextInt(330)).map { RoutePoint(long[it].lat, 11.00015) })
                // the other carriageway: runs south
                2 -> events += geoEvent("opp$i", (start until start + 200).reversed().map { RoutePoint(long[it].lat, 11.00015) })
                // a point far away from the route
                else -> events += RoadEvent("far$i", RoadEventType.WARNING, "x", "", emptyList(), 48.0 + rnd.nextDouble() * 2.7, 12.5, false, false)
            }
        }
        EventFilter.project(events.take(20), long) // warm up
        val t0 = System.nanoTime()
        val result = EventFilter.project(events, long)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("took $ms ms", ms < 1000)
        assertEquals(200, result.size)
        assertTrue(result.all { it.event.identifier.startsWith("on") })
        assertEquals(result.sortedBy { it.distanceAlongMeters }, result)
    }

    @Test
    fun geometryIsThinnedToAtMostAFewSamples() {
        // 100 km geometry with 5000 points beside the route; still matched along its whole length
        val long = (0 until 7000).map { RoutePoint(48.0 + it * 0.000135, 11.0) }
        val e = geoEvent("long", (500 until 5500).map { RoutePoint(long[it].lat, 11.00015) })
        val r = EventFilter.project(listOf(e), long).single()
        assertEquals(500 * 15.0, r.distanceAlongMeters, 200.0)
        assertEquals(5499 * 15.0, r.endAlongMeters, 200.0)
    }

    @Test
    fun otherCarriagewayIsIgnoredButSameDirectionAndPointEventsStay() {
        val north = (0..40).map { RoutePoint(49.0 + it * 0.001, 11.00015) }
        val south = north.reversed()
        val result = EventFilter.project(
            listOf(geoEvent("same", north), geoEvent("against", south), event("point", 49.02)), shape,
        )
        assertEquals(setOf("same", "point"), result.map { it.event.identifier }.toSet())
    }

    @Test
    fun aCrossingRoadAtRightAngleTouchesTheRouteInOneSampleOnlyAndIsNotPlaced() {
        // A bridge over the route: west to east, 90 degrees from the route
        val cross = (-5..5).map { RoutePoint(49.05, 11.0 + it * 0.0003) }
        assertTrue(EventFilter.project(listOf(geoEvent("cross", cross)), shape).isEmpty())
    }

    @Test
    fun geometryEventAside100mIsDroppedButPointEventAt146mStays() {
        val aside = (0..10).map { RoutePoint(49.03 + it * 0.001, 11.0025) } // about 183 m aside
        assertTrue(EventFilter.project(listOf(geoEvent("aside", aside)), shape).isEmpty())
    }

    private fun placed(id: String, start: Double, end: Double = start) =
        RouteEvent(event(id, 49.0), start, 0.0, end)

    @Test
    fun theNextEventIsTheOneWhoseBeginningComesFirst() {
        val events = listOf(placed("long", 1_000.0, 26_000.0), placed("site", 18_000.0, 19_000.0), placed("point", 30_000.0))
        // Ahead of everything: the nearest beginning
        assertEquals("long", EventFilter.next(events, 0.0)!!.event.identifier)
        // Inside the long stretch with 21 km left, the site begins in 3 km: its beginning is shown, not the far end
        assertEquals("site", EventFilter.next(events, 15_000.0)!!.event.identifier)
        // Inside both: the end that comes first
        assertEquals("site", EventFilter.next(events, 18_500.0)!!.event.identifier)
        // Behind the site: the long stretch again, although the site is still in the list (not yet filtered)
        assertEquals("long", EventFilter.next(events, 19_500.0)!!.event.identifier)
        // The end of the stretch in 500 m is nearer than the next beginning in 4.5 km
        assertEquals("long", EventFilter.next(events, 25_500.0)!!.event.identifier)
        assertEquals("point", EventFilter.next(events, 26_500.0)!!.event.identifier)
        assertEquals(null, EventFilter.next(events, 30_500.0))
        assertEquals(null, EventFilter.next(emptyList(), 0.0))
    }

    @Test
    fun insideAnyStretchTheNoticeKeepsItsRankWhateverEventItShows() {
        val events = listOf(placed("long", 1_000.0, 26_000.0), placed("site", 18_000.0, 19_000.0), placed("point", 30_000.0))
        // Ahead of everything: the distance to the first beginning
        assertEquals(1_000.0, EventFilter.noticeMeters(events, 0.0)!!, 1e-6)
        // Inside the long stretch the pill shows the site that begins in 3 km, but the car IS in roadworks: rank 0, so
        // a charging stop in 2 km does not take the pill (it never did inside a stretch)
        assertEquals("site", EventFilter.next(events, 15_000.0)!!.event.identifier)
        assertEquals(0.0, EventFilter.noticeMeters(events, 15_000.0)!!, 0.0)
        assertEquals(0.0, EventFilter.noticeMeters(events, 18_500.0)!!, 0.0)
        // Behind the stretches: the distance to the point event; behind everything: nothing
        assertEquals(3_500.0, EventFilter.noticeMeters(events, 26_500.0)!!, 1e-6)
        assertEquals(null, EventFilter.noticeMeters(events, 30_500.0))
        assertEquals(null, EventFilter.noticeMeters(emptyList(), 0.0))
        // A point event the car stands on is no stretch
        assertEquals(0.0, EventFilter.noticeMeters(listOf(placed("p", 500.0)), 500.0)!!, 0.0)
    }

    @Test
    fun ofABeginningAndAnEndAtTheSamePlaceTheBeginningWins() {
        // One stretch ends where the next begins
        val events = listOf(placed("first", 0.0, 5_000.0), placed("second", 5_000.0, 9_000.0))
        assertEquals("second", EventFilter.next(events, 4_000.0)!!.event.identifier)
        // A stretch the car has just entered is shown with what is left of it
        assertEquals("second", EventFilter.next(events, 5_001.0)!!.event.identifier)
    }

    @Test
    fun eventsOutsideTheRouteBoundingBoxAreSkipped() {
        val far = RoadEvent("far", RoadEventType.WARNING, "x", "", emptyList(), 52.0, 13.0, false, false)
        assertTrue(EventFilter.project(listOf(far), shape).isEmpty())
    }
}
