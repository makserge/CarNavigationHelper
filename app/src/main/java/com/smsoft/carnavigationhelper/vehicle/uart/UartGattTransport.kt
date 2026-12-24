package com.smsoft.carnavigationhelper.vehicle.uart

import com.smsoft.carnavigationhelper.vehicle.ControlCommand
import com.smsoft.carnavigationhelper.vehicle.ControlErrors
import com.smsoft.carnavigationhelper.vehicle.VehicleProtocol
import com.smsoft.carnavigationhelper.vehicle.ble.BleEnvironment
import com.smsoft.carnavigationhelper.vehicle.ble.BleVehicleLink
import com.smsoft.carnavigationhelper.vehicle.ble.Cancelable
import com.smsoft.carnavigationhelper.vehicle.ble.GattConnection
import com.smsoft.carnavigationhelper.vehicle.ble.GattEvents
import com.smsoft.carnavigationhelper.vehicle.ble.GattStatus
import com.smsoft.carnavigationhelper.vehicle.ble.GattTransport
import com.smsoft.carnavigationhelper.vehicle.ble.Scheduler
import com.smsoft.carnavigationhelper.vehicle.u8
import java.util.UUID

// A two-way stream of text lines to the program that owns the serial port (see BridgeSocket)
interface LineChannel {
    // Never blocks. Lines sent before onOpen are dropped
    fun send(line: String)

    // Safe to call twice
    fun close()
}

// Called on any thread
interface LineEvents {
    fun onOpen()
    fun onLine(line: String)

    // Not connected, or the connection ended. Comes at most once
    fun onClosed()
}

fun interface LineChannelFactory {
    fun open(events: LineEvents): LineChannel
}

// Nothing to pair, permit or switch on for a wire
object UartEnvironment : BleEnvironment {
    const val ADDRESS = "uart"
    override fun bluetoothEnabled() = true
    override fun hasPermissions() = true
    override fun isBonded(address: String) = true
}

// The GATT operations of BleVehicleLink over the wire, so the connect sequence, version check, reassembly and backoff
// are the same for both adapters. Where the wire has no counterpart:
// - MTU, service discovery and enabling notifications succeed at once (the C3 always sends its notifications);
// - a read or a Control write is repeated every retryMs while no valid answer came (a damaged line is dropped, not
//   reported). The caller's own operation timeout ends it;
// - a silent wire means nothing by itself, so after probeMs without a valid line the Status is read, and after lostMs
//   the link counts as lost.
class UartGattTransport(
    private val factory: LineChannelFactory,
    private val scheduler: Scheduler,
    private val retryMs: Long = 1_200,
    private val probeMs: Long = 10_000,
    private val lostMs: Long = 20_000,
) : GattTransport {

    override fun open(address: String, events: GattEvents): GattConnection = Connection(events).also { it.start() }

    private inner class Connection(private val events: GattEvents) : GattConnection, LineEvents {
        private var channel: LineChannel? = null
        private var up = false
        private var closed = false
        // The one operation that waits for an answer (the caller runs one at a time): a read, or a write with its opcode
        private var reading: UUID? = null
        private var writing: Int? = null
        private var resent = false
        private var opTimer: Cancelable? = null
        private var silenceTimer: Cancelable? = null

        fun start() {
            channel = factory.open(this)
        }

        // ---- LineEvents: moved onto the logic thread ----

        override fun onOpen() = scheduler.post {
            if (closed || up) return@post
            up = true
            heard()
            events.onConnectionChange(true, GattStatus.SUCCESS)
        }

        override fun onClosed() = scheduler.post { lost() }

        override fun onLine(line: String) = scheduler.post {
            val frame = UartWire.decode(line)
            if (closed || !up || frame == null) return@post
            heard()
            when (frame.op) {
                UartWire.OP_NOTIFY -> events.onNotification(frame.uuid, frame.payload)
                UartWire.OP_VALUE ->
                    if (frame.uuid == BleVehicleLink.UUID_CONTROL) {
                        onWriteResult(frame.payload)
                    } else if (frame.uuid == reading) {
                        endOp()
                        events.onRead(frame.uuid, frame.payload, GattStatus.SUCCESS)
                    } else if (frame.uuid == BleVehicleLink.UUID_STATUS) {
                        events.onNotification(frame.uuid, frame.payload) // the reply to a probe
                    }
            }
        }

        private fun onWriteResult(answer: ByteArray) {
            if (answer.size != 2 || answer.u8(0) != writing) return
            val result = answer.u8(1)
            // "Too fast" for a repeated write: the first one was accepted, only its answer was lost
            val repeated = resent && result == ControlErrors.RATE_LIMITED
            endOp()
            events.onWrite(BleVehicleLink.UUID_CONTROL, if (repeated) GattStatus.SUCCESS else result)
        }

        private fun lost() {
            if (closed) return
            stop()
            events.onConnectionChange(false, GattStatus.SUCCESS)
        }

        private fun heard() {
            silenceTimer?.cancel()
            silenceTimer = scheduler.postDelayed(probeMs) {
                if (opTimer == null) channel?.send(UartWire.encode(BleVehicleLink.UUID_STATUS, UartWire.OP_READ))
                silenceTimer = scheduler.postDelayed(lostMs - probeMs) { lost() }
            }
        }

        // ---- GattConnection ----

        override fun requestMtu(mtu: Int) = later { events.onMtu(VehicleProtocol.REQUESTED_MTU, GattStatus.SUCCESS) }

        override fun discoverServices() = later { events.onServicesDiscovered(ok = true, complete = true) }

        override fun enableNotifications(uuid: UUID) = later { events.onNotifyEnabled(uuid, GattStatus.SUCCESS) }

        override fun read(uuid: UUID): Boolean {
            if (closed || !up) return false
            endOp()
            reading = uuid
            sendUntilAnswered(UartWire.encode(uuid, UartWire.OP_READ))
            return true
        }

        private fun sendUntilAnswered(line: String) {
            channel?.send(line)
            opTimer = scheduler.postDelayed(retryMs) {
                resent = true
                sendUntilAnswered(line)
            }
        }

        private fun endOp() {
            opTimer?.cancel()
            opTimer = null
            reading = null
            writing = null
            resent = false
        }

        override fun write(uuid: UUID, data: ByteArray): Boolean {
            if (closed || !up || uuid != BleVehicleLink.UUID_CONTROL || data.isEmpty()) return false
            endOp()
            writing = data.u8(0)
            sendUntilAnswered(UartWire.encode(uuid, UartWire.OP_WRITE, data))
            return true
        }

        // The answer comes after the caller has returned, as it does from the Bluetooth stack
        private fun later(answer: () -> Unit): Boolean {
            if (closed || !up) return false
            scheduler.postDelayed(0) { if (!closed) answer() }
            return true
        }

        // The bridge keeps the wire and its heartbeat up, so the C3 does not notice that the app is gone: tell it, and
        // it ends its reads at once as after a lost Bluetooth link. The line still goes out before the channel closes
        override fun disconnect() {
            if (up && !closed) {
                channel?.send(UartWire.encode(BleVehicleLink.UUID_CONTROL, UartWire.OP_WRITE, ControlCommand.RequestDisconnect.toBytes()))
            }
            stop()
        }

        override fun close() = stop()

        private fun stop() {
            closed = true
            endOp()
            silenceTimer?.cancel()
            silenceTimer = null
            channel?.close()
            channel = null
        }
    }
}
