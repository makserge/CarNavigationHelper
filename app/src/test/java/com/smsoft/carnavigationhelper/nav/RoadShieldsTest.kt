package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoadShieldsTest {
    private fun shields(ref: String) = ShieldKind.fromRef(ref)

    @Test
    fun autobahnBundesLandesKreisEurope() {
        assertEquals(listOf(Shield(ShieldKind.AUTOBAHN, "A 93")), shields("A 93"))
        assertEquals(listOf(Shield(ShieldKind.BUNDESSTRASSE, "B 85")), shields("B 85"))
        assertEquals(listOf(Shield(ShieldKind.LANDESSTRASSE, "St 2154")), shields("St 2154"))
        assertEquals(listOf(Shield(ShieldKind.LANDESSTRASSE, "L 123")), shields("L 123"))
        assertEquals(listOf(Shield(ShieldKind.KREISSTRASSE, "K 12")), shields("K 12"))
        assertEquals(listOf(Shield(ShieldKind.EUROPASTRASSE, "E 50")), shields("E 50"))
    }

    @Test
    fun spacesCaseAndSuffixAreNormalised() {
        assertEquals("A 6", shields("A6").single().text)
        assertEquals("B 85", shields("b85").single().text)
        assertEquals("St 2154", shields("ST2154").single().text)
        assertEquals("B 8", shields("B 008").single().text)
        assertEquals("B 12a", shields("B 12a").single().text)
        assertEquals("A 3", shields("  A   3 ").single().text)
    }

    @Test
    fun slashGivesTwoShields() {
        assertEquals(
            listOf(Shield(ShieldKind.AUTOBAHN, "A 6"), Shield(ShieldKind.EUROPASTRASSE, "E 50")),
            shields("A 6/E 50"),
        )
        assertEquals(2, shields("A 6 / E 50").size)
        assertEquals(2, shields("B 85;B 299").size)
    }

    @Test
    fun streetNamesAndOtherRefsGiveNone() {
        assertTrue(shields("Friedenstraße").isEmpty())
        assertTrue(shields("Rs 4").isEmpty())
        assertTrue(shields("A").isEmpty())
        assertTrue(shields("").isEmpty())
        assertTrue(shields("A 12345").isEmpty())
        assertTrue(shields("Am Anger 5").isEmpty())
        // a name with a ref inside is a name, not a ref
        assertTrue(shields("Ausfahrt A 93").isEmpty())
    }

    private fun m(type: Int = 15, names: List<String>) =
        Maneuver(type, "x", null, null, names, 100.0, 10.0, 0, 1)

    @Test
    fun maneuverShieldsAreDistinctAndCapped() {
        assertEquals(listOf("A 93"), RoadShields.of(m(names = listOf("A 93", "A 93"))).map { it.text })
        assertEquals(3, RoadShields.of(m(names = listOf("A 6/E 50", "B 85", "B 299"))).size)
        assertTrue(RoadShields.of(null).isEmpty())
    }

    @Test
    fun plainStreetSkipsRefs() {
        assertEquals("Friedenstraße", RoadShields.plainStreet(m(names = listOf("B 85", "Friedenstraße"))))
        assertNull(RoadShields.plainStreet(m(names = listOf("A 93"))))
        assertNull(RoadShields.plainStreet(null))
    }

    @Test
    fun exitBadgeOnlyForExitsWithData() {
        val exit = m(type = 20, names = listOf("A 93")).copy(exitNumber = "32", towardNames = listOf("Schwandorf"))
        assertEquals(ExitBadge("32", "Schwandorf"), ExitSigns.badgeOf(exit))
        assertEquals(ExitBadge(null, "Schwandorf"), ExitSigns.badgeOf(exit.copy(exitNumber = null)))
        assertEquals(ExitBadge("32", "Regensburg"), ExitSigns.badgeOf(exit.copy(towardNames = emptyList(), exitName = "Regensburg")))
        assertEquals(ExitBadge("32", null), ExitSigns.badgeOf(exit.copy(towardNames = emptyList())))
        assertNull(ExitSigns.badgeOf(exit.copy(exitNumber = null, towardNames = emptyList())))
        assertNull(ExitSigns.badgeOf(exit.copy(exitNumber = " ", towardNames = emptyList())))
        assertNull(ExitSigns.badgeOf(exit.copy(type = 15)))
        assertNull(ExitSigns.badgeOf(null))
    }
}
