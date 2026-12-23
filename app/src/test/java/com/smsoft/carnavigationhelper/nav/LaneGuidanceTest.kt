package com.smsoft.carnavigationhelper.nav

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LaneGuidanceTest {
    private fun lanes(json: String) = LaneGuidance.parse(Json.parseToJsonElement(json))

    private fun maneuver(type: Int, lanes: List<Lane>) =
        Maneuver(type, "x", null, null, emptyList(), 100.0, 10.0, 0, 1, lanes = lanes)

    @Test
    fun leftOfThreeFromTheEngineAnswer() {
        val l = lanes("""[{"directions":8,"active":8},{"directions":2},{"directions":66}]""")
        assertEquals(3, l.size)
        assertTrue(l[0].recommended)
        assertEquals(LaneDirection.LEFT, l[0].useDirection)
        assertFalse(l[1].recommended || l[1].allowed)
        assertEquals(setOf(LaneDirection.THROUGH, LaneDirection.RIGHT), l[2].directions)
    }

    @Test
    fun exitOfFourWithTheRightLaneActive() {
        val l = lanes("""[{"directions":2},{"directions":2},{"directions":2},{"directions":32,"active":32}]""")
        assertEquals(listOf(false, false, false, true), l.map { it.recommended })
        assertEquals(LaneDirection.SLIGHT_RIGHT, l[3].useDirection)
    }

    @Test
    fun twoValidLanesActiveAndAllowedInEitherOrder() {
        val a = lanes("""[{"directions":8,"active":8},{"directions":8,"valid":8},{"directions":2},{"directions":64}]""")
        assertTrue(a[0].recommended && !a[0].allowed)
        assertTrue(!a[1].recommended && a[1].allowed)
        val b = lanes("""[{"directions":8,"valid":8},{"directions":8,"active":8},{"directions":2},{"directions":64}]""")
        assertTrue(b[0].allowed && b[1].recommended)
        assertEquals(listOf(1, 2), LaneGuidance.usable(a))
    }

    @Test
    fun aForkWithASharedLaneKeepsOnlyTheRouteDirectionAsTheUsedArrow() {
        val l = lanes("""[{"directions":16,"active":16},{"directions":48,"active":16},{"directions":32}]""")
        assertEquals(setOf(LaneDirection.SLIGHT_LEFT, LaneDirection.SLIGHT_RIGHT), l[1].directions)
        assertEquals(LaneDirection.SLIGHT_LEFT, l[1].useDirection)
    }

    @Test
    fun everyBitIsKnownAndSumsSplit() {
        for (d in LaneDirection.entries) assertEquals(setOf(d), lanes("""[{"directions":${d.bit}}]""").single().directions)
        assertEquals(setOf(LaneDirection.THROUGH, LaneDirection.LEFT), lanes("""[{"directions":10}]""").single().directions)
        assertEquals(setOf(LaneDirection.SLIGHT_LEFT, LaneDirection.SLIGHT_RIGHT), lanes("""[{"directions":48}]""").single().directions)
    }

    @Test
    fun noDataOrBrokenDataGivesNoLanes() {
        assertTrue(LaneGuidance.parse(null).isEmpty())
        assertTrue(lanes("[]").isEmpty())
        assertTrue(lanes("""{"directions":8}""").isEmpty())
        assertTrue("unknown bit", lanes("""[{"directions":4096}]""").isEmpty())
        assertTrue("active outside directions", lanes("""[{"directions":8,"active":64}]""").isEmpty())
        assertTrue("one broken lane spoils the row", lanes("""[{"directions":8,"active":8},{"nodirs":1}]""").isEmpty())
        assertTrue(lanes("""[{"directions":0}]""").isEmpty())
    }

    @Test
    fun theHintNeedsARecommendedAndAWrongLane() {
        val rec = Lane(setOf(LaneDirection.LEFT), recommended = true, useDirection = LaneDirection.LEFT)
        val wrong = Lane(setOf(LaneDirection.THROUGH))
        val allowed = Lane(setOf(LaneDirection.LEFT), allowed = true, useDirection = LaneDirection.LEFT)
        assertNotNull(LaneGuidance.hint(maneuver(15, listOf(rec, wrong))))
        assertNull("one lane", LaneGuidance.hint(maneuver(15, listOf(rec))))
        assertNull("nine lanes", LaneGuidance.hint(maneuver(15, List(8) { wrong } + rec)))
        assertNotNull("eight lanes", LaneGuidance.hint(maneuver(15, List(7) { wrong } + rec)))
        assertNull("every lane right", LaneGuidance.hint(maneuver(15, listOf(rec, allowed))))
        assertNull("nothing recommended", LaneGuidance.hint(maneuver(15, listOf(allowed, wrong))))
        assertNull("roundabout", LaneGuidance.hint(maneuver(26, listOf(rec, wrong))))
        assertNull("no maneuver", LaneGuidance.hint(null))
        assertNull("no lanes", LaneGuidance.hint(maneuver(15, emptyList())))
    }

    @Test
    fun theCardShowsWithin400MetersAndNeverOffRoute() {
        val rec = Lane(setOf(LaneDirection.LEFT), recommended = true, useDirection = LaneDirection.LEFT)
        val m = maneuver(15, listOf(rec, Lane(setOf(LaneDirection.THROUGH))))
        assertNull(LaneGuidance.visible(m, 401.0, false))
        assertNotNull(LaneGuidance.visible(m, 400.0, false))
        assertNotNull(LaneGuidance.visible(m, 0.0, false))
        assertNull(LaneGuidance.visible(m, -1.0, false))
        assertNull(LaneGuidance.visible(m, Double.NaN, false))
        assertNull("off route", LaneGuidance.visible(m, 100.0, true))
        assertNull("another maneuver without lanes (the index moved on)", LaneGuidance.visible(maneuver(15, emptyList()), 100.0, false))
    }

    @Test
    fun theRequestAsksForLanesAtTheTopLevel() {
        val req = Json.parseToJsonElement(ValhallaRouteParser.requestJson(RoutePoint(49.0, 12.0), RoutePoint(49.1, 12.1), NavLanguage.GERMAN)) as kotlinx.serialization.json.JsonObject
        assertEquals("true", req["turn_lanes"].toString())
        assertFalse((req["directions_options"] as kotlinx.serialization.json.JsonObject).containsKey("turn_lanes"))
    }

    @Test
    fun aRouteAnswerWithLanesFillsTheManeuverAndOneWithoutLeavesThemEmpty() {
        val shape = Polyline.encode(listOf(RoutePoint(49.0, 12.0), RoutePoint(49.1, 12.0)))
        val json = """{"trip":{"units":"kilometers","legs":[{"shape":"$shape","maneuvers":[
          {"type":15,"instruction":"Turn left.","length":1.0,"time":10.0,"begin_shape_index":0,"end_shape_index":1,
           "lanes":[{"directions":8,"active":8},{"directions":2},{"directions":66}]},
          {"type":4,"instruction":"Arrive.","length":0.0,"time":0.0,"begin_shape_index":1,"end_shape_index":1}]}]}}"""
        val m = (ValhallaRouteParser.parse(json) as RouteResult.Ok).route.maneuvers
        assertEquals(3, m[0].lanes.size)
        assertTrue(m[1].lanes.isEmpty())
    }

    @Test
    fun laneCellsShrinkToFitAndTheRowIsHiddenBelow24dp() {
        assertEquals(36f, NavLayout.laneCellDp(4, 340f, 1f)!!, 0.01f)
        assertEquals(36f, NavLayout.laneCellDp(8, 340f, 1f)!!, 0.01f) // 8 x 36 + 7 x 4 = 316
        assertEquals(30f, NavLayout.laneCellDp(6, 200f, 1f)!!, 0.5f)
        for (n in 1..6) assertNotNull("lanes=$n on the phone card", NavLayout.laneCellDp(n, 290f, 0.8f))
        assertNull(NavLayout.laneCellDp(8, 200f, 1f)) // cells of 21 dp: no row
        assertNull(NavLayout.laneCellDp(0, 340f, 1f))
    }

    @Test
    fun theLaneRowSitsInsideTheCardOnTheBoxAndDoesNotOverlapTheSpeedOrTheBar() {
        val screen = ScreenDp(910f, 448f)
        val wide = LayoutMode.WIDE_LANDSCAPE
        val m = NavLayout.metrics(wide, screen)
        val s = NavLayout.navSlots(wide, screen, NavWants(then = true, lanes = true, notice = true, streetLines = 1), m)
        val lane = s.laneRow
        assertNotNull(lane)
        assertTrue(lane!!.left >= s.turnCard.left && lane.right <= s.turnCard.right && lane.top >= s.turnCard.top && lane.bottom <= s.turnCard.bottom)
        assertEquals(NavLayout.laneRowHeightDp(m), lane.height, 0.01f)
        assertFalse(s.turnCard.intersects(s.speed))
        assertFalse(s.turnCard.intersects(s.eta))
        assertEquals(NavLayout.turnCardHeightDp(m, s.streetLines, s.thenRow != null, true), s.turnCard.height, 0.01f)
        // the lane row is above the "then" row
        assertEquals(lane.bottom, s.thenRow!!.top, 0.01f)
        // without the lane row nothing changes
        val plain = NavLayout.navSlots(wide, screen, NavWants(then = true, notice = true), m)
        assertNull(plain.laneRow)
        assertEquals(NavLayout.turnCardHeightDp(m, 1, true), plain.turnCard.height, 0.01f)
    }

    @Test
    fun theLaneRowIsTheLastToGoWhenTheColumnIsTooShort() {
        val screen = ScreenDp(910f, 300f)
        val wide = LayoutMode.WIDE_LANDSCAPE
        val m = NavLayout.metrics(wide, screen)
        val s = NavLayout.navSlots(wide, screen, NavWants(then = true, lanes = true, streetLines = 2), m)
        assertEquals(1, s.streetLines)
        if (s.thenRow == null) assertNotNull("lanes outlive the then row", s.laneRow)
    }
}
