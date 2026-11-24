package com.smsoft.carnavigationhelper.trips

import com.smsoft.carnavigationhelper.vehicle.AdapterChoice
import com.smsoft.carnavigationhelper.vehicle.Freshness
import com.smsoft.carnavigationhelper.vehicle.SignalIds
import com.smsoft.carnavigationhelper.vehicle.SignalState
import com.smsoft.carnavigationhelper.vehicle.VehicleClock
import com.smsoft.carnavigationhelper.vehicle.VehicleLink

/**
 * Trip energy from the vehicle link. Only live values count: a signal that is stale, invalid, missing, lost with the
 * link or marked mock is left out, and while the link is mock nothing at all is returned (INV-17: mock data never
 * reaches the trip recorder). Values outside their physical range are dropped one by one.
 *
 * The spec gives no reason to prefer SOC_BMS, so the displayed SOC is used (SOC_BMS "may exceed display SOC").
 * The energy counter is net: ENERGY_OUT_TOTAL minus ENERGY_IN_TOTAL, taken only when both are live, so that the two
 * ends of a trip are always built the same way.
 */
class VehicleTripEnergySource(
    private val link: VehicleLink,
    private val clock: VehicleClock,
    private val batteryKwh: () -> Double = { DEFAULT_BATTERY_KWH },
) : TripEnergySource {

    override fun snapshot(): EnergySnapshot? {
        if (link.dataIsMock.value || link.source.value == AdapterChoice.MOCK) return null
        val signals = link.signals.value
        val now = clock.nowMs()
        fun live(id: Int): Double? {
            val s: SignalState = signals[id] ?: return null
            if (s.isMock) return null
            if (s.freshness(now, null) != Freshness.FRESH) return null
            return s.physical?.takeIf { it.isFinite() }
        }
        val soc = live(SignalIds.SOC_DISPLAY)?.takeIf { it in 0.0..100.0 }
        val odo = live(SignalIds.ODOMETER)?.takeIf { it in 0.0..5_000_000.0 }
        val temp = live(SignalIds.OUTSIDE_TEMP)?.takeIf { it in -90.0..70.0 }
        val out = live(SignalIds.ENERGY_OUT_TOTAL)?.takeIf { it >= 0.0 }
        val inn = live(SignalIds.ENERGY_IN_TOTAL)?.takeIf { it >= 0.0 }
        val counter = if (out != null && inn != null) (out - inn) / 1000.0 else null // Wh -> kWh
        val capacity = batteryKwh().takeIf { it in 10.0..200.0 }
        if (soc == null && odo == null && temp == null && counter == null) return null
        return EnergySnapshot(
            socPercent = soc,
            odometerKm = odo,
            energyCounterKwh = counter,
            outsideTempC = temp,
            batteryKwh = capacity,
        )
    }

    companion object {
        /** ID.3 Pure usable capacity, used when no setting is given. The app passes the battery setting (EvPreferencesRepository.batteryKwh). */
        const val DEFAULT_BATTERY_KWH = 58.0
    }
}
