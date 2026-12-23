package com.smsoft.carnavigationhelper.trips

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.temporal.ChronoUnit

/** Trip to the JSON of the trip API (docs/TRIPS_API.md of the add-on). Null optional fields are omitted. */
object TripSerializer {
    const val SOURCE = "car-app"

    fun iso(ms: Long): String = Instant.ofEpochMilli(ms).truncatedTo(ChronoUnit.SECONDS).toString()

    fun toJson(trip: Trip): JsonObject = buildJsonObject {
        put("id", trip.id.lowercase())
        put("started_at", iso(trip.startedAtMs))
        put("ended_at", iso(trip.endedAtMs))
        put("start_lat", trip.startLat)
        put("start_lon", trip.startLon)
        put("end_lat", trip.endLat)
        put("end_lon", trip.endLon)
        put("distance_m", trip.distanceM)
        put("duration_s", trip.durationS)
        trip.energyKwh?.let { put("energy_kwh", it) }
        trip.socStart?.let { put("soc_start", it) }
        trip.socEnd?.let { put("soc_end", it) }
        trip.avgConsumptionKwhPer100Km?.let { put("avg_consumption_kwh_per_100km", it) }
        trip.extTempC?.let { put("ext_temp_c", it) }
        trip.shape?.let { put("shape", it) }
        put("source", trip.source.ifEmpty { SOURCE })
        trip.vehicle?.let { put("vehicle", it) }
        // Add-on 0.0.10 and later: the end SOC / odometer were not live (last known values). Older add-ons ignore unknown fields
        put("end_estimated", trip.endEstimated)
        trip.endEstimateAgeS?.let { put("end_age_s", it) }
    }

    fun toJsonArray(trips: List<JsonElement>): String = JsonArray(trips).toString()

    private val UUID_RE = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    /** The first contract violation of the trip as text, or null when the add-on would accept it. */
    fun validate(trip: Trip): String? {
        fun bad(v: Double, r: ClosedFloatingPointRange<Double>) = v.isNaN() || v.isInfinite() || v !in r
        if (!UUID_RE.matches(trip.id)) return "id is not a uuid"
        val years = Instant.parse("2000-01-01T00:00:00Z").toEpochMilli()..Instant.parse("2100-12-31T23:59:59Z").toEpochMilli()
        if (trip.startedAtMs !in years || trip.endedAtMs !in years) return "time out of range"
        if (iso(trip.endedAtMs) < iso(trip.startedAtMs)) return "ended_at before started_at"
        if (bad(trip.startLat, -90.0..90.0) || bad(trip.endLat, -90.0..90.0)) return "latitude out of range"
        if (bad(trip.startLon, -180.0..180.0) || bad(trip.endLon, -180.0..180.0)) return "longitude out of range"
        if (bad(trip.distanceM, 0.0..5_000_000.0)) return "distance_m out of range"
        if (trip.durationS !in 0L..604_800L) return "duration_s out of range"
        if (trip.energyKwh?.let { bad(it, -100.0..1000.0) } == true) return "energy_kwh out of range"
        if (trip.socStart?.let { bad(it, 0.0..100.0) } == true) return "soc_start out of range"
        if (trip.socEnd?.let { bad(it, 0.0..100.0) } == true) return "soc_end out of range"
        if (trip.avgConsumptionKwhPer100Km?.let { bad(it, -200.0..1000.0) } == true) return "consumption out of range"
        if (trip.extTempC?.let { bad(it, -90.0..70.0) } == true) return "ext_temp_c out of range"
        val shape = trip.shape
        if (shape != null && (shape.length > 500_000 || shape.any { it.code !in 63..126 })) return "shape not usable"
        if (trip.source.length !in 1..64) return "source length"
        if ((trip.vehicle?.length ?: 0) > 64) return "vehicle too long"
        if (trip.endEstimateAgeS?.let { it !in 0L..604_800L } == true) return "end_age_s out of range"
        return null
    }
}
