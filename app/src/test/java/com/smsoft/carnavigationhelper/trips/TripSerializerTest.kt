package com.smsoft.carnavigationhelper.trips

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class TripSerializerTest {
    private fun trip(
        id: String = "6F1C2D3E-0000-4000-8000-00000000000A",
        energy: Double? = null,
        shape: String? = null,
    ) = Trip(
        id = id,
        startedAtMs = 1_700_000_000_123L,
        endedAtMs = 1_700_000_600_000L,
        startLat = 48.1,
        startLon = 11.5,
        endLat = 48.2,
        endLon = 11.6,
        distanceM = 12_345.6,
        durationS = 600,
        energyKwh = energy,
        shape = shape,
    )

    private val required = listOf(
        "id", "started_at", "ended_at", "start_lat", "start_lon", "end_lat", "end_lon", "distance_m", "duration_s",
    )

    @Test
    fun requiredFieldsAreAlwaysThere() {
        val json = TripSerializer.toJson(trip())
        for (f in required) assertTrue("missing $f", f in json)
        assertEquals("car-app", json.getValue("source").jsonPrimitive.content)
        assertEquals("6f1c2d3e-0000-4000-8000-00000000000a", json.getValue("id").jsonPrimitive.content)
        assertEquals(600L, json.getValue("duration_s").jsonPrimitive.content.toLong())
        assertEquals(12_345.6, json.getValue("distance_m").jsonPrimitive.doubleOrNull!!, 1e-9)
    }

    @Test
    fun nullableFieldsAreOmitted() {
        val json = TripSerializer.toJson(trip())
        for (f in listOf("energy_kwh", "soc_start", "soc_end", "avg_consumption_kwh_per_100km", "ext_temp_c", "shape", "vehicle")) {
            assertFalse("$f should be omitted", f in json)
        }
        val full = TripSerializer.toJson(
            trip(energy = 3.5, shape = "_p~iF~ps|U").copy(socStart = 80.0, socEnd = 70.0, avgConsumptionKwhPer100Km = 17.0, extTempC = -3.0, vehicle = "ev")
        )
        assertEquals(3.5, full.getValue("energy_kwh").jsonPrimitive.doubleOrNull!!, 1e-9)
        assertEquals("ev", full.getValue("vehicle").jsonPrimitive.content)
        assertEquals("_p~iF~ps|U", full.getValue("shape").jsonPrimitive.content)
        assertEquals(-3.0, full.getValue("ext_temp_c").jsonPrimitive.doubleOrNull!!, 1e-9)
    }

    @Test
    fun timesAreIso8601Utc() {
        val json = TripSerializer.toJson(trip())
        val started = json.getValue("started_at").jsonPrimitive.content
        assertEquals("2023-11-14T22:13:20Z", started)
        assertTrue(started.endsWith("Z"))
        assertEquals(Instant.parse(started).toEpochMilli(), 1_700_000_000_000L)
        assertTrue(json.getValue("ended_at").jsonPrimitive.content >= started)
    }

    @Test
    fun validTripPassesTheContract() {
        assertNull(TripSerializer.validate(trip()))
        assertNull(TripSerializer.validate(trip(energy = -5.0)))
    }

    @Test
    fun rangesOfTheContractAreEnforced() {
        assertNotNull(TripSerializer.validate(trip(id = "not-a-uuid")))
        assertNotNull(TripSerializer.validate(trip().copy(startLat = 90.1)))
        assertNotNull(TripSerializer.validate(trip().copy(endLat = -90.1)))
        assertNotNull(TripSerializer.validate(trip().copy(startLon = 180.1)))
        assertNotNull(TripSerializer.validate(trip().copy(endLon = Double.NaN)))
        assertNotNull(TripSerializer.validate(trip().copy(distanceM = -1.0)))
        assertNotNull(TripSerializer.validate(trip().copy(distanceM = 5_000_001.0)))
        assertNotNull(TripSerializer.validate(trip().copy(distanceM = Double.POSITIVE_INFINITY)))
        assertNotNull(TripSerializer.validate(trip().copy(durationS = 604_801)))
        assertNotNull(TripSerializer.validate(trip().copy(durationS = -1)))
        assertNotNull(TripSerializer.validate(trip().copy(endedAtMs = 1_600_000_000_000L)))
        assertNotNull(TripSerializer.validate(trip().copy(startedAtMs = 0L)))
        assertNotNull(TripSerializer.validate(trip(energy = 1000.1)))
        assertNotNull(TripSerializer.validate(trip().copy(socStart = 100.5)))
        assertNotNull(TripSerializer.validate(trip().copy(socEnd = -0.5)))
        assertNotNull(TripSerializer.validate(trip().copy(avgConsumptionKwhPer100Km = 1001.0)))
        assertNotNull(TripSerializer.validate(trip().copy(extTempC = 71.0)))
        assertNotNull(TripSerializer.validate(trip().copy(vehicle = "x".repeat(65))))
        assertNotNull(TripSerializer.validate(trip().copy(source = "")))
        assertNotNull(TripSerializer.validate(trip(shape = "abc def")))
        assertNotNull(TripSerializer.validate(trip(shape = "a".repeat(500_001))))
        assertNull(TripSerializer.validate(trip(shape = "a".repeat(500_000))))
    }

    @Test
    fun polylineOfTheRecorderUsesAllowedCharacters() {
        val shape = com.smsoft.carnavigationhelper.nav.Polyline.encode(
            listOf(
                com.smsoft.carnavigationhelper.nav.RoutePoint(-33.9, 151.2),
                com.smsoft.carnavigationhelper.nav.RoutePoint(-33.95, 151.25),
            )
        )
        assertNull(TripSerializer.validate(trip(shape = shape)))
    }

    @Test
    fun arrayIsAJsonList() {
        val text = TripSerializer.toJsonArray(listOf(TripSerializer.toJson(trip()), JsonPrimitive(1)))
        assertTrue(text.startsWith("[") && text.endsWith("]"))
    }
}
