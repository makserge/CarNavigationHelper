package com.smsoft.carnavigationhelper.vehicle

// Wire types of a signal value, with the reserved "not available" raw value of each (section 1.2)
enum class SignalType(val size: Int, val notAvailable: Long, val signed: Boolean) {
    U8(1, 0xFF, false),
    U16(2, 0xFFFF, false),
    S16(2, 0x7FFF, true),
    U32(4, 0xFFFFFFFFL, false);

    fun decode(b: ByteArray, offset: Int): Long = when (this) {
        U8 -> b.u8(offset).toLong()
        U16 -> b.u16(offset).toLong()
        S16 -> b.s16(offset).toLong()
        U32 -> b.u32(offset)
    }

    fun encode(w: ByteWriter, raw: Long) {
        when (this) {
            U8 -> w.u8(raw.toInt())
            U16, S16 -> w.u16(raw.toInt())
            U32 -> w.u32(raw)
        }
    }
}

// One row of the signal catalogue (section 2). The physical value is raw / divisor (the spec's scale is 1 / divisor;
// dividing avoids 814 * 0.1 = 81.40000000000001).
// intervalMs is the expected update interval in the DASHBOARD/DRIVING profile, chargingIntervalMs the bracketed one of
// the CHARGING profile. A VALID value is shown as live only while its age stays within 3 x the interval (INV-12).
data class SignalDef(
    val id: Int,
    val name: String,
    val unit: String,
    val type: SignalType,
    val divisor: Int,
    val intervalMs: Long,
    val chargingIntervalMs: Long = intervalMs,
    val isEnum: Boolean = false,
) {
    val scale: Double get() = 1.0 / divisor

    fun toPhysical(raw: Long): Double = raw.toDouble() / divisor

    fun toRaw(physical: Double): Long {
        val r = Math.round(physical * divisor)
        return if (type.signed) r.coerceIn(-0x8000L, 0x7FFEL) else r.coerceIn(0L, type.notAvailable - 1)
    }

    fun staleAfterMs(profile: PollProfile?): Long =
        3 * (if (profile == PollProfile.CHARGING) chargingIntervalMs else intervalMs)

    // Number of decimals worth showing for the scale
    val decimals: Int
        get() = when (divisor) {
            10 -> 1
            100 -> 2
            1000 -> 3
            else -> 0
        }
}

object SignalIds {
    const val SOC_DISPLAY = 0x01
    const val SOC_BMS = 0x02
    const val HV_VOLTAGE = 0x03
    const val HV_CURRENT = 0x04
    const val HV_POWER = 0x05
    const val HV_TEMP_MIN = 0x06
    const val HV_TEMP_MAX = 0x07
    const val CELL_V_MIN = 0x08
    const val CELL_V_MAX = 0x09
    const val CELL_V_DELTA = 0x0A
    const val CELL_T_MIN = 0x0B
    const val CELL_T_MAX = 0x0C
    const val V12_CAR = 0x0D
    const val V12_SOC_EST = 0x0E
    const val V12_ADAPTER = 0x0F
    const val ODOMETER = 0x10
    const val SPEED = 0x11
    const val OUTSIDE_TEMP = 0x12
    const val CHARGE_STATE = 0x13
    const val CHARGE_POWER = 0x14
    const val RANGE_REMAINING = 0x15
    const val ENERGY_IN_TOTAL = 0x16
    const val ENERGY_OUT_TOTAL = 0x17
    const val DRIVE_STATE = 0x18
    const val CELL_COUNT = 0x19
}

// The catalogue as one table. Ids are never reused. CAN ids / DIDs are "TBM" in the spec and do not appear here.
// CELL_COUNT is "once" in the spec: modelled as a 10 minute interval so it can still go stale after a long link loss
object SignalCatalogue {
    private const val DEG_C = "°C"

