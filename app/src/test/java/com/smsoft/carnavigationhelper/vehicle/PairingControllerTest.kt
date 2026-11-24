package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ble.BleEnvironment
import com.smsoft.carnavigationhelper.vehicle.ble.BlePermissions
import com.smsoft.carnavigationhelper.vehicle.ble.BondState
import com.smsoft.carnavigationhelper.vehicle.ble.BondTransport
import com.smsoft.carnavigationhelper.vehicle.ble.BleVehicleLink
import com.smsoft.carnavigationhelper.vehicle.ble.PairingController
import com.smsoft.carnavigationhelper.vehicle.ble.PairingProblem
import com.smsoft.carnavigationhelper.vehicle.ble.ScanListener
import com.smsoft.carnavigationhelper.vehicle.ble.ScanTransport
import com.smsoft.carnavigationhelper.vehicle.ble.ScannedDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class PairingControllerTest {
    private class FakeScan : ScanTransport {
        var listener: ScanListener? = null
        var started = 0
        var stopped = 0
        var uuid: UUID? = null
        var canStart = true

        override fun start(serviceUuid: UUID, listener: ScanListener): Boolean {
            uuid = serviceUuid
            this.listener = listener
            started++
            return canStart
        }

        override fun stop() {
            stopped++
        }
    }

    private class FakeBonds : BondTransport {
        var listener: ((String, BondState) -> Unit)? = null
        val states = HashMap<String, BondState>()
        val created = ArrayList<String>()
        var canCreate = true
        var running = false

        override fun start(listener: (address: String, state: BondState) -> Unit) {
            this.listener = listener
            running = true
        }

        override fun stop() {
            running = false
        }

        override fun bondState(address: String) = states[address] ?: BondState.NONE

        override fun createBond(address: String): Boolean {
            created += address
            return canCreate
        }
    }

    private class FakeEnv : BleEnvironment {
        var enabled = true
        override fun bluetoothEnabled() = enabled
        override fun hasPermissions() = true
        override fun isBonded(address: String) = false
    }

    private val scan = FakeScan()
    private val bonds = FakeBonds()
    private val env = FakeEnv()
    private val scheduler = FakeScheduler()
    private var permission = true
    private val paired = ArrayList<Pair<String, String?>>()
    private var stale: String? = null
    private val controller = PairingController(
        scan, bonds, env, { permission }, scheduler, { a, n -> paired += a to n }, scanTimeoutMs = 30_000, staleBondAddress = { stale },
    )

    private val a = ScannedDevice("AA:00", "CarNav-0001", -60)
    private val b = ScannedDevice("BB:00", null, -50)
    private val c = ScannedDevice("CC:00", "carnav-0000", -70)

    @Test
    fun scanByServiceUuidListsDevicesByNameSortedAndMerged() {
        controller.startScan()
        assertTrue(controller.state.value.scanning)
        assertEquals(UUID.fromString(VehicleProtocol.SERVICE_UUID), scan.uuid)
        scan.listener!!.onResult(a)
        scan.listener!!.onResult(b)
        scan.listener!!.onResult(c)
        // sorted by label, case-insensitive; an unnamed device is listed by its address
        assertEquals(listOf("BB:00", "carnav-0000", "CarNav-0001").sortedBy { it.lowercase() }, controller.state.value.devices.map { it.label })
        // the same device again: no duplicate, newer signal strength, the known name is kept
        scan.listener!!.onResult(ScannedDevice("AA:00", null, -40))
        val again = controller.state.value.devices.single { it.address == "AA:00" }
        assertEquals(3, controller.state.value.devices.size)
        assertEquals("CarNav-0001", again.name)
        assertEquals(-40, again.rssi)
    }

    @Test
    fun scanStopsAfterTheTimeoutAndOnRequest() {
        controller.startScan()
        val before = scan.stopped
        scheduler.advance(29_999)
        assertTrue(controller.state.value.scanning)
        scheduler.advance(1)
        assertFalse(controller.state.value.scanning)
        assertEquals(before + 1, scan.stopped)
        controller.startScan()
        controller.stopScan()
        assertFalse(controller.state.value.scanning)
        val afterStop = scan.stopped
        scheduler.advance(60_000) // the timer was cancelled: no second stop
        assertEquals(afterStop, scan.stopped)
    }

    @Test
    fun scanProblemsAreReported() {
        permission = false
        controller.startScan()
        assertEquals(PairingProblem.PERMISSION_MISSING, controller.state.value.problem)
        assertEquals(0, scan.started)
        permission = true
        env.enabled = false
        controller.startScan()
        assertEquals(PairingProblem.BLUETOOTH_OFF, controller.state.value.problem)
        env.enabled = true
        scan.canStart = false
        controller.startScan()
        assertEquals(PairingProblem.SCAN_FAILED, controller.state.value.problem)
        assertFalse(controller.state.value.scanning)
        scan.canStart = true
        controller.startScan()
        assertNull(controller.state.value.problem)
        scan.listener!!.onFailed(2)
        assertEquals(PairingProblem.SCAN_FAILED, controller.state.value.problem)
        assertFalse(controller.state.value.scanning)
    }

    @Test
    fun bondingEndsInPairedAndStoresAddressAndName() {
        controller.startScan()
        scan.listener!!.onResult(a)
        controller.pair(a)
        assertEquals(listOf("AA:00"), bonds.created)
        assertEquals("AA:00", controller.state.value.pairingAddress)
        assertFalse(controller.state.value.scanning) // the scan stops when pairing starts
        bonds.listener!!("AA:00", BondState.BONDING)
        bonds.listener!!("ZZ:00", BondState.BONDED) // another device: ignored
        assertTrue(paired.isEmpty())
        bonds.listener!!("AA:00", BondState.BONDED)
        assertEquals(listOf("AA:00" to "CarNav-0001"), paired)
        assertEquals("AA:00", controller.state.value.pairedAddress)
        assertNull(controller.state.value.pairingAddress)
        assertFalse(bonds.running)
    }

    @Test
    fun bondingFailureIsReported() {
        controller.pair(a)
        bonds.listener!!("AA:00", BondState.BONDING)
        bonds.listener!!("AA:00", BondState.NONE) // wrong passkey: back to none
        assertEquals(PairingProblem.BOND_FAILED, controller.state.value.problem)
        assertNull(controller.state.value.pairingAddress)
        assertTrue(paired.isEmpty())
        assertFalse(bonds.running)
    }

    @Test
    fun aNoneBeforeBondingStartedIsNotAFailure() {
        controller.pair(a)
        bonds.listener!!("AA:00", BondState.NONE)
        assertNull(controller.state.value.problem)
        assertEquals("AA:00", controller.state.value.pairingAddress)
    }

    @Test
    fun alreadyBondedDeviceIsStoredWithoutBonding() {
        bonds.states["AA:00"] = BondState.BONDED
        controller.pair(a)
        assertTrue(bonds.created.isEmpty())
        assertEquals(listOf("AA:00" to null), paired) // not seen in a scan: no name known
    }

    @Test
    fun staleBondAfterAnAdapterResetIsNotStoredAgain() {
        bonds.states["AA:00"] = BondState.BONDED
        stale = "AA:00" // the link failed with AUTH_FAILED for this address
        controller.pair(a)
        assertTrue(paired.isEmpty())
        assertTrue(bonds.created.isEmpty())
        assertEquals(PairingProblem.STALE_BOND, controller.state.value.problem)
        assertFalse(bonds.running)
        // another bonded device is not affected
        bonds.states["BB:00"] = BondState.BONDED
        controller.pair(b)
        assertEquals(listOf("BB:00" to null), paired)
    }

    @Test
    fun bondRequestRefusedByTheStack() {
        bonds.canCreate = false
        controller.pair(a)
        assertEquals(PairingProblem.BOND_FAILED, controller.state.value.problem)
        assertNull(controller.state.value.pairingAddress)
        assertFalse(bonds.running)
    }

    @Test
    fun closeStopsScanAndBondListener() {
        controller.startScan()
        controller.pair(a)
        controller.close()
        assertFalse(controller.state.value.scanning)
        assertFalse(bonds.running)
    }

    @Test
    fun permissionsPerAndroidVersion() {
        assertEquals(listOf(BlePermissions.FINE_LOCATION), BlePermissions.forScan(30))
        assertEquals(listOf(BlePermissions.SCAN, BlePermissions.CONNECT), BlePermissions.forScan(31))
        assertEquals(listOf(BlePermissions.SCAN, BlePermissions.CONNECT), BlePermissions.forScan(36))
        assertTrue(BlePermissions.forConnect(26).isEmpty())
        assertTrue(BlePermissions.forConnect(30).isEmpty())
        assertEquals(listOf(BlePermissions.CONNECT), BlePermissions.forConnect(31))
        assertEquals("android.permission.BLUETOOTH_SCAN", BlePermissions.SCAN)
        assertEquals("android.permission.BLUETOOTH_CONNECT", BlePermissions.CONNECT)
        assertEquals(VehicleProtocol.SERVICE_UUID, BleVehicleLink.UUID_SERVICE.toString())
    }
}
