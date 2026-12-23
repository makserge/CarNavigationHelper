package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ble.AdapterForget
import com.smsoft.carnavigationhelper.vehicle.ble.AdapterMismatch
import com.smsoft.carnavigationhelper.vehicle.ble.BleEnvironment
import com.smsoft.carnavigationhelper.vehicle.ble.BleVehicleLink
import com.smsoft.carnavigationhelper.vehicle.ble.BondState
import com.smsoft.carnavigationhelper.vehicle.ble.BondTransport
import com.smsoft.carnavigationhelper.vehicle.ble.GattConnection
import com.smsoft.carnavigationhelper.vehicle.ble.GattEvents
import com.smsoft.carnavigationhelper.vehicle.ble.GattStatus
import com.smsoft.carnavigationhelper.vehicle.ble.GattTransport
import com.smsoft.carnavigationhelper.vehicle.ble.PairingController
import com.smsoft.carnavigationhelper.vehicle.ble.PairingProblem
import com.smsoft.carnavigationhelper.vehicle.ble.RowState
import com.smsoft.carnavigationhelper.vehicle.ble.ScanListener
import com.smsoft.carnavigationhelper.vehicle.ble.ScanTransport
import com.smsoft.carnavigationhelper.vehicle.ble.ScannedDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class AdapterForgetTest {
    private class Bonds : BondTransport {
        val states = HashMap<String, BondState>()
        var removeOk = true
        val removed = ArrayList<String>()
        var old: List<ScannedDevice> = emptyList()
        val created = ArrayList<String>()
        override fun start(listener: (address: String, state: BondState) -> Unit) {}
        override fun stop() {}
        override fun bondState(address: String) = states[address] ?: BondState.NONE
        override fun createBond(address: String): Boolean {
            created += address
            return true
        }

        override fun removeBond(address: String): Boolean {
            removed += address
            if (removeOk) states[address] = BondState.NONE
            return removeOk
        }

        override fun bondedAdapters() = old
    }

    private class Scan : ScanTransport {
        var started = 0
        var listener: ScanListener? = null
        override fun start(serviceUuid: UUID, listener: ScanListener): Boolean {
            started++
            this.listener = listener
            return true
        }

        override fun stop() {}
    }

    private class Env : BleEnvironment {
        override fun bluetoothEnabled() = true
        override fun hasPermissions() = true
        override fun isBonded(address: String) = true
    }

    private val addr = "10:B4:1D:EA:9E:42"

    @Test
    fun forgetStopsLinkClearsStoredAndRemovesTheOsBond() {
        val bonds = Bonds().also { it.states[addr] = BondState.BONDED }
        val order = ArrayList<String>()
        val o = AdapterForget.forget(addr, { order += "stop" }, { order += "clear" }, bonds)
        assertEquals(listOf("stop", "clear"), order)
        assertEquals(listOf(addr), bonds.removed)
        assertTrue(o.osBondGone)
        assertTrue(o.adapterHoldsBond)
    }

    @Test
    fun forgetReportsAFailedOsBondRemoval() {
        val bonds = Bonds().also {
            it.states[addr] = BondState.BONDED
            it.removeOk = false
        }
        assertFalse(AdapterForget.forget(addr, {}, {}, bonds).osBondGone)
    }

    @Test
    fun noOsBondMeansNothingToRemove() {
        val bonds = Bonds()
        assertTrue(AdapterForget.forget(addr, {}, {}, bonds).osBondGone)
        assertTrue(bonds.removed.isEmpty())
    }

    @Test
    fun mismatchAppHasAddressButOsHasNoBond() {
        assertEquals(AdapterMismatch.APP_ONLY, AdapterForget.mismatch(addr, osBonded = false))
        assertEquals(AdapterMismatch.NONE, AdapterForget.mismatch(addr, osBonded = true))
        assertEquals(AdapterMismatch.NONE, AdapterForget.mismatch(null, osBonded = false))
        assertEquals("…9E42", AdapterForget.addressTail(addr))
    }

    private fun controller(bonds: Bonds, scan: Scan, scheduler: FakeScheduler, stored: Boolean) = PairingController(
        scan, bonds, Env(), { true }, scheduler, { _, _ -> }, hasStored = { stored }, nowMs = { scheduler.now },
    )

    @Test
    fun noScanAtAllWhileAnAdapterIsStored() {
        val scan = Scan()
        val c = controller(Bonds(), scan, FakeScheduler(), stored = true)
        c.startScan()
        assertEquals(0, scan.started)
        assertFalse(c.state.value.scanning)
    }

    @Test
    fun whenForgottenAnOsBondThatRemainsIsListedAndRemovedByATap() {
        val dev = ScannedDevice(addr, "CarNav-9E42", -50)
        val bonds = Bonds().also {
            it.states[addr] = BondState.BONDED
            it.old = listOf(dev)
        }
        val scan = Scan()
        val c = controller(bonds, scan, FakeScheduler(), stored = false)
        c.startScan()
        assertEquals(1, scan.started)
        assertEquals(RowState.OLD_BOND, c.state.value.rowState(addr))
        scan.listener!!.onResult(dev)
        assertEquals(RowState.OLD_BOND, c.state.value.rowState(addr))
        c.pair(dev)
        assertEquals(listOf(addr), bonds.removed)
        assertTrue(bonds.created.isEmpty())
        assertTrue(c.state.value.oldBonds.isEmpty())
        assertFalse(c.state.value.rowState(addr) == RowState.OLD_BOND)
    }

    @Test
    fun aFailedOldBondRemovalAsksForTheBluetoothSettings() {
        val bonds = Bonds().also {
            it.states[addr] = BondState.BONDED
            it.removeOk = false
            it.old = listOf(ScannedDevice(addr, "CarNav-9E42", 0))
        }
        val c = controller(bonds, Scan(), FakeScheduler(), stored = false)
        c.startScan()
        c.removeOldBond(addr)
        assertTrue(c.state.value.removeFailed)
    }

    @Test
    fun aDeviceThatFailedTwiceIsNotTriedAgainUntilTheScreenIsReopened() {
        val bonds = Bonds()
        val scan = Scan()
        val sch = FakeScheduler()
        val c = controller(bonds, scan, sch, stored = false)
        val d = ScannedDevice("AA:00", "CarNav-0001", -50)
        fun attempt() {
            c.startScan()
            scan.listener!!.onResult(d)
            c.pair(d)
            sch.advance(41_000)
        }
        attempt()
        assertEquals(PairingProblem.ADAPTER_NO_ANSWER, c.state.value.problem)
        attempt()
        assertTrue("AA:00" in c.state.value.exhausted)
        c.startScan()
        scan.listener!!.onResult(d)
        assertEquals(RowState.BLOCKED, c.state.value.rowState("AA:00"))
        val before = bonds.created.size
        c.pair(d)
        assertEquals(before, bonds.created.size)
        c.close()
        c.startScan()
        scan.listener!!.onResult(d)
        c.pair(d)
        assertEquals(before + 1, bonds.created.size)
    }

    private class Conn : GattConnection {
        override fun requestMtu(mtu: Int) = true
        override fun discoverServices() = true
        override fun read(uuid: UUID) = true
        override fun write(uuid: UUID, data: ByteArray) = true
        override fun enableNotifications(uuid: UUID) = true
        override fun disconnect() {}
        override fun close() {}
    }

    @Test
    fun everyFailedAttemptIsLoggedWithTheStatusAndTheBackoffIsCapped() {
        val sch = FakeScheduler()
        var events: GattEvents? = null
        val transport = object : GattTransport {
            override fun open(address: String, events: GattEvents): GattConnection? {
                events.let { e -> this@AdapterForgetTest.hold = e }
                return Conn()
            }
        }
        val lines = ArrayList<String>()
        val link = BleVehicleLink(transport, Env(), sch, sch.clock, { "AA:BB" }, diag = { lines += it })
        link.connect()
        for (i in 1..12) {
            hold!!.onConnectionChange(false, GattStatus.LINK_NO_ANSWER)
            sch.advance(61_000)
        }
        assertTrue(lines.size >= 12)
        assertTrue(lines[0], lines[0].contains("status=62"))
        assertTrue(lines.last(), lines.last().contains("retry in 60s"))
        assertTrue(lines.none { Regex("retry in (\\d+)s").find(it)!!.groupValues[1].toInt() > 60 })
        assertTrue(events == null)
    }

    private var hold: GattEvents? = null
}
