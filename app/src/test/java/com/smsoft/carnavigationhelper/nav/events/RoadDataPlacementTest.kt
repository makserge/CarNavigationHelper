package com.smsoft.carnavigationhelper.nav.events

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Placement of live road events (fixtures of 2026-11-26) on routes: ramps, the other carriageway, one-sample hits. */
class RoadDataPlacementTest {
    private val a3 = RoadDataFixtures.route("routes/a3_donautal_geissberg_passau_nuernberg.json")
    private val a8 = RoadDataFixtures.route("routes/a8_pforzheim_eastbound.json")

    private fun bySubtitle(events: List<RoadEvent>, part: String) = events.filter { it.subtitle.contains(part) }

    @Test
    fun rampClosuresAreNotPlacedOnTheMainlineRoute() {
        val closures = RoadDataFixtures.events("autobahn/a3_ramp_closure.json", RoadEventType.CLOSURE)
        assertEquals(2, closures.size)
        assertTrue(closures.any { it.displayType == "CLOSURE_ENTRY_EXIT" && it.kind == EventKind.RAMP })
        val ramp = bySubtitle(closures, "Aicha vorm Wald")
        assertEquals(1, ramp.size)
        // the new rules never place it
        assertTrue(EventFilter.project(ramp, a3).isEmpty())
        // the mainline closure of the same site in driving direction does not exist as a ramp
        val mainline = bySubtitle(closures, "Passau -> N")
        assertTrue(mainline.all { it.kind == EventKind.RAMP })
        assertTrue(EventFilter.project(mainline, a3).isEmpty())
    }

    @Test
    fun rampRoadworksAndTheOppositeCarriagewayAreDroppedButTheMainlineWorksStay() {
        val works = RoadDataFixtures.events("autobahn/a3_ramp_roadworks.json", RoadEventType.ROADWORKS)
        assertEquals(4, works.size)
        val placed = EventFilter.project(works, a3)
        assertTrue("ramps and the opposite direction: ${placed.map { it.event.subtitle }}", placed.all { it.event.subtitle.contains("Passau -> N") })
        assertEquals(1, placed.size)
        // a short stretch on the line, along the route near 10 km
        assertTrue(placed[0].distanceAlongMeters in 9_900.0..10_300.0)
        assertTrue(placed[0].offsetMeters < 20.0)
    }

    @Test
    fun theOppositeCarriagewayOfTheA8IsNotPlacedByASingleSample() {
        val works = RoadDataFixtures.events("autobahn/a8_pforzheim_roadworks.json", RoadEventType.ROADWORKS)
        val westbound = bySubtitle(works, "Stuttgart -> Karlsruhe")
        assertTrue(westbound.isNotEmpty())
        assertTrue(EventFilter.project(westbound, a8).isEmpty())
        // the ramps of the site are not projected either
        assertTrue(EventFilter.project(bySubtitle(works, "AS Pforzheim"), a8).isEmpty())
    }

    @Test
    fun anEventOnTheCarriagewayTheRouteDrivesIsPlacedAlongItsWholeStretch() {
        // the route fixture is the published geometry of an eastbound event: it must be found along its whole length
        val whole = RoadEvent("e", RoadEventType.ROADWORKS, "t", " Karlsruhe -> Stuttgart", emptyList(), a8[0].lat, a8[0].lon, false, false, geometry = a8)
        val placed = EventFilter.project(listOf(whole), a8).single()
        assertTrue(placed.distanceAlongMeters < 50.0)
        assertEquals(7651.0, placed.endAlongMeters, 60.0)
        assertTrue(placed.offsetMeters < 5.0)
        // the middle third of it
        val third = a8.subList(a8.size / 3, 2 * a8.size / 3)
        val part = whole.copy(identifier = "p", geometry = third, lat = third[0].lat, lon = third[0].lon)
        val p = EventFilter.project(listOf(part), a8).single()
        assertTrue(p.distanceAlongMeters in 1_500.0..3_500.0 && p.endAlongMeters > p.distanceAlongMeters + 1_000.0)
        // driven the other way round (reversed geometry = the other carriageway) it is not placed
        assertTrue(EventFilter.project(listOf(whole.copy(identifier = "r", geometry = a8.reversed())), a8).isEmpty())
    }

    @Test
    fun aPointEventFarFromTheLineIsNotPlaced() {
        val far = RoadEvent("p", RoadEventType.WARNING, "t", "", emptyList(), a3[10].lat + 0.002, a3[10].lon, false, false)
        assertNull(EventFilter.project(listOf(far), a3).firstOrNull())
        val near = far.copy(lat = a3[10].lat, lon = a3[10].lon)
        assertEquals(1, EventFilter.project(listOf(near), a3).size)
    }
}
