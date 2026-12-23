package com.smsoft.carnavigationhelper.vehicle.ui

import com.smsoft.carnavigationhelper.vehicle.DtcRecord
import com.smsoft.carnavigationhelper.vehicle.PollProfile
import com.smsoft.carnavigationhelper.vehicle.SignalIds

// The signals each tab reads, in tile order: the same tabs, tiles and order as the adapter's web page (tab audit and firmware
// contract 2026-12-10). A tile whose signal the real car has no source for (CHARGE_STATE, DRIVE_STATE, CELL_T_MIN, CELL_T_MAX)
// is in no list; the ids stay in the catalogue and on the wire (never reused).
object VehicleTabTiles {
    val CAR: List<Int> = listOf(
        SignalIds.SOC_DISPLAY, SignalIds.SOC_BMS,
        SignalIds.HV_POWER, SignalIds.CHARGE_POWER,
        SignalIds.HV_TEMP_MIN, SignalIds.HV_TEMP_MAX,
        SignalIds.V12_CAR, SignalIds.V12_SOC_EST,
        SignalIds.SPEED, SignalIds.OUTSIDE_TEMP,
        SignalIds.ODOMETER, SignalIds.RANGE_REMAINING,
    )

    /** Needs the CHARGING poll set (the tab asks for it by itself). */
    val CHARGE_ONLY: List<Int> = listOf(
        SignalIds.CHG_LIMIT_A, SignalIds.OBC_DC_CURRENT, SignalIds.OBC_OUT_VOLTAGE, SignalIds.SOCKET_TEMP, SignalIds.CABLE_PROX,
    )

    val CHARGE: List<Int> = listOf(
        SignalIds.SOC_DISPLAY, SignalIds.HV_CURRENT, SignalIds.SPEED, SignalIds.CHARGE_POWER,
        SignalIds.HV_TEMP_MIN, SignalIds.HV_TEMP_MAX, SignalIds.ENERGY_NOW, SignalIds.SOC_BMS, SignalIds.HV_VOLTAGE,
    ) + CHARGE_ONLY

    val BATTERY: List<Int> = listOf(
        SignalIds.CELL_V_DELTA, SignalIds.CELL_V_MIN, SignalIds.CELL_V_MAX, SignalIds.CELL_V_MIN_NO, SignalIds.CELL_V_MAX_NO,
        SignalIds.CELL_SOC_MIN, SignalIds.CELL_SOC_MAX, SignalIds.ENERGY_NOW, SignalIds.SOC_DISPLAY, SignalIds.ENERGY_MAX,
        SignalIds.ENERGY_IN_TOTAL, SignalIds.ENERGY_OUT_TOTAL,
        SignalIds.V12_CAR, SignalIds.V12_SOC_EST, SignalIds.V12_TEMP, SignalIds.V12_CURRENT,
    )

    /** Signals the real car never answers: not on any tab. */
    val NEVER_READ: Set<Int> = setOf(SignalIds.CELL_T_MIN, SignalIds.CELL_T_MAX, SignalIds.CHARGE_STATE, SignalIds.DRIVE_STATE)

    fun profileOf(tab: VehicleTab): PollProfile = VehicleUiModel.wishFor(tab)
}

// Fault codes as the web page groups them: failing now first, then the stored ones (ECU order kept inside both)
object DtcGroups {
    fun split(records: List<DtcRecord>): Pair<List<DtcRecord>, List<DtcRecord>> = records.partition { it.active }
}
