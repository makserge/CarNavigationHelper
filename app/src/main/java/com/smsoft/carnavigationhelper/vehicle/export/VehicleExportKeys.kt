package com.smsoft.carnavigationhelper.vehicle.export

import com.smsoft.carnavigationhelper.vehicle.QualityState
import com.smsoft.carnavigationhelper.vehicle.SignalIds
import com.smsoft.carnavigationhelper.vehicle.SignalState
import com.smsoft.carnavigationhelper.vehicle.Freshness
import com.smsoft.carnavigationhelper.vehicle.SignalCatalogue

/** One exported value: the payload key, the catalogue signal and the accepted range (the add-on rejects a row value outside it). */
data class ExportKey(val key: String, val signalId: Int, val lo: Double, val hi: Double)

/** Signal id to payload key of POST /api/vehicle/samples (add-on docs/VEHICLE_API.md). Pure. */
object VehicleExportKeys {
    val all: List<ExportKey> = listOf(
        ExportKey("soc", SignalIds.SOC_DISPLAY, 0.0, 100.0),
        ExportKey("soc_bms", SignalIds.SOC_BMS, 0.0, 100.0),
        ExportKey("hv_v", SignalIds.HV_VOLTAGE, 0.0, 1000.0),
        ExportKey("hv_a", SignalIds.HV_CURRENT, -1500.0, 1500.0),
        ExportKey("hv_kw", SignalIds.HV_POWER, -400.0, 400.0),
        ExportKey("hv_t_min", SignalIds.HV_TEMP_MIN, -60.0, 150.0),
        ExportKey("hv_t_max", SignalIds.HV_TEMP_MAX, -60.0, 150.0),
        ExportKey("cell_v_min", SignalIds.CELL_V_MIN, 0.0, 6000.0),
        ExportKey("cell_v_max", SignalIds.CELL_V_MAX, 0.0, 6000.0),
        ExportKey("cell_v_delta", SignalIds.CELL_V_DELTA, 0.0, 6000.0),
        ExportKey("v12", SignalIds.V12_CAR, 0.0, 20.0),
        ExportKey("v12_soc", SignalIds.V12_SOC_EST, 0.0, 100.0),
        ExportKey("speed", SignalIds.SPEED, 0.0, 300.0),
        ExportKey("odo", SignalIds.ODOMETER, 0.0, 5_000_000.0),
        ExportKey("temp_out", SignalIds.OUTSIDE_TEMP, -60.0, 150.0),
        ExportKey("range", SignalIds.RANGE_REMAINING, 0.0, 2000.0),
        ExportKey("chg_kw", SignalIds.CHARGE_POWER, -400.0, 400.0),
        ExportKey("e_in_wh", SignalIds.ENERGY_IN_TOTAL, 0.0, 1e12),
        ExportKey("e_out_wh", SignalIds.ENERGY_OUT_TOTAL, 0.0, 1e12),
        ExportKey("charge_state", SignalIds.CHARGE_STATE, 0.0, 255.0),
        ExportKey("drive_state", SignalIds.DRIVE_STATE, 0.0, 255.0),
    )

    /** Floats with at most 3 decimals; whole numbers stay whole. */
    fun round3(v: Double): Double = Math.round(v * 1000.0) / 1000.0

    /**
     * The value to export for [s], or null: only a VALID, FRESH, non-mock value of a link that is not lost, inside the range of its key.
     * Never 0 or null for "unknown": the key is simply left out.
     */
    fun exportable(k: ExportKey, s: SignalState?, nowMs: Long): Double? {
        if (s == null || s.isMock || s.linkLost || s.state != QualityState.VALID) return null
        if (SignalCatalogue.byId(k.signalId) == null) return null
        if (s.freshness(nowMs, null) != Freshness.FRESH) return null
        val v = s.physical ?: return null
        if (v.isNaN() || v.isInfinite() || v < k.lo || v > k.hi) return null
        return round3(v)
    }
}
