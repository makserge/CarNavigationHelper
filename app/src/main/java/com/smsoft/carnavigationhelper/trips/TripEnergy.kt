package com.smsoft.carnavigationhelper.trips

/**
 * What the car reports at one moment. Every value may be unknown.
 * [energyCounterKwh] is a cumulative consumed-energy counter (it only grows while driving, regeneration lowers it),
 * so the difference between two snapshots is the energy of the trip.
 */
data class EnergySnapshot(
    val socPercent: Double? = null,
    val odometerKm: Double? = null,
    val energyCounterKwh: Double? = null,
    val outsideTempC: Double? = null,
    /** Usable battery capacity, used to derive energy from the SOC difference when there is no counter. */
    val batteryKwh: Double? = null,
    /** Null = every value is live. Else the SOC / odometer are the last known ones and this is the age of the oldest of them. */
    val estimatedAgeMs: Long? = null,
    /** The car is charging right now (live, real data only). */
    val charging: Boolean = false,
)

/** Source of vehicle data for trips. The vehicle data feature plugs in here later. */
interface TripEnergySource {
    /** The current values, or null when the car is not connected or there is no data. */
    fun snapshot(): EnergySnapshot?

    /**
     * The values for the END of a trip: live ones, and where they are missing (app unfocused: CAN silent, no live data) the last
     * known SOC / odometer with their age ([EnergySnapshot.estimatedAgeMs] set). Default: live only.
     */
    fun endSnapshot(): EnergySnapshot? = snapshot()
}

/** Default: no vehicle data, trips are recorded with distance, time and shape only. */
object NoEnergySource : TripEnergySource {
    override fun snapshot(): EnergySnapshot? = null
}
