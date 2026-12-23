package com.smsoft.carnavigationhelper.nav

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RouteMemoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val shape = (0..40).map { RoutePoint(49.0 + it * 0.001, 12.0) } // about 4.45 km north

    private fun record(ts: Long, progress: Double = 1000.0) = RerouteRecord(
        timeMs = ts,
        origin = RoutePoint(49.0, 12.0),
        destination = RoutePoint(49.04, 12.0),
        deviation = RoutePoint(49.009123456, 12.000987654),
        progressMeters = progress,
        street = "B 85",
        abandoned = RouteMemory.abandonedAhead(RouteGeometry(shape), progress),
    )

    @Test
    fun aLineHasTheCellsTheDeviationAndTheAbandonedShape() {
        val o = Json.parseToJsonElement(RouteMemory.line(record(1234L))).jsonObject
        assertEquals("1234", o["ts"]!!.jsonPrimitive.content)
        assertEquals(RouteMemory.cell(RoutePoint(49.0, 12.0)), o["origin"]!!.jsonPrimitive.content)
        assertEquals(RouteMemory.cell(RoutePoint(49.04, 12.0)), o["dest"]!!.jsonPrimitive.content)
        assertEquals("1000", o["progress_m"]!!.jsonPrimitive.content)
        assertEquals("B 85", o["street"]!!.jsonPrimitive.content)
        val dev = o["dev"]!!.jsonArray
        assertEquals(49.00912, dev[0].jsonPrimitive.content.toDouble(), 1e-9)
        val abandoned = o["abandoned"]!!.jsonArray
        // 1.5 km every 100 m: 15 points plus the end
        assertEquals(16, abandoned.size)
        val firstLat = abandoned[0].jsonArray[0].jsonPrimitive.content.toDouble()
        val lastLat = abandoned.last().jsonArray[0].jsonPrimitive.content.toDouble()
        assertEquals(1500.0, (lastLat - firstLat) * 111_195.0, 20.0)
    }

    @Test
    fun nearbyPlacesShareACellFarOnesDoNot() {
        // two places inside the same cell: 30 m and 200 m from its south-west corner
        val (lat, lon) = RouteMemory.cell(RoutePoint(49.0001, 12.0001)).split(",").map { it.toDouble() }
        val near = RoutePoint(lat + 30.0 / 111_320.0, lon + 30.0 / 73_000.0)
        val far = RoutePoint(lat + 200.0 / 111_320.0, lon + 200.0 / 73_000.0)
        assertEquals(RouteMemory.cell(near), RouteMemory.cell(far))
        assertTrue(RouteMemory.cell(RoutePoint(49.0001, 12.0001)) != RouteMemory.cell(RoutePoint(49.0101, 12.0001)))
    }

    @Test
    fun theAbandonedShapeStopsAtTheEndOfTheRoute() {
        val total = RouteGeometry(shape).totalMeters
        val pts = RouteMemory.abandonedAhead(RouteGeometry(shape), total - 250.0)
        assertEquals(4, pts.size) // -250, -150, -50, end
        assertEquals(shape.last().lat, pts.last().lat, 1e-9)
    }

    @Test
    fun theStoreKeepsTheNewestLinesOnly() {
        val file = File(tmp.root, RouteMemory.FILE_NAME)
        val store = RouteMemoryStore(file, maxLines = 5)
        for (i in 1..8) store.record(record(i.toLong()))
        val lines = file.readLines().filter { it.isNotBlank() }
        assertEquals(5, lines.size)
        assertEquals(listOf("4", "5", "6", "7", "8"), lines.map { Json.parseToJsonElement(it).jsonObject["ts"]!!.jsonPrimitive.content })
        assertEquals(lines, store.lines())
    }

    @Test
    fun theDefaultCapIsTwoHundred() {
        val store = RouteMemoryStore.inFilesDir(tmp.root)
        for (i in 1..205) store.append("{\"ts\":$i}")
        val lines = store.lines()
        assertEquals(RouteMemory.MAX_LINES, lines.size)
        assertEquals("{\"ts\":6}", lines.first())
        assertEquals("{\"ts\":205}", lines.last())
    }
}
