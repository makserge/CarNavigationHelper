package com.smsoft.carnavigationhelper.vehicle.uart

import com.smsoft.carnavigationhelper.vehicle.ble.Cancelable
import com.smsoft.carnavigationhelper.vehicle.ble.Scheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Tells the power controller of the CM4 box that a content sync runs (SYNC:1), so it does not cut the power under it,
 * and stops the sync when the controller gives up waiting (SYNC_ABORT). Independent of the chosen vehicle adapter and of
 * the screens. The bridge repeats the state to the C3 and drops it when this process dies, because the sync dies too.
 * Connected only while a sync runs; without the bridge (any other device) the attempts just fail.
 */
class SyncPowerHold(
    private val factory: LineChannelFactory,
    private val syncRunning: Flow<Boolean>,
    private val stopSync: () -> Unit,
    private val scheduler: Scheduler,
    private val scope: CoroutineScope,
    private val retryMs: Long = 10_000,
) {
    private var started = false
    private var running = false
    private var session: Session? = null
    private var retry: Cancelable? = null

    /** Idempotent. */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            syncRunning.distinctUntilChanged().collect { scheduler.post { onRunning(it) } }
        }
    }

    private fun onRunning(value: Boolean) {
        if (running == value) return
        running = value
        if (value) {
            connect()
        } else {
            retry?.cancel()
            retry = null
            session?.let {
                it.channel?.send(UartWire.SYNC_OFF)
                it.channel?.close()
            }
            session = null
        }
    }

    private fun connect() {
        retry = null
        val s = Session()
        session = s
        s.channel = factory.open(s)
    }

    private inner class Session : LineEvents {
        var channel: LineChannel? = null

        override fun onOpen() = scheduler.post { if (session === this) channel?.send(UartWire.SYNC_ON) }

        override fun onLine(line: String) = scheduler.post {
            if (session === this && line == UartWire.SYNC_ABORT) stopSync()
        }

        override fun onClosed() = scheduler.post {
            if (session !== this) return@post
            channel?.close()
            session = null
            retry = scheduler.postDelayed(retryMs) { if (running) connect() }
        }
    }
}