    val all: List<SignalDef> = listOf(
        SignalDef(SignalIds.SOC_DISPLAY, "SOC_DISPLAY", "%", SignalType.U16, 10, 5_000, 10_000),
        SignalDef(SignalIds.SOC_BMS, "SOC_BMS", "%", SignalType.U16, 10, 5_000, 10_000),
        SignalDef(SignalIds.HV_VOLTAGE, "HV_VOLTAGE", "V", SignalType.U16, 10, 1_000, 5_000),
        SignalDef(SignalIds.HV_CURRENT, "HV_CURRENT", "A", SignalType.S16, 10, 1_000, 5_000),
        SignalDef(SignalIds.HV_POWER, "HV_POWER", "kW", SignalType.S16, 100, 1_000, 5_000),
        SignalDef(SignalIds.HV_TEMP_MIN, "HV_TEMP_MIN", DEG_C, SignalType.S16, 10, 10_000),
        SignalDef(SignalIds.HV_TEMP_MAX, "HV_TEMP_MAX", DEG_C, SignalType.S16, 10, 10_000),
        SignalDef(SignalIds.CELL_V_MIN, "CELL_V_MIN", "mV", SignalType.U16, 1, 10_000, 30_000),
        SignalDef(SignalIds.CELL_V_MAX, "CELL_V_MAX", "mV", SignalType.U16, 1, 10_000, 30_000),
        SignalDef(SignalIds.CELL_V_DELTA, "CELL_V_DELTA", "mV", SignalType.U16, 1, 10_000, 30_000),
        SignalDef(SignalIds.CELL_T_MIN, "CELL_T_MIN", DEG_C, SignalType.S16, 10, 30_000),
        SignalDef(SignalIds.CELL_T_MAX, "CELL_T_MAX", DEG_C, SignalType.S16, 10, 30_000),
        SignalDef(SignalIds.V12_CAR, "V12_CAR", "V", SignalType.U16, 1000, 10_000),
        SignalDef(SignalIds.V12_SOC_EST, "V12_SOC_EST", "%", SignalType.U8, 1, 60_000),
        SignalDef(SignalIds.V12_ADAPTER, "V12_ADAPTER", "V", SignalType.U16, 1000, 1_000),
        SignalDef(SignalIds.ODOMETER, "ODOMETER", "km", SignalType.U32, 10, 60_000),
        SignalDef(SignalIds.SPEED, "SPEED", "km/h", SignalType.U16, 100, 500),
        SignalDef(SignalIds.OUTSIDE_TEMP, "OUTSIDE_TEMP", DEG_C, SignalType.S16, 10, 30_000),
        SignalDef(SignalIds.CHARGE_STATE, "CHARGE_STATE", "", SignalType.U8, 1, 5_000, isEnum = true),
        SignalDef(SignalIds.CHARGE_POWER, "CHARGE_POWER", "kW", SignalType.S16, 100, 2_000, 2_000),
        SignalDef(SignalIds.RANGE_REMAINING, "RANGE_REMAINING", "km", SignalType.U16, 1, 30_000),
        SignalDef(SignalIds.ENERGY_IN_TOTAL, "ENERGY_IN_TOTAL", "Wh", SignalType.U32, 1, 60_000),
        SignalDef(SignalIds.ENERGY_OUT_TOTAL, "ENERGY_OUT_TOTAL", "Wh", SignalType.U32, 1, 60_000),
        SignalDef(SignalIds.DRIVE_STATE, "DRIVE_STATE", "", SignalType.U8, 1, 1_000, isEnum = true),
        SignalDef(SignalIds.CELL_COUNT, "CELL_COUNT", "", SignalType.U8, 1, 600_000),
    )

    private val byId: Map<Int, SignalDef> = all.associateBy { it.id }
    private val byName: Map<String, SignalDef> = all.associateBy { it.name }

    fun byId(id: Int): SignalDef? = byId[id]
    fun byName(name: String): SignalDef? = byName[name]
}

// CHARGE_STATE (0x13) values; anything else is "unknown" (section 6)
enum class ChargeState(val value: Int) {
    UNPLUGGED(0), PLUGGED_IDLE(1), AC(2), DC(3), COMPLETE(4), FAULT(5);

    companion object {
        fun fromValue(v: Int): ChargeState? = entries.firstOrNull { it.value == v }
    }
}

// DRIVE_STATE (0x18) values
enum class DriveState(val value: Int) {
    OFF(0), ACCESSORY(1), READY(2);

    companion object {
        fun fromValue(v: Int): DriveState? = entries.firstOrNull { it.value == v }
    }
}
