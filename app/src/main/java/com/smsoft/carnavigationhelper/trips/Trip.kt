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
)
