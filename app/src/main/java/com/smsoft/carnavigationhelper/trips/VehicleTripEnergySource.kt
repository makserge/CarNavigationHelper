package com.smsoft.carnavigationhelper.trips

import com.smsoft.carnavigationhelper.vehicle.AdapterChoice
import com.smsoft.carnavigationhelper.vehicle.CarState
import com.smsoft.carnavigationhelper.vehicle.ChargeState
import com.smsoft.carnavigationhelper.vehicle.Freshness
import com.smsoft.carnavigationhelper.vehicle.LinkState
import com.smsoft.carnavigationhelper.vehicle.SignalIds
import com.smsoft.carnavigationhelper.vehicle.SignalState
import com.smsoft.carnavigationhelper.vehicle.VehicleClock
import com.smsoft.carnavigationhelper.vehicle.VehicleLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Trip energy from the vehicle link. Only live values count: a signal that is stale, invalid, missing, lost with the
 * link or marked mock is left out, and while the link is mock nothing at all is returned (INV-17: mock data never
 * reaches the trip recorder). Values outside their physical range are dropped one by one.
 *
 * The spec gives no reason to prefer SOC_BMS, so the displayed SOC is used (SOC_BMS "may exceed display SOC").
 * The energy counter is net: ENERGY_OUT_TOTAL minus ENERGY_IN_TOTAL, taken only when both are live, so that the two
 * ends of a trip are always built the same way.
 *
 * End of a trip ([endSnapshot]): while the app is unfocused CAN is silent and nothing is live. The last fresh SOC and odometer
 * are kept (with the time they were read: from the signals collected in [scope] and from every [snapshot]) and fill what is
 * missing at the end, flagged through [EnergySnapshot.estimatedAgeMs]. Mock data is never kept. The START of a trip never uses
 * them ([snapshot] is live only).
 */
class VehicleTripEnergySource(
    private val link: VehicleLink,
    private val clock: VehicleClock,
    /** When given, every fresh SOC / odometer is kept as it arrives (not only when a snapshot is taken). */
    scope: CoroutineScope? = null,
    private val batteryKwh: () -> Double = { DEFAULT_BATTERY_KWH },
) : TripEnergySource {
    private class Kept(val value: Double, val atMs: Long)

    @Volatile private var keptSoc: Kept? = null
    @Volatile private var keptOdo: Kept? = null

    init {
        scope?.launch { link.signals.collect { remember(it) } }
    }

    private fun isMockLink(): Boolean = link.dataIsMock.value || link.source.value == AdapterChoice.MOCK

    private fun liveOf(signals: Map<Int, SignalState>, now: Long, id: Int): Double? {
        val s: SignalState = signals[id] ?: return null
        if (s.isMock) return null
        if (s.freshness(now, null) != Freshness.FRESH) return null
        return s.physical?.takeIf { it.isFinite() }
    }

    private fun remember(signals: Map<Int, SignalState>) {
        if (isMockLink()) return
        val now = clock.nowMs()
        liveOf(signals, now, SignalIds.SOC_DISPLAY)?.takeIf { it in 0.0..100.0 }?.let { keptSoc = Kept(it, now) }
        liveOf(signals, now, SignalIds.ODOMETER)?.takeIf { it in 0.0..5_000_000.0 }?.let { keptOdo = Kept(it, now) }
    }

    override fun endSnapshot(): EnergySnapshot? {
        val live = snapshot()
        if (isMockLink()) return null
        val now = clock.nowMs()
        val soc = keptSoc?.takeIf { live?.socPercent == null && now - it.atMs in 0..MAX_ESTIMATE_AGE_MS }
        val odo = keptOdo?.takeIf { live?.odometerKm == null && now - it.atMs in 0..MAX_ESTIMATE_AGE_MS }
        if (soc == null && odo == null) return live
        val age = maxOf(soc?.let { now - it.atMs } ?: 0L, odo?.let { now - it.atMs } ?: 0L)
        val base = live ?: EnergySnapshot(batteryKwh = batteryKwh().takeIf { it in 10.0..200.0 })
        return base.copy(
            socPercent = soc?.value ?: base.socPercent,
            odometerKm = odo?.value ?: base.odometerKm,
            estimatedAgeMs = age,
        )
    }

    override fun snapshot(): EnergySnapshot? {
        if (isMockLink()) return null
        val signals = link.signals.value
        val now = clock.nowMs()
        remember(signals)
        fun live(id: Int): Double? = liveOf(signals, now, id)
        val soc = live(SignalIds.SOC_DISPLAY)?.takeIf { it in 0.0..100.0 }
        val odo = live(SignalIds.ODOMETER)?.takeIf { it in 0.0..5_000_000.0 }
        val temp = live(SignalIds.OUTSIDE_TEMP)?.takeIf { it in -90.0..70.0 }
        val out = live(SignalIds.ENERGY_OUT_TOTAL)?.takeIf { it >= 0.0 }
        val inn = live(SignalIds.ENERGY_IN_TOTAL)?.takeIf { it >= 0.0 }
        val counter = if (out != null && inn != null) (out - inn) / 1000.0 else null // Wh -> kWh
        val capacity = batteryKwh().takeIf { it in 10.0..200.0 }
        val charging = isCharging(live(SignalIds.CHARGE_STATE))
        if (soc == null && odo == null && temp == null && counter == null && !charging) return null
        return EnergySnapshot(
            socPercent = soc,
            odometerKm = odo,
            energyCounterKwh = counter,
            outsideTempC = temp,
            batteryKwh = capacity,
            charging = charging,
        )
    }

    // CHARGE_STATE, or the adapter's car state while the link is up (the real car may have no source for the signal)
    private fun isCharging(chargeState: Double?): Boolean {
        val state = chargeState?.let { ChargeState.fromValue(it.toInt()) }
        if (state == ChargeState.AC || state == ChargeState.DC) return true
        if (link.connectionState.value != LinkState.CONNECTED) return false
        val car = link.status.value?.takeIf { !it.mock }?.carState
        return car == CarState.CHARGING_AC || car == CarState.CHARGING_DC
    }

    companion object {
        /** ID.3 Pure usable capacity, used when no setting is given. The app passes the battery setting (EvPreferencesRepository.batteryKwh). */
        const val DEFAULT_BATTERY_KWH = 58.0

        /** A kept SOC / odometer older than this is not used for the end of a trip. */
        const val MAX_ESTIMATE_AGE_MS = 12 * 3_600_000L
    }
}
