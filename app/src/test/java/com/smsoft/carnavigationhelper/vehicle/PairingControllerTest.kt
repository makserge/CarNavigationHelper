package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ble.BleEnvironment
import com.smsoft.carnavigationhelper.vehicle.ble.BlePermissions
import com.smsoft.carnavigationhelper.vehicle.ble.BondState
import com.smsoft.carnavigationhelper.vehicle.ble.BondTransport
import com.smsoft.carnavigationhelper.vehicle.ble.BleVehicleLink
import com.smsoft.carnavigationhelper.vehicle.ble.PairingController
import com.smsoft.carnavigationhelper.vehicle.ble.PairingProblem
import com.smsoft.carnavigationhelper.vehicle.ble.PairingUi
import com.smsoft.carnavigationhelper.vehicle.ble.RowState
import com.smsoft.carnavigationhelper.vehicle.ble.ScanListener
import com.smsoft.carnavigationhelper.vehicle.ble.ScanTransport
import com.smsoft.carnavigationhelper.vehicle.ble.ScannedDevice
import com.smsoft.carnavigationhelper.vehicle.ble.needsQuietLink
import com.smsoft.carnavigationhelper.vehicle.ble.staleBondSnapshot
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
        var linkFailure: Int? = null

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

        override fun lastLinkFailure(address: String) = linkFailure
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
        scan, bonds, env, { permission }, scheduler, { a, n -> paired += a to n }, scanTimeoutMs = 30_000, totalScanMs = 30_000, staleBondAddress = { stale }, nowMs = { scheduler.now },
    )

    private val a = ScannedDevice("AA:00", "CarNav-0001", -60)
    private val b = ScannedDevice("BB:00", null, -50)
    private val c = ScannedDevice("CC:00", "carnav-0000", -70)

    // choosing a device always creates the system bond
    @Test
    fun choosingADeviceBonds() {
        controller.startScan()
        scan.listener!!.onResult(a)
        controller.pair(a)
        assertEquals(listOf("AA:00"), bonds.created)
        assertTrue(paired.isEmpty())
        assertEquals("AA:00", controller.state.value.pairingAddress)
    }

    @Test
    fun noBondingActivityWithinTheTimeoutMeansTheAdapterDidNotAnswer() {
        controller.startScan()
        scan.listener!!.onResult(a)
        controller.pair(a)
        scheduler.advance(29_000)
        assertEquals("AA:00", controller.state.value.pairingAddress)
        scheduler.advance(2_000)
        assertNull(controller.state.value.pairingAddress)
        assertEquals(PairingProblem.ADAPTER_NO_ANSWER, controller.state.value.problem)
        assertFalse(bonds.running)
    }

    @Test
    fun unconfirmedBondingFailsAtThirtySecondsAndIsLoggedWithTimes() {
        val lines = ArrayList<String>()
        val c = PairingController(scan, bonds, env, { permission }, scheduler, { a, n -> paired += a to n }, nowMs = { scheduler.now }, diag = { lines += it })
        c.startScan()
        scan.listener!!.onResult(a)
        scheduler.advance(1_000)
        c.pair(a)
        assertEquals(scheduler.now, c.state.value.pairingStartedAtMs)
        bonds.listener!!("AA:00", BondState.BONDING) // the Android notification is up, nobody taps it
        scheduler.advance(29_000)
        assertEquals("AA:00", c.state.value.pairingAddress)
        scheduler.advance(1_000)
        assertNull(c.state.value.pairingAddress)
        assertNull(c.state.value.pairingStartedAtMs)
        assertEquals(PairingProblem.BOND_FAILED, c.state.value.problem)
        assertTrue(lines.toString(), lines.any { it.contains("bond state of AA:00: BONDING") && it.contains("ms after the bonding request") })
        assertTrue(lines.toString(), lines.any { it.contains("failed") && it.contains("30000 ms after the bonding request") })
        // Try again: the next pairing starts at once (the adapter window may still be open)
        c.startScan()
        scan.listener!!.onResult(a)
        c.pair(a)
        assertEquals("AA:00", c.state.value.pairingAddress)
    }

    @Test
    fun aDroppedHelperLinkIsDiagnosedAsNoAnswerADeniedDialogAsBondFailed() {
        controller.startScan()
        scan.listener!!.onResult(a)
        controller.pair(a)
        bonds.linkFailure = 62
        bonds.listener!!("AA:00", BondState.NONE) // Android gave up after the link dropped, no BONDING seen
        assertEquals(PairingProblem.ADAPTER_NO_ANSWER, controller.state.value.problem)
        controller.startScan()
        scan.listener!!.onResult(a)
        bonds.linkFailure = null
        controller.pair(a)
        bonds.listener!!("AA:00", BondState.BONDING)
        scheduler.advance(5_000)
        bonds.listener!!("AA:00", BondState.NONE)
        assertEquals(PairingProblem.BOND_FAILED, controller.state.value.problem)
    }

    @Test
    fun aRefusedCreateBondIsABondFailureAndTheTimerIsCancelledOnSuccess() {
        controller.startScan()
        scan.listener!!.onResult(a)
        bonds.canCreate = false
        controller.pair(a)
        assertEquals(PairingProblem.BOND_FAILED, controller.state.value.problem)
        bonds.canCreate = true
        controller.startScan()
        scan.listener!!.onResult(a)
        controller.pair(a)
        bonds.listener!!("AA:00", BondState.BONDED)
        scheduler.advance(5 * 60_000)
        assertNull(controller.state.value.problem)
        assertEquals("AA:00", controller.state.value.pairedAddress)
    }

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
        scan.listener!!.onResult(a) // something found: no restart after 8 s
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
    fun anEmptyScanIsRestartedOnceAfterEightSeconds() {
        controller.startScan()
        assertEquals(1, scan.started)
        scheduler.advance(7_999)
        assertEquals(1, scan.started)
        val stoppedBefore = scan.stopped
        scheduler.advance(1)
        assertEquals(2, scan.started)
        assertEquals(stoppedBefore + 1, scan.stopped)
        assertTrue(controller.state.value.scanning)
        // the restarted scan still finds the adapter and still ends with the first scan's timeout
        scan.listener!!.onResult(a)
        assertEquals(listOf("AA:00"), controller.state.value.devices.map { it.address })
        scheduler.advance(22_000)
        assertFalse(controller.state.value.scanning)
        // "Scan again" in the same dialog session: no second restart
        controller.startScan()
        scheduler.advance(30_000)
        assertEquals(3, scan.started)
        // a new dialog session may restart once more
        controller.close()
        controller.startScan()
        scheduler.advance(8_000)
        assertEquals(5, scan.started)
    }

    @Test
    fun noRestartWhenSomethingWasFoundOrTheScanEnded() {
        controller.startScan()
        scan.listener!!.onResult(a)
        scheduler.advance(10_000)
        assertEquals(1, scan.started)
        controller.close()
        controller.startScan()
        controller.stopScan()
        scheduler.advance(10_000)
        assertEquals(2, scan.started)
        controller.close()
        controller.startScan()
        controller.pair(a) // pairing stops the scan: no restart into the bonding
        scheduler.advance(10_000)
        assertEquals(3, scan.started)
    }

    @Test
    fun aFailedRestartIsAScanFailure() {
        controller.startScan()
        scan.canStart = false
        scheduler.advance(8_000)
        assertEquals(PairingProblem.SCAN_FAILED, controller.state.value.problem)
        assertFalse(controller.state.value.scanning)
    }

    @Test
    fun theLinkStaysQuietWhileScanningOrBonding() {
        assertFalse(PairingUi().needsQuietLink())
        assertTrue(PairingUi(scanning = true).needsQuietLink())
        assertTrue(PairingUi(pairingAddress = "AA:00").needsQuietLink())
        assertFalse(PairingUi(problem = PairingProblem.BOND_FAILED).needsQuietLink())
        assertFalse(PairingUi(pairedAddress = "AA:00").needsQuietLink())
        controller.startScan()
        assertTrue(controller.state.value.needsQuietLink())
        controller.pair(a)
        assertTrue(controller.state.value.needsQuietLink())
        bonds.listener!!("AA:00", BondState.BONDING)
        bonds.listener!!("AA:00", BondState.NONE)
        assertFalse(controller.state.value.needsQuietLink())
    }

    @Test
    fun staleBondSnapshotSurvivesThePause() {
        // AUTH_FAILED seen before the pause: the stored address is the stale one
        assertEquals("AA:00", staleBondSnapshot(authFailed = true, storedAddress = "AA:00", previous = null))
        // scan again while paused (the issue was cleared by the pause): the earlier snapshot is kept
        assertEquals("AA:00", staleBondSnapshot(authFailed = false, storedAddress = "AA:00", previous = "AA:00"))
        // the stored adapter changed or was forgotten: the old snapshot no longer applies
        assertNull(staleBondSnapshot(authFailed = false, storedAddress = "BB:00", previous = "AA:00"))
        assertNull(staleBondSnapshot(authFailed = true, storedAddress = null, previous = "AA:00"))
        assertNull(staleBondSnapshot(authFailed = false, storedAddress = "AA:00", previous = null))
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
        scheduler.advance(10_000)
        bonds.listener!!("AA:00", BondState.NONE) // the user denied the dialog: back to none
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

    // ---- step A0: the pairing window ----

    @Test
    fun scanAgainDuringBondingOrAfterPairingDoesNothing() {
        controller.startScan()
        scan.listener!!.onResult(a)
        controller.pair(a)
        val started = scan.started
        controller.startScan()
        assertEquals(started, scan.started)
        assertFalse(controller.state.value.scanning)
        assertEquals(listOf(a), controller.state.value.devices)
        bonds.listener!!("AA:00", BondState.BONDED)
        controller.startScan()
        assertEquals(started, scan.started)
        assertEquals("AA:00", controller.state.value.pairedAddress)
        assertEquals(listOf(a), controller.state.value.devices)
    }

    @Test
    fun aSecondPairDuringBondingCreatesNoSecondBondAndNoSecondTimer() {
        controller.startScan()
        scan.listener!!.onResult(a)
        scan.listener!!.onResult(b)
        controller.pair(a)
        controller.pair(a)
        controller.pair(b)
        assertEquals(listOf("AA:00"), bonds.created)
        assertEquals(1, scheduler.pendingDelays().size) // only the pair timer (the scan timers were cancelled)
        assertEquals("AA:00", controller.state.value.pairingAddress)
    }

    @Test
    fun anOsBondingStartedElsewhereIsAdoptedWithoutCreateBond() {
        bonds.states["AA:00"] = BondState.BONDING
        controller.pair(a)
        assertTrue(bonds.created.isEmpty())
        assertEquals("AA:00", controller.state.value.pairingAddress)
        bonds.listener!!("AA:00", BondState.BONDED)
        assertEquals("AA:00", controller.state.value.pairedAddress)
        assertEquals(listOf("AA:00" to null), paired)
    }

    @Test
    fun anOsBondedDeviceIsNotBondedAgainAndIsNotSelectable() {
        bonds.states["AA:00"] = BondState.BONDED
        controller.startScan()
        scan.listener!!.onResult(a)
        scan.listener!!.onResult(b)
        assertEquals(RowState.PAIRED, controller.state.value.rowState("AA:00"))
        assertEquals(RowState.SELECTABLE, controller.state.value.rowState("BB:00"))
        controller.pair(a) // the row is not selectable: nothing happens
        assertTrue(bonds.created.isEmpty())
        assertTrue(paired.isEmpty())
        assertTrue(controller.state.value.scanning)
    }

    @Test
    fun aStaleRowStaysTappableAndExplains() {
        bonds.states["AA:00"] = BondState.BONDED
        stale = "AA:00"
        controller.startScan()
        scan.listener!!.onResult(a)
        assertEquals(RowState.STALE, controller.state.value.rowState("AA:00"))
        controller.pair(a)
        assertEquals(PairingProblem.STALE_BOND, controller.state.value.problem)
        assertTrue(bonds.created.isEmpty())
    }

    @Test
    fun aBondCompletedElsewhereWhileScanningStopsTheScan() {
        controller.startScan()
        scan.listener!!.onResult(a)
        assertTrue(bonds.running) // the bond listener runs while the dialog scans
        val stopped = scan.stopped
        bonds.listener!!("AA:00", BondState.BONDED)
        assertFalse(controller.state.value.scanning)
        assertTrue(scan.stopped > stopped)
        assertEquals("AA:00", controller.state.value.pairedAddress)
        assertEquals(listOf("AA:00" to "CarNav-0001"), paired)
        assertEquals(RowState.PAIRED, controller.state.value.rowState("AA:00"))
    }

    @Test
    fun rowStatesWhileBondingAndAfterwards() {
        controller.startScan()
        scan.listener!!.onResult(a)
        scan.listener!!.onResult(b)
        controller.pair(a)
        assertEquals(RowState.BUSY, controller.state.value.rowState("AA:00"))
        assertEquals(RowState.DISABLED, controller.state.value.rowState("BB:00"))
        controller.pair(b) // disabled: ignored
        assertEquals(listOf("AA:00"), bonds.created)
        bonds.listener!!("AA:00", BondState.BONDED)
        assertEquals(RowState.PAIRED, controller.state.value.rowState("AA:00"))
        assertEquals(RowState.DISABLED, controller.state.value.rowState("BB:00"))
        controller.pair(b)
        assertEquals(listOf("AA:00"), bonds.created)
    }

    @Test
    fun afterAFailureTheRowsAreSelectableAgainAndTheListIsKept() {
        controller.startScan()
        scan.listener!!.onResult(a)
        scan.listener!!.onResult(b)
        controller.pair(a)
        scheduler.advance(41_000)
        assertEquals(PairingProblem.ADAPTER_NO_ANSWER, controller.state.value.problem)
        assertEquals(2, controller.state.value.devices.size)
        assertEquals(RowState.SELECTABLE, controller.state.value.rowState("AA:00"))
        assertEquals(RowState.SELECTABLE, controller.state.value.rowState("BB:00"))
        controller.pair(b)
        assertEquals(listOf("AA:00", "BB:00"), bonds.created)
    }

    @Test
    fun aQuickBondingFailureIsRefusedALateOneIsBondFailed() {
        controller.startScan()
        scan.listener!!.onResult(a)
        controller.pair(a)
        bonds.listener!!("AA:00", BondState.BONDING)
        scheduler.advance(200)
        bonds.listener!!("AA:00", BondState.NONE) // status 9 / hciReason 85
        assertEquals(PairingProblem.REFUSED, controller.state.value.problem)
        assertNull(controller.state.value.pairingAddress)
        controller.startScan()
        scan.listener!!.onResult(a)
        controller.pair(a)
        bonds.listener!!("AA:00", BondState.BONDING)
        scheduler.advance(2_001)
        bonds.listener!!("AA:00", BondState.NONE)
        assertEquals(PairingProblem.BOND_FAILED, controller.state.value.problem)
    }

    @Test
    fun closeResetsTheDialogAndLeaksNoTimer() {
        controller.startScan()
        scan.listener!!.onResult(a)
        controller.pair(a)
        controller.close()
        assertTrue(scheduler.pendingDelays().isEmpty())
        assertEquals(PairingUi(), controller.state.value)
        assertFalse(bonds.running)
    }

    // ---- the scan repeats in 30 s runs for up to 10 minutes (design 2026-12-10) ----
    private fun repeating(hasStored: () -> Boolean = { false }) = PairingController(
        scan, bonds, env, { permission }, scheduler, { a, n -> paired += a to n }, scanTimeoutMs = 30_000, totalScanMs = 600_000,
        restartAfterMs = 0, nowMs = { scheduler.now }, hasStored = hasStored,
    )

    @Test
    fun theScanRepeatsEvery30SecondsAndStopsAfterTenMinutes() {
        val c = repeating()
        c.startScan()
        assertEquals(1, scan.started)
        scheduler.advance(29_999)
        assertEquals(1, scan.started)
        scheduler.advance(1)
        assertEquals(2, scan.started)
        assertTrue(c.state.value.scanning)
        scheduler.advance(570_000 - 1)
        assertTrue(c.state.value.scanning)
        assertEquals(20, scan.started)
        scheduler.advance(1)
        assertFalse(c.state.value.scanning)
        assertEquals(20, scan.started)
        scheduler.advance(120_000)
        assertEquals(20, scan.started)
    }

    @Test
    fun aRepeatedRunKeepsTheListedAdapters() {
        val c = repeating()
        c.startScan()
        scan.listener!!.onResult(a)
        scheduler.advance(30_000)
        assertEquals(listOf("AA:00"), c.state.value.devices.map { it.address })
    }

    @Test
    fun theRepeatStopsOnSuccessFailureAndLeavingTheScreen() {
        val c = repeating()
        c.startScan()
        scan.listener!!.onResult(a)
        c.pair(a)
        scheduler.advance(120_000)
        assertEquals(1, scan.started) // bonding: no restart into it
        c.close()
        c.startScan()
        scheduler.advance(30_000)
        assertEquals(3, scan.started)
        c.close()
        scheduler.advance(300_000)
        assertEquals(3, scan.started) // left the screen: no timer left

        val d = repeating()
        d.startScan()
        scan.listener!!.onFailed(2)
        scheduler.advance(300_000)
        assertEquals(4, scan.started)
        assertEquals(PairingProblem.SCAN_FAILED, d.state.value.problem)

        val e = repeating()
        e.startScan()
        scan.listener!!.onResult(a)
        e.pair(a)
        bonds.listener!!("AA:00", BondState.BONDED)
        val before = scan.started
        scheduler.advance(300_000)
        assertEquals(before, scan.started)
        assertEquals("AA:00", e.state.value.pairedAddress)
    }

    @Test
    fun aRepeatThatCannotStartIsAScanFailure() {
        val c = repeating()
        c.startScan()
        scan.canStart = false
        scheduler.advance(30_000)
        assertEquals(PairingProblem.SCAN_FAILED, c.state.value.problem)
        assertFalse(c.state.value.scanning)
    }

    @Test
    fun noScanAtAllWhenAnAdapterIsStored() {
        val c = repeating(hasStored = { true })
        c.startScan()
        assertEquals(0, scan.started)
        scheduler.advance(60_000)
        assertEquals(0, scan.started)
        assertFalse(c.state.value.scanning)
    }
}
