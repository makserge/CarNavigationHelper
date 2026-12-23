package com.smsoft.carnavigationhelper.nav

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteDumpTest {
    private fun route(): Route {
        val shape = listOf(RoutePoint(49.0, 12.0), RoutePoint(49.001, 12.001), RoutePoint(49.002, 12.002))
        val lanes = listOf(
            Lane(setOf(LaneDirection.LEFT), recommended = true, useDirection = LaneDirection.LEFT),
            Lane(setOf(LaneDirection.THROUGH, LaneDirection.RIGHT)),
        )
        val m = listOf(
            Maneuver(1, "go", null, null, listOf("A Street"), 1000.0, 60.0, 0, 1),
            Maneuver(15, "left", null, null, listOf("B Street"), 500.0, 30.0, 1, 2, lanes = lanes),
            Maneuver(4, "arrive", null, null, emptyList(), 0.0, 0.0, 2, 2),
        )
        return Route(shape, m, 1500.0, 90.0)
    }

    @Test
    fun theDumpHasEveryPointAndEveryManeuverWithDistanceAndLanes() {
        val o = Json.parseToJsonElement(RouteDump.json(route(), requestHadTurnLanes = true, retried = false)).jsonObject
        assertTrue(o["turn_lanes_sent"]!!.jsonPrimitive.boolean)
        assertEquals(false, o["retried_with_known_good_options"]!!.jsonPrimitive.boolean)
        assertEquals(3, o["polyline"]!!.jsonArray.size)
        assertEquals(49.001, o["polyline"]!!.jsonArray[1].jsonArray[0].jsonPrimitive.double, 0.0)
        val ms = o["maneuvers"]!!.jsonArray
        assertEquals(3, ms.size)
        val m1 = ms[1].jsonObject
        assertEquals(1, m1["index"]!!.jsonPrimitive.int)
        assertEquals("B Street", m1["street"]!!.jsonPrimitive.content)
        assertEquals(1000.0, m1["distance_from_start_m"]!!.jsonPrimitive.double, 0.0)
        assertEquals(49.001, m1["lat"]!!.jsonPrimitive.double, 0.0)
        val lanes = m1["lanes"] as JsonArray
        assertEquals(2, lanes.size)
        assertEquals(8, lanes[0].jsonObject["directions"]!!.jsonPrimitive.int)
        assertEquals(8, lanes[0].jsonObject["active"]!!.jsonPrimitive.int)
        assertEquals(66, lanes[1].jsonObject["directions"]!!.jsonPrimitive.int)
        assertTrue(m1["lane_card_shown"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, ms[0].jsonObject["lanes"])
        assertEquals(1500.0, ms[2].jsonObject["distance_from_start_m"]!!.jsonPrimitive.double, 0.0)
    }

    @Test
    fun theSummaryLineCountsLanesAndSaysSentOrDropped() {
        assertEquals("route dump: 3 points, 3 maneuvers, 1 with lanes, turn_lanes=sent", RouteDump.summary(route(), true))
        assertTrue(RouteDump.summary(route(), false).endsWith("turn_lanes=dropped"))
    }
}
