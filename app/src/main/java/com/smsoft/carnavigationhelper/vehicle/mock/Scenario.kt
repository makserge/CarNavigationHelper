package com.smsoft.carnavigationhelper.vehicle.mock

import com.smsoft.carnavigationhelper.vehicle.AdapterState
import com.smsoft.carnavigationhelper.vehicle.SignalCatalogue
import com.smsoft.carnavigationhelper.vehicle.VehicleProtocol

class ScenarioFormatException(message: String) : Exception(message)

enum class UdsMode { OK, TIMEOUT, NRC22, NRC31 }

// One keyframe with every blank cell already filled from the row before (section 5.1: "values hold or ramp to the
// next row"). mode says how this row goes on to the next one: step = hold, ramp = interpolate numbers linearly.
// signals holds only the signals that have a value by this row; a signal without a value yet is not sent
data class ScenarioRow(
    val tMs: Long,
    val ramp: Boolean,
    val busFps: Double,
    val v12mV: Double,
    val busErr: Boolean,
    val uds: UdsMode,
    val bleUp: Boolean,
    val expectState: AdapterState,
    val signals: Map<String, Double>,
)

// The values of a scenario at one time. rowIndex is the keyframe the time is in (for "once per row" events)
data class ScenarioSample(
    val tMs: Long,
    val rowIndex: Int,
    val busFps: Double,
    val v12mV: Double,
    val busErr: Boolean,
    val uds: UdsMode,
    val bleUp: Boolean,
    val expectState: AdapterState,
    val signals: Map<String, Double>,
)

class Scenario(
    val id: Int,
    val name: String,
    val protoMajor: Int,
    val protoMinor: Int,
    val rows: List<ScenarioRow>,
    val ignoredColumns: List<String> = emptyList(),
) {
    init {
        require(rows.isNotEmpty()) { "scenario without rows" }
    }

    val durationMs: Long get() = rows.last().tMs

    // After the last row the last values hold (no looping)
    fun sampleAt(tMs: Long): ScenarioSample {
        val t = maxOf(0L, tMs)
        var i = 0
        while (i + 1 < rows.size && rows[i + 1].tMs <= t) i++
        val a = rows[i]
        val b = rows.getOrNull(i + 1)
        if (!a.ramp || b == null) {
            return ScenarioSample(t, i, a.busFps, a.v12mV, a.busErr, a.uds, a.bleUp, a.expectState, a.signals)
        }
        val f = (t - a.tMs).toDouble() / (b.tMs - a.tMs)
        fun lerp(x: Double, y: Double) = x + (y - x) * f
        // Enum signals (charge state, drive state) hold: 1.98 is not a state
        val signals = a.signals.mapValues { (name, v) ->
            if (SignalCatalogue.byName(name)?.isEnum == true) v else b.signals[name]?.let { lerp(v, it) } ?: v
        }
        return ScenarioSample(
            t, i, lerp(a.busFps, b.busFps), lerp(a.v12mV, b.v12mV), a.busErr, a.uds, a.bleUp, a.expectState, signals,
        )
    }
}

// The shared scenario CSV (section 5.1), as the app reads it. Format of this implementation:
//   line 1:  #carnav-scenario proto=<major>.<minor> id=<n> name=<name>       (further # lines are comments)
//   line 2:  column header: t_s,mode,bus_fps,v12_mV,bus_err,uds,ble,<SIGNAL_NAME>...,expect_state
//   rows:    one keyframe each; a blank cell keeps the value of the row before (the first row must fill every
//            non-signal column; a signal column may stay blank until the signal first appears)
// The column order is free, columns are found by name. A column the app does not know is ignored (newer minor).
// A newer proto major is refused (section 6). t_s must strictly increase.
object ScenarioCsv {
    private val META = Regex("""^#\s*carnav-scenario\s+(.*)$""")
    private val BASE_COLUMNS = listOf("t_s", "mode", "bus_fps", "v12_mV", "bus_err", "uds", "ble", "expect_state")

