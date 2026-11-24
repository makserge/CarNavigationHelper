package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.LayoutMode
import com.smsoft.carnavigationhelper.nav.NavLayout
import com.smsoft.carnavigationhelper.nav.NavWants
import com.smsoft.carnavigationhelper.nav.RouteProgressShape
import com.smsoft.carnavigationhelper.nav.RoutePoint
import com.smsoft.carnavigationhelper.nav.ScreenDp
import com.smsoft.carnavigationhelper.ui.map.RoadEventGeoJson
import com.smsoft.carnavigationhelper.ui.map.RouteGeoJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EventMarkersTest {

    // A straight route to the east along the 49th parallel, 20 km long
    private val shape = RouteProgressShape((0..20).map { RoutePoint(49.0, 11.0 + it * 0.013666) })

    private fun event(
        id: String,
        along: Double,
        type: RoadEventType = RoadEventType.ROADWORKS,
        end: Double = along,
        blocked: Boolean = false,
    ) = RouteEvent(
        RoadEvent(id, type, "A3 | Nürnberg - Würzburg", "Roadworks", listOf("Lane closed"), 49.001, 11.5, blocked, false),
        distanceAlongMeters = along, offsetMeters = 20.0, endAlongMeters = end,
    )

    @Test
    fun iconsFollowTheType() {
        assertEquals(EventMarkerIcon.ROADWORKS, EventMarkers.iconFor(event("a", 0.0).event))
        assertEquals(EventMarkerIcon.CLOSURE, EventMarkers.iconFor(event("a", 0.0, RoadEventType.CLOSURE).event))
        assertEquals(EventMarkerIcon.HAZARD, EventMarkers.iconFor(event("a", 0.0, RoadEventType.WARNING).event))
        // A blocked carriageway shows the closure icon whatever the type
        assertEquals(EventMarkerIcon.CLOSURE, EventMarkers.iconFor(event("a", 0.0, RoadEventType.WARNING, blocked = true).event))
    }

    @Test
    fun onlyEventsThatStartAheadGetAMarker() {
        val events = listOf(event("behind", 1000.0, end = 4000.0), event("edge", 1980.0), event("ahead", 5000.0))
        val markers = EventMarkers.select(events, progressMeters = 2000.0, shape = shape)
        assertEquals(listOf("edge", "ahead"), markers.map { it.id })
        assertEquals(0.0, markers[0].aheadMeters, 0.0)
        assertEquals(3000.0, markers[1].aheadMeters, 1e-9)
    }

    @Test
    fun theMarkerSitsOnTheRouteLineAtTheStartOfTheEvent() {
        val m = EventMarkers.select(listOf(event("a", 5000.0)), 0.0, shape).single()
        val onLine = shape.pointAt(5000.0)!!
        assertEquals(onLine.lat, m.lat, 1e-9)
        assertEquals(onLine.lon, m.lon, 1e-9)
        // Not the published point, which may be on the other carriageway
        assertFalse(m.lat == 49.001)
    }

    @Test
    fun withoutARouteShapeThePublishedPointIsUsed() {
        val m = EventMarkers.select(listOf(event("a", 5000.0)), 0.0, null).single()
        assertEquals(49.001, m.lat, 0.0)
        assertEquals(11.5, m.lon, 0.0)
    }

    @Test
    fun eventsAtNearlyTheSamePlaceBecomeOneMarkerWithTheMostSevereIcon() {
        val events = listOf(
            event("works", 3000.0),
            event("warn", 3100.0, RoadEventType.WARNING),
            event("closed", 3140.0, RoadEventType.CLOSURE),
            event("later", 3400.0, RoadEventType.WARNING),
        )
        val markers = EventMarkers.select(events, 0.0, shape)
        assertEquals(2, markers.size)
        assertEquals("works", markers[0].id)
        assertEquals(EventMarkerIcon.CLOSURE, markers[0].icon)
        assertEquals(3, markers[0].count)
        assertEquals("later", markers[1].id)
        assertEquals(EventMarkerIcon.HAZARD, markers[1].icon)
        assertEquals(1, markers[1].count)
    }

    @Test
    fun theSameEventPublishedTwiceIsOneMarker() {
        val markers = EventMarkers.select(listOf(event("x", 3000.0), event("x", 3000.0)), 0.0, shape)
        assertEquals(1, markers.size)
        assertEquals(1, markers[0].count)
    }

    @Test
    fun nearestFirstWithRanksAndAtMostTheLimit() {
        val events = (0 until 30).map { event("e$it", 19_000.0 - it * 600.0) }
        val markers = EventMarkers.select(events, 0.0, shape)
        assertEquals(EventMarkers.MAX_MARKERS, markers.size)
        assertEquals(markers.sortedBy { it.alongMeters }, markers)
        assertEquals((0 until EventMarkers.MAX_MARKERS).toList(), markers.map { it.rank })
        assertEquals("e29", markers.first().id)
        assertTrue(EventMarkers.select(events, 0.0, shape, maxMarkers = 0).isEmpty())
    }

    @Test
    fun onlyLongEventsGetATintedStretchCutAtTheCar() {
        val events = listOf(event("short", 3000.0, end = 3050.0), event("long", 1000.0, end = 6000.0))
        val stretches = EventMarkers.stretches(events, progressMeters = 2000.0, shape = shape)
        assertEquals(listOf("long"), stretches.map { it.id })
        val pts = stretches.single().points
        assertEquals(shape.pointAt(2000.0)!!.lon, pts.first().lon, 1e-9)
        assertEquals(shape.pointAt(6000.0)!!.lon, pts.last().lon, 1e-9)
        // A stretch that is behind the car is gone
        assertTrue(EventMarkers.stretches(events, progressMeters = 7000.0, shape = shape).isEmpty())
        assertTrue(EventMarkers.stretches(events, 0.0, null).isEmpty())
    }

    @Test
    fun aTappedMarkerFindsItsEvent() {
        val events = listOf(event("a", 1000.0), event("b", 2000.0))
        assertEquals("b", EventMarkers.find(events, "b")?.event?.identifier)
        assertNull(EventMarkers.find(events, "gone"))
        assertNull(EventMarkers.find(events, null))
    }

    @Test
    fun betweenCutsThePartOfTheLine() {
        val part = shape.between(1500.0, 4500.0)
        assertEquals(shape.pointAt(1500.0), part.first())
        assertEquals(shape.pointAt(4500.0)!!.lon, part.last().lon, 1e-9)
        assertTrue(part.zipWithNext().all { (a, b) -> b.lon > a.lon })
        assertTrue(shape.between(3000.0, 3000.0).isEmpty())
        assertEquals(shape.shape.last().lon, shape.between(0.0, 1e9).last().lon, 1e-9)
    }

    @Test
    fun markerGeoJsonCarriesIdIconAndSortKey() {
        val m = EventMarker("a\"1", 49.5, 11.25, EventMarkerIcon.CLOSURE, 100.0, 50.0, 2, 3)
        assertEquals(
            """{"type":"FeatureCollection","features":[{"type":"Feature","properties":{"id":"a\"1","icon":"event-closure-night","sort":-3,"count":2},""" +
                """"geometry":{"type":"Point","coordinates":[11.250000,49.500000]}}]}""",
            RoadEventGeoJson.markers(listOf(m), dark = true),
        )
        assertTrue(RoadEventGeoJson.markers(listOf(m), dark = false).contains("\"icon\":\"event-closure\""))
        assertEquals(RouteGeoJson.EMPTY, RoadEventGeoJson.markers(emptyList(), false))
    }

    @Test
    fun stretchGeoJsonIsALinePerStretch() {
        val s = EventStretch("a", EventMarkerIcon.ROADWORKS, listOf(RoutePoint(49.0, 11.0), RoutePoint(49.0, 11.1)))
        assertEquals(
            """{"type":"FeatureCollection","features":[{"type":"Feature","properties":{"kind":"roadworks"},""" +
                """"geometry":{"type":"LineString","coordinates":[[11.000000,49.000000],[11.100000,49.000000]]}}]}""",
            RoadEventGeoJson.stretches(listOf(s)),
        )
        assertEquals(RouteGeoJson.EMPTY, RoadEventGeoJson.stretches(listOf(s.copy(points = s.points.take(1)))))
    }

    // ---- Sizes and the card ----

    private val car = ScreenDp(910f, 448f)

    @Test
    fun markersAreAbout44DpOnTheCarScreenAndScale() {
        val m = NavLayout.metrics(LayoutMode.WIDE_LANDSCAPE, car)
        assertEquals(44f, NavLayout.eventMarkerDp(m), 0.01f)
        val small = NavLayout.metrics(LayoutMode.WIDE_LANDSCAPE, ScreenDp(700f, 360f))
        assertEquals(44f * 0.9f, NavLayout.eventMarkerDp(small), 0.01f)
        // never below the minimum, however low the screen is
        val low = NavLayout.metrics(LayoutMode.WIDE_LANDSCAPE, ScreenDp(700f, 200f))
        assertEquals(NavLayout.EVENT_MARKER_MIN_DP, NavLayout.eventMarkerDp(low), 0.01f)
        val big = NavLayout.metrics(LayoutMode.WIDE_LANDSCAPE, ScreenDp(1280f, 600f))
        assertTrue(NavLayout.eventMarkerDp(big) > 44f)
        // the setting "Interface size" scales them like the rest
        val large = NavLayout.metrics(LayoutMode.WIDE_LANDSCAPE, car.copy(interfaceScale = 1.5f))
        assertEquals(66f, NavLayout.eventMarkerDp(large), 0.01f)
    }

    @Test
    fun theEventCardCoversNothingOnTheCarScreen() {
        for ((mode, screen) in listOf(
            LayoutMode.WIDE_LANDSCAPE to car,
            LayoutMode.WIDE_LANDSCAPE to ScreenDp(910f, 448f, fontScale = 1.3f),
            LayoutMode.PORTRAIT to ScreenDp(411f, 860f),
        )) {
            val m = NavLayout.metrics(mode, screen)
            val slots = NavLayout.navSlots(mode, screen, NavWants(then = true, notice = true, informer = true), m)
            val card = NavLayout.eventCard(mode, screen, slots, m)
            assertTrue("$mode: $card", card.width >= 250f)
            assertTrue(card.left >= 0f && card.right <= screen.widthDp && card.top >= 0f && card.bottom <= screen.heightDp)
            for (r in slots.permanent() + slots.mapControls) assertFalse("$mode: $card vs $r", card.intersects(r))
            // Three lines of text fit
            assertTrue(card.height >= 3 * m.pillTextDp * 1.2f)
        }
    }

    @Test
    fun onTheCarScreenTheCardSitsUnderTheTurnCardAwayFromTheRoute() {
        val m = NavLayout.metrics(LayoutMode.WIDE_LANDSCAPE, car)
        // the card of the event the pill is about takes the place of the pill, under the turn card with its "then" row
        val slots = NavLayout.navSlots(LayoutMode.WIDE_LANDSCAPE, car, NavWants(then = true, informer = true), m)
        val card = NavLayout.eventCard(LayoutMode.WIDE_LANDSCAPE, car, slots, m)
        assertEquals(slots.turnCard.left, card.left, 0.01f)
        assertTrue(card.top >= slots.turnCard.bottom)
        // with the pill of another notice there it goes under the pill when the "then" row is not shown
        val withPill = NavLayout.navSlots(LayoutMode.WIDE_LANDSCAPE, car, NavWants(notice = true, informer = true), m)
        assertTrue(NavLayout.eventCard(LayoutMode.WIDE_LANDSCAPE, car, withPill, m).top >= withPill.noticePill!!.bottom)
        // Left of the middle of the screen, where the car and the route ahead are
        assertTrue(card.right < car.widthDp / 2)
    }
}
