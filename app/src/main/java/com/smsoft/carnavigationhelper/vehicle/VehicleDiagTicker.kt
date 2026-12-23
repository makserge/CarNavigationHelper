package com.smsoft.carnavigationhelper.vehicle

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Writes the `veh:` status line of [VehicleDecisionLog] every [intervalMs] while there is something to say (link up or signals held). */
class VehicleDiagTicker(
    private val link: VehicleLink,
    private val clock: VehicleClock,
    private val sink: (String) -> Unit,
    private val scope: CoroutineScope,
    private val intervalMs: Long = 10_000L,
) {
    @Volatile private var ref83 = 0
    @Volatile private var ref84 = 0
    private var started = false

    @Synchronized
    fun start() {
        if (started) return
        started = true
        scope.launch {
            link.controlResults.collect { r ->
                if (r.status == 0x83) ref83++
                if (r.status == 0x84) ref84++
            }
        }
        scope.launch {
            while (true) {
                delay(intervalMs)
                try {
                    line()?.let(sink)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
    }

    /** The line for now, or null when the link is down and nothing was ever received. */
    internal fun line(): String? {
        val now = clock.nowMs()
        val signals = link.signals.value
        val conn = link.connectionState.value
        if (conn == LinkState.DISCONNECTED && signals.isEmpty()) return null
        return VehicleDecisionLog.statusLine(
            fresh = signals.values.count { it.freshness(now, null) == Freshness.FRESH },
            total = signals.size,
            newestAgeMs = signals.values.minOfOrNull { maxOf(0L, now - it.receivedAtMs) },
            link = conn,
            parked = link.standstillParked.value,
            paused = link.pollingParked.value,
            ref83 = ref83,
            ref84 = ref84,
        )
    }
}
