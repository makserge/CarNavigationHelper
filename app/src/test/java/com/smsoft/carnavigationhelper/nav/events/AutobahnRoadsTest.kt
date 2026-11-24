package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.Maneuver
import org.junit.Assert.assertEquals
import org.junit.Test

class AutobahnRoadsTest {

    private fun maneuver(vararg names: String) =
        Maneuver(1, "", null, null, names.toList(), 0.0, 0.0, 0, 0)

    @Test
    fun normalizesSpacingAndCombinedNames() {
        assertEquals(listOf("A93"), AutobahnRoads.normalize("A 93"))
        assertEquals(listOf("A93"), AutobahnRoads.normalize("A93"))
        assertEquals(listOf("A93"), AutobahnRoads.normalize("a 93"))
        assertEquals(listOf("A6"), AutobahnRoads.normalize("A 6/E 50"))
        assertEquals(listOf("A6", "A9"), AutobahnRoads.normalize("A 6/A 9"))
        assertEquals(listOf("A6"), AutobahnRoads.normalize("A 06"))
    }

    @Test
    fun ignoresOtherNames() {
        for (name in listOf("B 15", "E 50", "Hauptstrasse", "Am Berg 3", "A", "A 1234", "AB 3", "", "A 3 Nord X")) {
            assertEquals("name $name", emptyList<String>(), AutobahnRoads.normalize(name))
        }
    }

    @Test
    fun collectsDistinctNamesInRouteOrder() {
        val maneuvers = listOf(
            maneuver("Hauptstrasse"),
            maneuver("A 93", "E 52"),
            maneuver("A93"),
            maneuver("A 6/E 50"),
            maneuver("B 15"),
            maneuver("A 3", "A 93"),
        )
        assertEquals(listOf("A93", "A6", "A3"), AutobahnRoads.of(maneuvers))
    }

    @Test
    fun noManeuversNoRoads() {
        assertEquals(emptyList<String>(), AutobahnRoads.of(emptyList()))
    }
}
