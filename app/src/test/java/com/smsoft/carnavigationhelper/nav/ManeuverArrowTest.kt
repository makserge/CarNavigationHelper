package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ManeuverArrowTest {
    private fun m(
        type: Int,
        length: Double = 100.0,
        streets: List<String> = emptyList(),
        toward: List<String> = emptyList(),
        text: String = "do it",
    ) = Maneuver(type, text, null, null, streets, length, 10.0, 0, 1, 0, toward)

    @Test
    fun mapsTheValhallaTypesToArrows() {
        val expected = mapOf(
            0 to ArrowKind.STRAIGHT, 1 to ArrowKind.START, 2 to ArrowKind.START, 3 to ArrowKind.START,
            4 to ArrowKind.DESTINATION, 5 to ArrowKind.DESTINATION, 6 to ArrowKind.DESTINATION,
            7 to ArrowKind.STRAIGHT, 8 to ArrowKind.STRAIGHT, 9 to ArrowKind.SLIGHT_RIGHT, 10 to ArrowKind.RIGHT,
            11 to ArrowKind.SHARP_RIGHT, 12 to ArrowKind.UTURN_RIGHT, 13 to ArrowKind.UTURN_LEFT,
            14 to ArrowKind.SHARP_LEFT, 15 to ArrowKind.LEFT, 16 to ArrowKind.SLIGHT_LEFT, 17 to ArrowKind.STRAIGHT,
            18 to ArrowKind.EXIT_RIGHT, 19 to ArrowKind.EXIT_LEFT, 20 to ArrowKind.EXIT_RIGHT,
            21 to ArrowKind.EXIT_LEFT, 22 to ArrowKind.STRAIGHT, 23 to ArrowKind.SLIGHT_RIGHT,
            24 to ArrowKind.SLIGHT_LEFT, 25 to ArrowKind.MERGE, 26 to ArrowKind.ROUNDABOUT,
            27 to ArrowKind.ROUNDABOUT, 28 to ArrowKind.STRAIGHT, 29 to ArrowKind.STRAIGHT,
            30 to ArrowKind.STRAIGHT, 37 to ArrowKind.MERGE, 38 to ArrowKind.MERGE, 99 to ArrowKind.STRAIGHT,
            -1 to ArrowKind.STRAIGHT,
        )
        for ((type, kind) in expected) assertEquals("type $type", kind, ManeuverArrow.kindOf(type))
    }

    @Test
    fun roundaboutExitAngles() {
        assertEquals(90, ManeuverArrow.roundaboutExitAngle(1))
        assertEquals(0, ManeuverArrow.roundaboutExitAngle(2))
        assertEquals(-90, ManeuverArrow.roundaboutExitAngle(3))
        assertEquals(180, ManeuverArrow.roundaboutExitAngle(5))
        assertEquals(0, ManeuverArrow.roundaboutExitAngle(0))
        assertEquals("2", ManeuverArrow.roundaboutLabel(2))
        assertEquals("", ManeuverArrow.roundaboutLabel(0))
        assertEquals("", ManeuverArrow.roundaboutLabel(12))
    }

    @Test
    fun followingManeuverOnlyWhenClose() {
        val list = listOf(m(15, length = 250.0), m(10), m(4))
        val f = ManeuverArrow.following(list, 0)
        assertNotNull(f)
        assertEquals(10, f!!.maneuver.type)
        assertEquals(250.0, f.gapMeters, 0.0)
        assertNull(ManeuverArrow.following(listOf(m(15, length = 301.0), m(10), m(4)), 0))
        // the destination is no "then" turn, and nothing follows the last maneuver
        assertNull(ManeuverArrow.following(list, 1))
        assertNull(ManeuverArrow.following(list, 2))
        assertNull(ManeuverArrow.following(list, -1))
    }

    @Test
    fun streetLineFallsBackToTowardThenInstruction() {
        assertEquals("Main St", ManeuverArrow.streetLine(m(10, streets = listOf("Main St"), toward = listOf("Town"))))
        assertEquals("Town", ManeuverArrow.streetLine(m(20, streets = listOf(" "), toward = listOf("Town"))))
        assertEquals("do it", ManeuverArrow.streetLine(m(10)))
        assertEquals("", ManeuverArrow.streetLine(null))
    }
}
