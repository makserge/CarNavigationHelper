package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ble.BleVehicleLink
import com.smsoft.carnavigationhelper.vehicle.uart.LineChannel
import com.smsoft.carnavigationhelper.vehicle.uart.LineChannelFactory
import com.smsoft.carnavigationhelper.vehicle.uart.LineEvents
import com.smsoft.carnavigationhelper.vehicle.uart.SyncPowerHold
import com.smsoft.carnavigationhelper.vehicle.uart.UartEnvironment
import com.smsoft.carnavigationhelper.vehicle.uart.UartGattTransport
import com.smsoft.carnavigationhelper.vehicle.uart.UartWire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// The wired adapter: line format, the GATT operations over it (with the real BleVehicleLink on top), and SYNC
class UartLinkTest {
    private class Wire(val events: LineEvents) : LineChannel {
        val sent = ArrayList<String>()
        var closed = false
        override fun send(line: String) {
            sent += line
        }

        override fun close() {
            closed = true
        }
    }

    private class Wires : LineChannelFactory {
        val opened = ArrayList<Wire>()
        override fun open(events: LineEvents) = Wire(events).also { opened += it }
    }

    private val scheduler = FakeScheduler()
    private val wires = Wires()
    private val wire get() = wires.opened.last()
    private val link = BleVehicleLink(
        UartGattTransport(wires, scheduler), UartEnvironment, scheduler, scheduler.clock, { UartEnvironment.ADDRESS },
        choice = AdapterChoice.UART,
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    // As firmware-c3 sends it: protocol 1.1, min_app_proto_minor 1, CELL_BLOCK, PASSIVE, UDS_POLL, V12, DTC, CELL_CHUNKS
    private val devInfo = hexToBytes("01 01 01  00 03 00  01 00  01 02 03 04 05 06  01  00  5F 00 00 00")
    private val status = hexToBytes("03 03 03 21 78 37 10 0E 00 00 00 00 01 20 00 00")

    @After
    fun tearDown() = scope.cancel()

    private fun receive(uuid: java.util.UUID, op: Char, data: ByteArray) =
        wire.events.onLine(UartWire.encode(uuid, op, data))

    private fun result(opcode: Int, code: Int) =
        receive(BleVehicleLink.UUID_CONTROL, 'V', byteArrayOf(opcode.toByte(), code.toByte()))

    private fun connect() {
        link.connect()
        wire.events.onOpen()
        scheduler.advance(0)
        receive(BleVehicleLink.UUID_DEVICE_INFO, 'V', devInfo)
        scheduler.advance(0)
        receive(BleVehicleLink.UUID_STATUS, 'V', status)
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
    }

    @Test
    fun crcAndLineFormat() {
        assertEquals(0xF4, UartWire.crc8("123456789")) // CRC-8 check value
        val line = UartWire.encode(BleVehicleLink.UUID_CONTROL, 'W', byteArrayOf(0x01, 0xAB.toByte()))
        assertEquals("@5,W,01AB*%02X".format(UartWire.crc8("5,W,01AB")), line)
        val f = UartWire.decode(line)!!
        assertEquals(BleVehicleLink.UUID_CONTROL, f.uuid)
        assertEquals('W', f.op)
        assertArrayEquals(byteArrayOf(0x01, 0xAB.toByte()), f.payload)
        assertEquals(0, UartWire.decode(UartWire.encode(BleVehicleLink.UUID_STATUS, 'R'))!!.payload.size)
        assertEquals(244, UartWire.decode(UartWire.encode(BleVehicleLink.UUID_VEHICLE_DATA, 'N', ByteArray(244)))!!.payload.size)
        assertNull(UartWire.decode(UartWire.encode(BleVehicleLink.UUID_VEHICLE_DATA, 'N', ByteArray(260))))
        // the vectors of PROTOCOL.md
        assertEquals("@2,R,*DE", UartWire.encode(BleVehicleLink.UUID_DEVICE_INFO, 'R'))
        assertEquals("@3,R,*C8", UartWire.encode(BleVehicleLink.UUID_STATUS, 'R'))
        assertEquals("@5,W,0101*B0", UartWire.encode(BleVehicleLink.UUID_CONTROL, 'W', byteArrayOf(1, 1)))
        assertEquals("@5,W,0100*B7", UartWire.encode(BleVehicleLink.UUID_CONTROL, 'W', byteArrayOf(1, 0)))
        assertEquals("@5,V,0184*2A", UartWire.encode(BleVehicleLink.UUID_CONTROL, 'V', byteArrayOf(1, 0x84.toByte())))
        assertTrue(UartWire.decode("@7,N,0000*%02X".format(UartWire.crc8("7,N,0000"))) != null)
    }

    @Test
    fun badLinesAreDropped() {
        fun signed(body: String) = "@$body*%02X".format(UartWire.crc8(body))
        val good = signed("3,N,0102AB")
        assertTrue(UartWire.decode(good) != null)
        val bad = listOf(
            "", "HB", "SYNC_ABORT", "@", "@*00", good.dropLast(1), good.drop(1), good + "0",
            good.replace("0102", "0103"), good.dropLast(2) + good.takeLast(2).lowercase() + " ",
            signed("8,N,01"), signed("1,N,01"), signed("3,X,01"), signed("3,N,012"), signed("3,N,0G"), signed("3N,,01"),
        )
        bad.forEach { assertNull(it, UartWire.decode(it)) }
    }

    @Test
    fun setupOverTheWireEndsConnected() {
        connect()
        assertEquals(
            listOf(
                UartWire.encode(BleVehicleLink.UUID_DEVICE_INFO, 'R'),
                // no poll profile: the car is only read when a screen or a trip asks
                UartWire.encode(BleVehicleLink.UUID_STATUS, 'R'),
            ),
            wire.sent,
        )
        assertEquals(AdapterChoice.UART, link.source.value)
        receive(BleVehicleLink.UUID_VEHICLE_DATA, 'N', hexToBytes("01 00 05 00 10 27 00 00  01 02 04 03 00 2E 03"))
        assertEquals(81.4, link.signals.value.getValue(SignalIds.SOC_DISPLAY).physical!!, 1e-9)
    }

    @Test
    fun lostReadLineIsAskedAgain() {
        link.connect()
        wire.events.onOpen()
        scheduler.advance(0)
        wire.events.onLine("@2,V,01*00") // damaged reply
        scheduler.advance(2_400)
        assertEquals(3, wire.sent.count { it == UartWire.encode(BleVehicleLink.UUID_DEVICE_INFO, 'R') })
        receive(BleVehicleLink.UUID_DEVICE_INFO, 'V', devInfo)
        scheduler.advance(0)
        assertEquals(UartWire.encode(BleVehicleLink.UUID_STATUS, 'R'), wire.sent.last())
        assertEquals(LinkState.CONNECTING, link.connectionState.value)
    }

    @Test
    fun controlResultsAreReported() {
        connect()
        val results = ArrayList<ControlResult>()
        scope.launch { link.controlResults.collect { results += it } }
        wire.sent.clear()
        // the answer got lost: repeated, and "too fast" then means the first one was taken
        link.send(ControlCommand.RequestSnapshot)
        result(0x01, 0x00) // a late answer to another command
        scheduler.advance(1_200)
        assertEquals(2, wire.sent.size)
        result(0x02, 0x83)
        assertEquals(listOf(ControlResult(0x02, 0)), results)
        scheduler.advance(5_000)
        assertEquals(2, wire.sent.size)
        link.send(ControlCommand.RequestSnapshot)
        result(0x02, 0x84)
        assertEquals(ControlResult(0x02, 0x84), results.last())
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
    }

    @Test
    fun silentWireIsProbedThenLost() {
        connect()
        wire.sent.clear()
        scheduler.advance(10_000)
        assertEquals(listOf(UartWire.encode(BleVehicleLink.UUID_STATUS, 'R')), wire.sent)
        receive(BleVehicleLink.UUID_STATUS, 'V', status) // answered: still up
        scheduler.advance(19_000)
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
        scheduler.advance(1_000)
        assertEquals(LinkState.WAITING_RETRY, link.connectionState.value)
        assertTrue(wire.closed)
        scheduler.advance(1_000)
        assertEquals(2, wires.opened.size)
    }

    @Test
    fun missingBridgeIsRetriedAndDisconnectStops() {
        link.connect()
        wire.events.onClosed()
        assertEquals(LinkState.WAITING_RETRY, link.connectionState.value)
        link.disconnect()
        scheduler.advance(120_000)
        assertEquals(1, wires.opened.size)
        assertEquals(LinkState.DISCONNECTED, link.connectionState.value)
    }

    @Test
    fun choiceIsStoredHeldAndSwitched() {
        assertEquals(AdapterChoice.UART, AdapterChoice.fromStored(AdapterChoice.UART.stored))
        assertEquals(AdapterChoice.REAL, AdapterChoice.fromStored("?"))
        assertTrue(VehicleLinkKeeper.wanted(AdapterChoice.UART, focused = true))
        val ble = BleVehicleLink(UartGattTransport(Wires(), scheduler), UartEnvironment, scheduler, scheduler.clock, { null })
        val switching = SwitchingVehicleLink(scope, MutableStateFlow<AdapterChoice?>(AdapterChoice.UART), ble, ble, uartLink = link)
        switching.connect()
        assertEquals(1, wires.opened.size)
        assertEquals(AdapterChoice.UART, switching.source.value)
    }

    @Test
    fun syncHoldsThePowerAndObeysAbort() {
        val running = MutableStateFlow(false)
        var stops = 0
        SyncPowerHold(wires, running, { stops++ }, scheduler, scope).start()
        assertEquals(0, wires.opened.size)
        running.value = true
        wire.events.onClosed() // bridge restarting
        scheduler.advance(10_000)
        assertEquals(2, wires.opened.size)
        wire.events.onOpen()
        assertEquals(listOf("SYNC:1"), wire.sent)
        wire.events.onLine("SYNC_ABORT")
        assertEquals(1, stops)
        running.value = false
        assertEquals(listOf("SYNC:1", "SYNC:0"), wire.sent)
        assertTrue(wire.closed)
        wire.events.onClosed()
        scheduler.advance(60_000)
        assertEquals(2, wires.opened.size)
    }

    @Test
    fun disconnectTellsTheAdapterBeforeTheChannelCloses() {
        connect()
        val w = wire
        link.disconnect()
        result(0x01, 0x00) // the OFF
        result(0x05, 0x00) // the STOP_JOB
        assertEquals(UartWire.encode(BleVehicleLink.UUID_CONTROL, 'W', byteArrayOf(0x20)), w.sent.last())
        assertEquals(1, w.sent.count { it.startsWith("@5,W,20*") })
        assertTrue(w.closed)
    }
}
