package com.smsoft.carnavigationhelper.nav

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedLimitsTest {
    // Shaped like the documented trace_attributes answer of Valhalla (only the requested edge attributes)
    private val answer = """
        {
          "units": "kilometers",
          "shape": "abc",
          "edges": [
            {"names": ["Friedenstrasse"], "length": 0.4, "road_class": "residential", "speed_limit": 30,
             "begin_shape_index": 0, "end_shape_index": 5},
            {"names": ["Friedenstrasse"], "length": 0.6, "road_class": "residential", "speed_limit": 30,
             "begin_shape_index": 5, "end_shape_index": 9},
            {"names": ["B 85"], "length": 2.0, "road_class": "primary",
             "begin_shape_index": 9, "end_shape_index": 30},
            {"names": ["A 93"], "length": 10.0, "road_class": "motorway", "speed_limit": "unlimited",
             "begin_shape_index": 30, "end_shape_index": 200},
            {"names": ["A 93"], "length": 5.0, "road_class": "motorway", "speed_limit": 120,
             "begin_shape_index": 200, "end_shape_index": 260}
          ]
        }
    """.trimIndent()

    @Test
    fun parseGivesCumulativeMetersAndMergesEqualNeighbours() {
        val s = SpeedLimits.parse(answer)
        assertEquals(
            listOf(
                SpeedLimitSegment(0.0, 1000.0, 30),
                SpeedLimitSegment(1000.0, 3000.0, null), // untagged
                SpeedLimitSegment(3000.0, 13000.0, null, unlimited = true), // "unlimited" is kept apart from a gap
                SpeedLimitSegment(13000.0, 18000.0, 120),
            ),
            s,
        )
    }

    @Test
    fun unlimitedZeroAndMissingAreNull() {
        val s = SpeedLimits.parse("""{"edges":[{"length":1.0,"speed_limit":0},{"length":1.0,"speed_limit":50}]}""")
        assertEquals(listOf(SpeedLimitSegment(0.0, 1000.0, null), SpeedLimitSegment(1000.0, 2000.0, 50)), s)
    }

    @Test
    fun milesAreConvertedToMetersAndKmh() {
        val s = SpeedLimits.parse("""{"units":"miles","edges":[{"length":1.0,"speed_limit":50}]}""")
        assertEquals(1609.344, s[0].endMeters, 0.001)
        assertEquals(80, s[0].limitKmh)
    }

    @Test
    fun badAnswersGiveNoSegments() {
        assertTrue(SpeedLimits.parse("not json").isEmpty())
        assertTrue(SpeedLimits.parse("""{"error_code":171,"error":"x"}""").isEmpty())
        assertTrue(SpeedLimits.parse("""{"edges":[]}""").isEmpty())
        assertTrue(SpeedLimits.parse("""{"edges":[{"speed_limit":50},{"length":0}]}""").isEmpty())
    }

    @Test
    fun limitAtFindsTheSegment() {
        val s = SpeedLimits.parse(answer)
        assertEquals(30, SpeedLimits.limitAt(s, 0.0))
        assertEquals(30, SpeedLimits.limitAt(s, 999.0))
        assertNull(SpeedLimits.limitAt(s, 1500.0))
        assertEquals(120, SpeedLimits.limitAt(s, 15000.0))
        assertEquals(120, SpeedLimits.limitAt(s, 18000.0))
        assertNull(SpeedLimits.limitAt(s, 18001.0))
        assertNull(SpeedLimits.limitAt(s, -1.0))
        assertNull(SpeedLimits.limitAt(emptyList(), 10.0))
    }

    @Test
    fun scaleToStretchesOnlyWhenPlausible() {
        val s = listOf(SpeedLimitSegment(0.0, 1000.0, 30), SpeedLimitSegment(1000.0, 2000.0, 50))
        val scaled = SpeedLimits.scaleTo(s, 2100.0)
        assertEquals(2100.0, scaled.last().endMeters, 1e-6)
        assertEquals(1050.0, scaled[1].startMeters, 1e-6)
        assertEquals(s, SpeedLimits.scaleTo(s, 5000.0))
        assertEquals(s, SpeedLimits.scaleTo(s, 0.0))
        assertTrue(SpeedLimits.scaleTo(emptyList(), 100.0).isEmpty())
    }

    @Test
    fun requestHasMapSnapAutoCostingAndEdgeFilters() {
        val shape = listOf(RoutePoint(49.0, 11.0), RoutePoint(49.001, 11.0))
        val root = Json.parseToJsonElement(SpeedLimits.requestJson(shape)!!).jsonObject
        assertEquals("map_snap", root["shape_match"]!!.jsonPrimitive.content)
        assertEquals("auto", root["costing"]!!.jsonPrimitive.content)
        assertEquals(2, root["shape"]!!.jsonArray.size)
        val attrs = root["filters"]!!.jsonObject["attributes"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("edge.speed_limit" in attrs && "edge.length" in attrs && "edge.road_class" in attrs)
        assertEquals("include", root["filters"]!!.jsonObject["action"]!!.jsonPrimitive.content)
    }

    @Test
    fun requestNeedsTwoPointsAndThinsLongShapes() {
        assertNull(SpeedLimits.requestJson(listOf(RoutePoint(49.0, 11.0))))
        // 20000 points 11 m apart: thinned to about every 25 m, which fits
        val long = (0 until 20_000).map { RoutePoint(49.0 + it * 0.0001, 11.0) }
        assertNotNull(SpeedLimits.requestJson(long))
        val thin = SpeedLimits.thin(long)
        assertTrue(thin.size < long.size)
        assertEquals(long.first(), thin.first())
        assertEquals(long.last(), thin.last())
        // too long even when thinned
        val huge = (0 until 40_000).map { RoutePoint(49.0 + it * 0.001, 11.0) }
        assertNull(SpeedLimits.requestJson(huge))
    }

    @Test
    fun noSpeedLimitsIsEmpty() = kotlinx.coroutines.runBlocking {
        val r = Route(listOf(RoutePoint(0.0, 0.0), RoutePoint(0.0, 0.1)), emptyList(), 1.0, 1.0)
        assertTrue(NoSpeedLimits.speedLimits(r).isEmpty())
        assertTrue(r.speedLimits.isEmpty())
    }

    @Test
    fun untaggedBuiltUpEdgesGetTheUsualFifty() {
        assertNull(SpeedLimits.builtUpDefault("residential", 1))
        assertNull(SpeedLimits.builtUpDefault("tertiary", 12, "living_street"))
        assertEquals(50, SpeedLimits.builtUpDefault("secondary", 9))
        assertNull(SpeedLimits.builtUpDefault("secondary", 5))
        assertNull(SpeedLimits.builtUpDefault("secondary", null))
        assertNull(SpeedLimits.builtUpDefault("motorway", 12))
        assertNull(SpeedLimits.builtUpDefault("service_other", 12))
        val json = """{"units":"kilometers","edges":[
            {"length":0.5,"road_class":"residential","density":3},
            {"length":0.5,"road_class":"tertiary","density":10,"speed_limit":30},
            {"length":0.5,"road_class":"secondary","density":4}]}"""
        val s = SpeedLimits.parse(json)
        assertEquals(listOf(null, 30, null), s.map { it.limitKmh })
        assertEquals(listOf(false, false, false), s.map { it.inferred })
    }
}
