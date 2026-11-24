package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ble.Cancelable
import com.smsoft.carnavigationhelper.vehicle.ble.Scheduler
import com.smsoft.carnavigationhelper.vehicle.mock.Scenario
import com.smsoft.carnavigationhelper.vehicle.mock.ScenarioCsv
import com.smsoft.carnavigationhelper.vehicle.mock.ScenarioSource
import java.io.File

class FakeClock(var now: Long = 0L) : VehicleClock {
    override fun nowMs(): Long = now
}

// Runs post() at once; delayed tasks run when the test advances time
class FakeScheduler : Scheduler {
    private class Timer(val at: Long, val order: Int, val task: () -> Unit) {
        var cancelled = false
    }

    var now = 0L
        private set
    private var counter = 0
    private val timers = ArrayList<Timer>()

    val clock = VehicleClock { now }

    override fun post(task: () -> Unit) = task()

    override fun postDelayed(delayMs: Long, task: () -> Unit): Cancelable {
        val t = Timer(now + delayMs, counter++, task)
        timers += t
        return Cancelable { t.cancelled = true }
    }

    // Delays (from now) of the tasks still waiting
    fun pendingDelays(): List<Long> = timers.filter { !it.cancelled }.map { it.at - now }.sorted()

    fun advance(ms: Long) {
        val target = now + ms
        while (true) {
            val next = timers.filter { !it.cancelled && it.at <= target }.minWithOrNull(compareBy({ it.at }, { it.order }))
                ?: break
            timers.remove(next)
            now = next.at
            next.task()
        }
        now = target
    }
}

// The shipped scenario CSVs (src/main/assets/scenarios), read from the module directory
object Scenarios {
    private fun dir(): File = listOf("src/main/assets/scenarios", "app/src/main/assets/scenarios")
        .map { File(it) }.first { it.isDirectory }

    fun files(): List<File> = dir().listFiles { f -> f.name.endsWith(".csv") }!!.sortedBy { it.name }

    val source = ScenarioSource { files().map { ScenarioCsv.parse(it.readText()) }.sortedBy { it.id } }

    fun byName(name: String): Scenario = source.load().first { it.name == name }
}
