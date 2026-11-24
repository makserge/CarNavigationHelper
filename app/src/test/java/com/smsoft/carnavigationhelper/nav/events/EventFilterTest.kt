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
    fun keepsOnlyEventsWithin300MetersOfTheLine() {
        // 0.002 degrees of longitude at 49 N are about 146 m, 0.005 are about 365 m
        val events = listOf(event("beside", 49.05, 11.002), event("farAside", 49.05, 11.005), event("online", 49.06))
        val result = EventFilter.filter(events, shape, 0.0)
        assertEquals(listOf("beside", "online"), result.map { it.event.identifier })
        assertEquals(146.0, result[0].offsetMeters, 5.0)
    }

    @Test
    fun dropsEventsBehindTheCar() {
        val events = listOf(event("behind", 49.02), event("ahead", 49.06))
        val result = EventFilter.filter(events, shape, 3000.0)
        assertEquals(listOf("ahead"), result.map { it.event.identifier })
    }

    @Test
    fun eventsBeforeStartOrAfterEndOutsideReachAreDropped() {
        val events = listOf(event("beforeStart", 48.99), event("afterEnd", 49.11), event("justAfterEnd", 49.1005))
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
                0, 1 -> events += geoEvent("on$i", (start until start + 70 + rnd.nextInt(330)).map { RoutePoint(long[it].lat, 11.0003) })
                // the other carriageway: runs south
                2 -> events += geoEvent("opp$i", (start until start + 200).reversed().map { RoutePoint(long[it].lat, 11.0003) })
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
        val e = geoEvent("long", (500 until 5500).map { RoutePoint(long[it].lat, 11.0003) })
        val r = EventFilter.project(listOf(e), long).single()
        assertEquals(500 * 15.0, r.distanceAlongMeters, 200.0)
        assertEquals(5499 * 15.0, r.endAlongMeters, 200.0)
    }

    @Test
    fun otherCarriagewayIsIgnoredButSameDirectionAndPointEventsStay() {
        val north = (0..40).map { RoutePoint(49.0 + it * 0.001, 11.0003) }
        val south = north.reversed()
        val result = EventFilter.project(
            listOf(geoEvent("same", north), geoEvent("against", south), event("point", 49.02)), shape,
        )
        assertEquals(setOf("same", "point"), result.map { it.event.identifier }.toSet())
    }

    @Test
    fun crossingAtRightAngleIsNotTreatedAsOtherCarriageway() {
        // A bridge over the route: west to east, 90 degrees from the route
        val cross = (-5..5).map { RoutePoint(49.05, 11.0 + it * 0.0003) }
        assertEquals(1, EventFilter.project(listOf(geoEvent("cross", cross)), shape).size)
    }

    @Test
    fun geometryEventAside100mIsDroppedButPointEventAt146mStays() {
        val aside = (0..10).map { RoutePoint(49.03 + it * 0.001, 11.0025) } // about 183 m aside
        assertTrue(EventFilter.project(listOf(geoEvent("aside", aside)), shape).isEmpty())
    }

    @Test
    fun eventsOutsideTheRouteBoundingBoxAreSkipped() {
        val far = RoadEvent("far", RoadEventType.WARNING, "x", "", emptyList(), 52.0, 13.0, false, false)
        assertTrue(EventFilter.project(listOf(far), shape).isEmpty())
    }
}
