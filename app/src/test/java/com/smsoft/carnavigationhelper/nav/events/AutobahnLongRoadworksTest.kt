package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.NavLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Uses a real answer of https://verkehr.autobahn.de/o/autobahn/A93/services/roadworks (saved 2026-11-16). */
class AutobahnLongRoadworksTest {

    private val body = javaClass.classLoader!!.getResourceAsStream("autobahn/a93_roadworks.json")!!
        .readBytes().toString(Charsets.UTF_8)
    private val events = AutobahnParser.parse(body, RoadEventType.ROADWORKS)!!

    private fun byTitleAndStart(title: String, future: Boolean) =
        events.first { it.title.startsWith(title) && it.future == future }

    @Test
    fun parsesRealAnswerWithGeometry() {
        assertEquals(18, events.size)
        val long = byTitleAndStart("A93 | Höchstädt - Schönwald", future = false)
        assertEquals(160, long.geometry.size)
        assertEquals(long.lat, long.geometry.first().lat, 1e-6)
        assertEquals(2, events.count { it.future })
    }

    @Test
    fun routeJoiningMiddleOfLongWorksIsWarned() {
        val works = byTitleAndStart("A93 | Höchstädt - Schönwald", future = false)
        // The route drives the works stretch but only starts in its middle: far more than 300 m from the start coordinate
        val shape = works.geometry.drop(works.geometry.size / 2)
        val start = shape.first()
        assertTrue(works.geometry.first().distanceTo(start) > 1000.0)
        val result = EventFilter.filter(listOf(works), shape, 0.0)
        assertEquals(1, result.size)
        assertTrue(result[0].offsetMeters < 5.0)
    }

    @Test
    fun warnedBeforeTheWorksAndInsideThem() {
        val works = byTitleAndStart("A93 | Höchstädt - Schönwald", future = false)
        // A route that approaches from 3 km before the start and follows the works
        val g = works.geometry
        val approachLat = g.first().lat - 0.03
        val shape = listOf(com.smsoft.carnavigationhelper.nav.RoutePoint(approachLat, g.first().lon)) + g
        val projected = EventFilter.project(listOf(works), shape)
        assertEquals(1, projected.size)
        val ev = projected[0]
        assertTrue(ev.endAlongMeters > ev.distanceAlongMeters + 1000.0)
        val announcer = RoadEventAnnouncer()
        assertNotNull(announcer.next(projected, ev.distanceAlongMeters - 4000.0, NavLanguage.GERMAN))
        // Not repeated, and the stretch still counts as ahead while the car is inside it
        assertNull(announcer.next(projected, ev.distanceAlongMeters + 100.0, NavLanguage.GERMAN))
        assertEquals(1, EventFilter.ahead(projected, ev.distanceAlongMeters + 500.0).size)
        assertEquals(0, EventFilter.ahead(projected, ev.endAlongMeters + 10.0).size)
        // Joining inside the works gives a warning too
        val inside = RoadEventAnnouncer()
        assertEquals("Baustelle voraus", inside.next(projected, ev.distanceAlongMeters + 800.0, NavLanguage.GERMAN))
    }

    @Test
    fun worksThatBeginInsideALongPublishedStretchAreShownAtTheirBeginning() {
        // Real data, Rosenheim -> Kiefersfelden: "short-term roadworks" are published for 24.5 km, and the building site
        // of 0.9 km (Kranzhorn - Kiefersfelden) lies 19 km inside that stretch, close to its end
        val long = events.first { it.title.startsWith("A93 | Inntal - Kiefersfelden") }
        val site = events.first { it.title.startsWith("A93 | Kranzhorn - Kiefersfelden") }
        val shape = long.geometry
        val projected = EventFilter.project(events, shape)
        assertEquals(listOf(long.identifier, site.identifier), projected.map { it.event.identifier })
        val siteStart = projected[1].distanceAlongMeters
        // The site is placed where it BEGINS in driving direction, and it is 0.9 km long
        assertEquals(19_193.0, siteStart, 50.0)
        assertEquals(902.0, projected[1].endAlongMeters - siteStart, 50.0)
        // Before the long stretch: its beginning comes first
        assertEquals(long.identifier, EventFilter.next(projected, 0.0)!!.event.identifier)
        // 3 km before the site, 16 km inside the long stretch. The list is sorted by start, so its first entry is the
        // long stretch ("8 km left"), which is what the pill showed; the driver has to see the site that begins in 3 km
        val car = siteStart - 3_000.0
        val ahead = EventFilter.ahead(projected, car)
        assertEquals(long.identifier, ahead.first().event.identifier)
        val next = EventFilter.next(ahead, car)!!
        assertEquals(site.identifier, next.event.identifier)
        assertEquals(3_000.0, next.distanceAlongMeters - car, 1.0)
        // Inside the site: what is left of it
        val inSite = EventFilter.next(EventFilter.ahead(projected, siteStart + 400.0), siteStart + 400.0)!!
        assertEquals(site.identifier, inSite.event.identifier)
        assertEquals(502.0, inSite.endAlongMeters - (siteStart + 400.0), 50.0)
        // Behind the site the long stretch is shown again until its end, then nothing
        val after = projected[1].endAlongMeters + 100.0
        assertEquals(long.identifier, EventFilter.next(EventFilter.ahead(projected, after), after)!!.event.identifier)
        assertNull(EventFilter.next(EventFilter.ahead(projected, projected[0].endAlongMeters + 10.0), projected[0].endAlongMeters + 10.0))
    }

    @Test
    fun theOtherCarriagewayOfTheSameWorksIsNotShown() {
        // Driving north (Kiefersfelden -> Rosenheim) along the same road: only the works of that direction are placed,
        // at the point where they begin for this direction (which is where the southbound ones end)
        val south = events.first { it.title.startsWith("A93 | Inntal - Kiefersfelden") }
        val north = events.first { it.title.startsWith("A93 | Kiefersfelden - Kranzhorn") }
        val shape = south.geometry.reversed()
        val projected = EventFilter.project(events, shape)
        assertEquals(listOf(north.identifier), projected.map { it.event.identifier })
        assertEquals(902.0, projected[0].endAlongMeters - projected[0].distanceAlongMeters, 50.0)
        // The mirror image of the southbound site on the same line: it begins where that one ends
        val total = shape.zipWithNext { a, b -> a.distanceTo(b) }.sum()
        val southSite = EventFilter.project(events, south.geometry).last()
        assertEquals(total - southSite.endAlongMeters, projected[0].distanceAlongMeters, 60.0)
    }

    @Test
    fun parserFallsBackToGeometryWhenCoordinateIsMissing() {
        val json = """{"roadworks":[{"identifier":"x","title":"t","geometry":{"type":"LineString","coordinates":[[12.1,47.6],[12.2,47.7]]}}]}"""
        val e = AutobahnParser.parse(json, RoadEventType.ROADWORKS)!!.single()
        assertEquals(47.6, e.lat, 1e-9)
        assertEquals(12.1, e.lon, 1e-9)
        assertEquals(2, e.geometry.size)
    }
}
