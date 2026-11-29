package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.Maneuver
import com.smsoft.carnavigationhelper.nav.RouteProgressShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** New fields of the parser on live answers of 2026-11-26: moving works, jam warnings, stale warnings, road names. */
class AutobahnParserRoadDataTest {
    private fun at(iso: String) = RoadDataFixtures.berlin("$iso[Europe/Berlin]")

    private val now = at("2026-11-26T09:45:00+01:00")

    @Test
    fun aSixtyFourKilometreShortTermStretchIsMovingWorksWithoutATintedStretch() {
        val e = RoadDataFixtures.events("autobahn/a7_short_term_64km_roadworks.json", RoadEventType.ROADWORKS).single()
        assertEquals(619, e.geometry.size)
        assertEquals(64_460.0, e.lengthMeters, 600.0)
        assertTrue(e.moving)
        assertEquals(EventKind.MAINLINE, e.kind)
        // on a route along its whole geometry the marker exists but the line is not tinted
        val shape = RouteProgressShape(e.geometry)
        val placed = EventFilter.project(listOf(e), e.geometry)
        assertEquals(1, placed.size)
        assertEquals(1, EventMarkers.select(placed, 0.0, shape).size)
        assertTrue(EventMarkers.stretches(placed, 0.0, shape).isEmpty())
        // the same event as normal works is tinted
        assertEquals(1, EventMarkers.stretches(EventFilter.project(listOf(e.copy(moving = false)), e.geometry), 0.0, shape).size)
    }

    @Test
    fun jamWarningsCarryDelayAndSpeedAndOldManualWarningsAreDropped() {
        val warnings = RoadDataFixtures.events("autobahn/warnings_delay_and_stale.json", RoadEventType.WARNING)
        assertEquals(6, warnings.size)
        val jam = warnings.first { it.title.startsWith("A7 | Hildesheimer") }
        assertEquals(9, jam.delayMinutes)
        assertEquals(10, jam.averageSpeedKmh)
        assertEquals("inrix", jam.source)
        assertNull(warnings.first { it.title.startsWith("A7 | Verkehrsmeldung") }.averageSpeedKmh)
        val stale = warnings.filter { it.source == "eva" }
        assertEquals(3, stale.size)
        assertTrue(stale.all { EventSchedule.isStale(it, now) })
        assertTrue(warnings.filter { it.source == "inrix" }.none { EventSchedule.isStale(it, now) })
        // dropped by the filter once the time is given, kept without it (old callers)
        for (w in stale) {
            if (w.geometry.size < 2) continue
            assertEquals(1, EventFilter.project(listOf(w), w.geometry).size)
            assertTrue(EventFilter.project(listOf(w), w.geometry, nowMs = now).isEmpty())
        }
    }

    @Test
    fun aWindowThatIsNotOpenKeepsTheEventOffTheRoute() {
        val works = RoadDataFixtures.events("autobahn/short_term_windows_roadworks.json", RoadEventType.ROADWORKS)
        val night = works.first { e -> !e.future && e.description.any { it.contains("26.11.26 21:00 bis zum 27.11.26 05:00") } }
        assertEquals(1, EventFilter.project(listOf(night), night.geometry).size) // without a time: as before
        assertTrue(EventFilter.project(listOf(night), night.geometry, nowMs = now).isEmpty())
        assertEquals(1, EventFilter.project(listOf(night), night.geometry, nowMs = at("2026-11-26T23:00:00+01:00")).size)
    }

    @Test
    fun roadNamesTakeLetterSuffixesAndTheExitBranch() {
        val roads = RoadDataFixtures.text("autobahn/roads.json")
        assertTrue(roads.contains("A64a"))
        assertEquals(listOf("A64a"), AutobahnRoads.normalize("A 64a"))
        assertEquals(listOf("A99a"), AutobahnRoads.normalize("A99a"))
        assertEquals(emptyList<String>(), AutobahnRoads.normalize("E 43"))
        val m = Maneuver(1, "", null, null, listOf("E 43"), 0.0, 0.0, 0, 0, exitBranch = "A 93")
        assertEquals(listOf("A93"), AutobahnRoads.of(listOf(m)))
    }
}
