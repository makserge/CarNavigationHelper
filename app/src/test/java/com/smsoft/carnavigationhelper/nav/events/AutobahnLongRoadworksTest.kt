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
    fun parserFallsBackToGeometryWhenCoordinateIsMissing() {
        val json = """{"roadworks":[{"identifier":"x","title":"t","geometry":{"type":"LineString","coordinates":[[12.1,47.6],[12.2,47.7]]}}]}"""
        val e = AutobahnParser.parse(json, RoadEventType.ROADWORKS)!!.single()
        assertEquals(47.6, e.lat, 1e-9)
        assertEquals(12.1, e.lon, 1e-9)
        assertEquals(2, e.geometry.size)
    }
}
