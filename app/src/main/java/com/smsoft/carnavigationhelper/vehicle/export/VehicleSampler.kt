package com.smsoft.carnavigationhelper.vehicle.export

import com.smsoft.carnavigationhelper.vehicle.SignalState
import com.smsoft.carnavigationhelper.vehicle.VehicleClock
import com.smsoft.carnavigationhelper.vehicle.VehicleLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.temporal.ChronoUnit

/** One sampled row: the phone wall clock time and the exported values by payload key. */
class SampleRow(val wallMs: Long, val values: Map<String, Double>) {
    fun toJson(): String {
        val map = LinkedHashMap<String, JsonElement>()
        map["t"] = JsonPrimitive(iso(wallMs))
        for ((k, v) in values) map[k] = JsonPrimitive(v)
        return JsonObject(map).toString()
    }

    companion object {
        fun iso(ms: Long): String = Instant.ofEpochMilli(ms).truncatedTo(ChronoUnit.SECONDS).toString()
    }
}

/**
 * Builds the rows of the export (pure; the clocks are passed in). A row every [DRIVING_PERIOD_MS] while the car drives (own speed above
 * [DRIVING_KMH] or drive state READY), every [STATIONARY_PERIOD_MS] otherwise, never closer than [MIN_GAP_MS]. Only fresh, valid, non-mock
 * signals go in; a link whose data is mock writes nothing at all (INV-17).
 */
class VehicleSampler {
    private var lastMono = Long.MIN_VALUE

    /** The row due now or null. [monoMs] is the vehicle clock (ages), [wallMs] the time stamp of the row. */
    fun sample(monoMs: Long, wallMs: Long, signals: Map<Int, SignalState>, dataIsMock: Boolean): SampleRow? {
        if (dataIsMock) return null
        val values = LinkedHashMap<String, Double>()
        for (k in VehicleExportKeys.all) {
            VehicleExportKeys.exportable(k, signals[k.signalId], monoMs)?.let { values[k.key] = it }
        }
        if (values.isEmpty()) return null
        val period = if (driving(values)) DRIVING_PERIOD_MS else STATIONARY_PERIOD_MS
        if (lastMono != Long.MIN_VALUE && monoMs - lastMono < maxOf(period, MIN_GAP_MS)) return null
        lastMono = monoMs
        return SampleRow(wallMs, values)
    }

    fun reset() {
        lastMono = Long.MIN_VALUE
    }

    private fun driving(values: Map<String, Double>): Boolean =
        (values["speed"] ?: 0.0) > DRIVING_KMH || values["drive_state"] == 2.0

    companion object {
        const val DRIVING_PERIOD_MS = 10_000L
        const val STATIONARY_PERIOD_MS = 60_000L
        const val MIN_GAP_MS = 5_000L
        const val DRIVING_KMH = 3.0
    }
}

/** Runs the sampler once a second while the export is switched on and hands the rows to the queue; flushes the queue every 30 s. */
class VehicleSamplerRunner(
    private val link: VehicleLink,
    private val clock: VehicleClock,
    private val queue: VehicleSampleQueue,
    private val enabled: StateFlow<Boolean>,
    private val scope: CoroutineScope,
    private val wall: () -> Long = System::currentTimeMillis,
) {
    private val sampler = VehicleSampler()
    private var started = false

    @Synchronized
    fun start() {
        if (started) return
        started = true
        scope.launch(Dispatchers.IO) {
            queue.refresh()
            var lastFlush = clock.nowMs()
            while (true) {
                delay(TICK_MS)
                try {
                    val now = clock.nowMs()
                    if (enabled.value) {
                        sampler.sample(now, wall(), link.signals.value, link.dataIsMock.value)?.let { queue.append(it.toJson()) }
                    }
                    if (now - lastFlush >= FLUSH_MS) {
                        lastFlush = now
                        queue.flush()
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("VehicleExport", "sampler tick failed", e)
                }
            }
        }
    }

    private companion object {
        const val TICK_MS = 1_000L
        const val FLUSH_MS = 30_000L
    }
}