    fun parse(text: String): Scenario {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val metaLine = lines.firstOrNull { META.matches(it) }
            ?: throw ScenarioFormatException("missing #carnav-scenario header line")
        val meta = META.matchEntire(metaLine)!!.groupValues[1].split(Regex("\\s+")).filter { it.contains('=') }
            .associate { it.substringBefore('=') to it.substringAfter('=') }
        val proto = meta["proto"] ?: throw ScenarioFormatException("missing proto=")
        val major = proto.substringBefore('.').toIntOrNull() ?: throw ScenarioFormatException("bad proto $proto")
        val minor = proto.substringAfter('.', "0").toIntOrNull() ?: throw ScenarioFormatException("bad proto $proto")
        if (major > VehicleProtocol.MAJOR) throw ScenarioFormatException("scenario protocol major $major is newer than ${VehicleProtocol.MAJOR}")
        val id = meta["id"]?.toIntOrNull() ?: throw ScenarioFormatException("missing id=")
        val name = meta["name"] ?: throw ScenarioFormatException("missing name=")

        val data = lines.filter { !it.startsWith("#") }
        if (data.size < 2) throw ScenarioFormatException("no rows")
        val header = data[0].split(',').map { it.trim() }
        for (c in BASE_COLUMNS) if (c !in header) throw ScenarioFormatException("missing column $c")
        val signalColumns = header.filter { it !in BASE_COLUMNS && SignalCatalogue.byName(it) != null }
        val ignored = header.filter { it !in BASE_COLUMNS && SignalCatalogue.byName(it) == null }
        val idx = header.withIndex().associate { it.value to it.index }

        val rows = ArrayList<ScenarioRow>()
        for ((n, line) in data.drop(1).withIndex()) {
            val cells = line.split(',').map { it.trim() }
            if (cells.size != header.size) throw ScenarioFormatException("row ${n + 1}: ${cells.size} cells, header has ${header.size}")
            val prev = rows.lastOrNull()
            fun cell(col: String): String = cells[idx.getValue(col)]
            fun num(col: String, fallback: Double?): Double {
                val s = cell(col)
                if (s.isEmpty()) return fallback ?: throw ScenarioFormatException("row ${n + 1}: $col is required in the first row")
                return s.toDoubleOrNull() ?: throw ScenarioFormatException("row ${n + 1}: bad number '$s' in $col")
            }

            val tS = cell("t_s").toDoubleOrNull() ?: throw ScenarioFormatException("row ${n + 1}: bad t_s")
            val tMs = Math.round(tS * 1000)
            if (prev != null && tMs <= prev.tMs) throw ScenarioFormatException("row ${n + 1}: t_s must increase")
            val mode = when (cell("mode").ifEmpty { if (prev?.ramp == true) "ramp" else "step" }.lowercase()) {
                "step" -> false
                "ramp" -> true
                else -> throw ScenarioFormatException("row ${n + 1}: mode must be step or ramp")
            }
            val udsText = cell("uds").lowercase()
            val uds = if (udsText.isEmpty()) prev?.uds ?: throw ScenarioFormatException("row ${n + 1}: uds required")
            else when (udsText) {
                "ok" -> UdsMode.OK
                "timeout" -> UdsMode.TIMEOUT
                "nrc22" -> UdsMode.NRC22
                "nrc31" -> UdsMode.NRC31
                else -> throw ScenarioFormatException("row ${n + 1}: bad uds '$udsText'")
            }
            val bleText = cell("ble").lowercase()
            val ble = if (bleText.isEmpty()) prev?.bleUp ?: throw ScenarioFormatException("row ${n + 1}: ble required")
            else when (bleText) {
                "up" -> true
                "drop" -> false
                else -> throw ScenarioFormatException("row ${n + 1}: bad ble '$bleText'")
            }
            val stateText = cell("expect_state").uppercase()
            val state = if (stateText.isEmpty()) prev?.expectState ?: throw ScenarioFormatException("row ${n + 1}: expect_state required")
            else AdapterState.entries.firstOrNull { it.name == stateText }
                ?: throw ScenarioFormatException("row ${n + 1}: bad expect_state '$stateText'")
            val errText = cell("bus_err")
            val busErr = if (errText.isEmpty()) prev?.busErr ?: throw ScenarioFormatException("row ${n + 1}: bus_err required")
            else when (errText) {
                "0" -> false
                "1" -> true
                else -> throw ScenarioFormatException("row ${n + 1}: bus_err must be 0 or 1")
            }
            val signals = HashMap<String, Double>(prev?.signals ?: emptyMap())
            for (c in signalColumns) {
                val s = cell(c)
                if (s.isNotEmpty()) signals[c] = s.toDoubleOrNull() ?: throw ScenarioFormatException("row ${n + 1}: bad number '$s' in $c")
            }
            rows += ScenarioRow(
                tMs = tMs,
                ramp = mode,
                busFps = num("bus_fps", prev?.busFps),
                v12mV = num("v12_mV", prev?.v12mV),
                busErr = busErr,
                uds = uds,
                bleUp = ble,
                expectState = state,
                signals = signals,
            )
        }
        return Scenario(id, name, major, minor, rows, ignored)
    }
}
