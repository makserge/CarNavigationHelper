package com.smsoft.carnavigationhelper.trips

/** A finished trip, in the units of the trip API. */
data class Trip(
    val id: String,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val startLat: Double,
    val startLon: Double,
    val endLat: Double,
    val endLon: Double,
    val distanceM: Double,
    val durationS: Long,
    val energyKwh: Double? = null,
    val socStart: Double? = null,
    val socEnd: Double? = null,
    val avgConsumptionKwhPer100Km: Double? = null,
    val extTempC: Double? = null,
    /** Polyline, precision 6. */
    val shape: String? = null,
    val source: String = "car-app",
    val vehicle: String? = null,
    /**
     * The end SOC / odometer were not live at the end of the trip (app unfocused, no live data): they are the last known values.
     * [endEstimateAgeS] is their age then. Sent as end_estimated / end_age_s (add-on 0.0.10 and later; older ones ignore them).
     */
    val endEstimated: Boolean = false,
    val endEstimateAgeS: Long? = null,
)
