package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ble.Advertisement
import com.smsoft.carnavigationhelper.vehicle.ble.AdvCompat
import com.smsoft.carnavigationhelper.vehicle.ble.AdvertisementParser
import com.smsoft.carnavigationhelper.vehicle.ble.BleEnvironment
import com.smsoft.carnavigationhelper.vehicle.ble.BondState
import com.smsoft.carnavigationhelper.vehicle.ble.BondTransport
import com.smsoft.carnavigationhelper.vehicle.ble.PairingController
import com.smsoft.carnavigationhelper.vehicle.ble.PairingProblem
import com.smsoft.carnavigationhelper.vehicle.ble.ReplacedDetector
import com.smsoft.carnavigationhelper.vehicle.ble.RowState
import com.smsoft.carnavigationhelper.vehicle.ble.ScanListener
import com.smsoft.carnavigationhelper.vehicle.ble.ScanTransport
import com.smsoft.carnavigationhelper.vehicle.ble.ScannedDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

// Pairing dialog rows from the advertisement (A1), the replace confirmation, the stored bond generation and the
// "replaced by another device" detection. The rules of 2026-12-09a (scan stops after a bond, a paired device cannot be tried
// again, one createBond) stay in PairingControllerTest
class PairingAdvertisementTest {
    private class FakeScan : ScanTransport {
        var listener: ScanListener? = null
        var started = 0
        var stopped = 0
        override fun start(serviceUuid: UUID, listener: ScanListener): Boolean {
            this.listener = listener
            started++
            return true
        }

        override fun stop() {
            stopped++
        }
    }

    private class FakeBonds : BondTransport {
        var listener: ((String, BondState) -> Unit)? = null
        val states = HashMap<String, BondState>()
        val created = ArrayList<String>()
        override fun start(listener: (address: String, state: BondState) -> Unit) {
            this.listener = listener
        }

        override fun stop() {}
        override fun bondState(address: String) = states[address] ?: BondState.NONE
        override fun createBond(address: String): Boolean {
            created += address
            return true
        }
    }

    private class FakeEnv : BleEnvironment {
        override fun bluetoothEnabled() = true
        override fun hasPermissions() = true
        override fun isBonded(address: String) = false
    }

    private val scan = FakeScan()
    private val bonds = FakeBonds()
    private val scheduler = FakeScheduler()
    private val paired = ArrayList<Pair<String, String?>>()
    private val gens = ArrayList<Pair<String, Int?>>()
    private val controller = PairingController(
        scan, bonds, FakeEnv(), { true }, scheduler, { a, n -> paired += a to n },
        onGenKnown = { a, g -> gens += a to g }, nowMs = { scheduler.now },
    )

    private fun adv(hex: String) = AdvertisementParser.parsePayload(hexToBytes(hex))
    private fun dev(address: String, hex: String?) = ScannedDevice(address, "CarNav-$address", -60, hex?.let { adv(it) })
    private fun row(address: String) = controller.state.value.rowState(address)
    private fun see(d: ScannedDevice) {
        if (scan.listener == null) controller.startScan()
        scan.listener!!.onResult(d)
    }

    // flags (format 2): 0x22 = window open, 0x21 = bonded only, 0x29 = bonded + replace window, 0x2D = blocked, 0x26 window blocked, 0x20 closed; "01" = old layout
    @Test
    fun rowStatePerAdvertisementFlags() {
        see(dev("OPEN", "22 03"))
        see(dev("OTHER", "21 03"))
        see(dev("REPL", "29 03"))
        see(dev("BLOCK", "2D 03"))
        see(dev("OLD", "01"))
        see(dev("NEWER", "31 03"))
        see(dev("WBLOCK", "26 03"))
        see(dev("SILENT", "20 03"))
        see(dev("UNSEEN", null))
        assertEquals(RowState.SELECTABLE, row("OPEN"))
        assertEquals(RowState.OTHER, row("OTHER"))
        assertEquals(RowState.SELECTABLE, row("REPL"))
        assertEquals(RowState.BLOCKED, row("BLOCK"))
        assertEquals(RowState.UPDATE_UNKNOWN, row("OLD"))
        assertEquals(RowState.UPDATE_UNKNOWN, row("NEWER"))
        assertEquals(RowState.BLOCKED, row("WBLOCK"))
        assertEquals(RowState.CLOSED, row("SILENT"))
        assertEquals(RowState.SELECTABLE, row("UNSEEN")) // nothing known: as before
    }

    @Test
    fun anOsBondStillWinsOverTheFlags() {
        bonds.states["OTHER"] = BondState.BONDED
        see(dev("OTHER", "21 03"))
        assertEquals(RowState.PAIRED, row("OTHER"))
    }

    @Test
    fun theAdvertisementIsKeptWhenALaterResultLacksIt() {
        see(dev("A", "29 03"))
        see(ScannedDevice("A", "CarNav-A", -50, null)) // the scan response alone
        assertTrue(controller.state.value.devices.single().adv!!.replaceOpen)
    }

    @Test
    fun aRowThatIsNotSelectableIsNeverBonded() {
        for ((name, h) in listOf("OTHER" to "21 03", "BLOCK" to "2D 03", "OLD" to "01", "NEWER" to "31 03", "WBLOCK" to "26 03", "SILENT" to "20 03")) {
            see(dev(name, h))
            controller.pair(dev(name, h))
        }
        assertTrue(bonds.created.isEmpty())
        assertNull(controller.state.value.pairingAddress)
        assertNull(controller.state.value.confirmReplace)
    }

    @Test
    fun replacingAPairedDeviceAsksFirstAndBondsOnceAfterTheYes() {
        see(dev("REPL", "29 03"))
        controller.pair(dev("REPL", "29 03"))
        assertEquals("REPL", controller.state.value.confirmReplace)
        assertTrue(bonds.created.isEmpty()) // nothing before the answer
        assertNull(controller.state.value.pairingAddress)
        assertTrue(controller.state.value.scanning) // the list stays alive while the question is open
        controller.confirmReplace()
        assertEquals(listOf("REPL"), bonds.created)
        assertEquals("REPL", controller.state.value.pairingAddress)
        assertNull(controller.state.value.confirmReplace)
        // a second confirm (or tap) during the bonding changes nothing
        controller.confirmReplace()
        controller.pair(dev("REPL", "29 03"))
        assertEquals(1, bonds.created.size)
    }

    @Test
    fun declineLeavesEverythingAsItWas() {
        see(dev("REPL", "29 03"))
        controller.pair(dev("REPL", "29 03"))
        controller.cancelReplace()
        assertNull(controller.state.value.confirmReplace)
        assertTrue(bonds.created.isEmpty())
        assertEquals(RowState.SELECTABLE, row("REPL"))
    }

    @Test
    fun anOpenPairingWindowWithoutABondNeedsNoQuestion() {
        see(dev("OPEN", "22 03"))
        controller.pair(dev("OPEN", "22 03"))
        assertNull(controller.state.value.confirmReplace)
        assertEquals(listOf("OPEN"), bonds.created)
    }

    @Test
    fun theBondGenerationIsRememberedWithTheStep() {
        see(dev("OPEN", "22 03"))
        controller.pair(dev("OPEN", "22 03"))
        bonds.listener!!("OPEN", BondState.BONDING)
        bonds.listener!!("OPEN", BondState.BONDED)
        assertEquals(listOf("OPEN" to "CarNav-OPEN"), paired)
        assertEquals(listOf("OPEN" to 4), gens) // advertised 3, the pairing makes it 4
        assertTrue(controller.state.value.done)
    }

    @Test
    fun theGenerationWrapsAndAnUnknownOneIsNull() {
        see(dev("W", "22 FF"))
        controller.pair(dev("W", "22 FF"))
        bonds.listener!!("W", BondState.BONDED)
        assertEquals(listOf("W" to 0), gens)
        controller.close()
        gens.clear()
        controller.startScan()
        see(dev("N", null))
        controller.pair(dev("N", null))
        bonds.listener!!("N", BondState.BONDED)
        assertEquals(listOf("N" to null), gens)
    }

    @Test
    fun scanStopsAfterTheBondAndAPairedDeviceCannotBeTriedAgain() {
        see(dev("REPL", "29 03"))
        controller.pair(dev("REPL", "29 03"))
        controller.confirmReplace()
        val stoppedBefore = scan.stopped
        bonds.listener!!("REPL", BondState.BONDED)
        assertTrue(scan.stopped > stoppedBefore)
        assertFalse(controller.state.value.scanning)
        controller.pair(dev("REPL", "29 03"))
        controller.confirmReplace()
        assertEquals(1, bonds.created.size)
        val startedBefore = scan.started
        controller.startScan()
        assertEquals(startedBefore, scan.started)
    }

    @Test
    fun aRefusalOfTheReplacementShowsTheReplaceHelp() {
        see(dev("REPL", "29 03"))
        controller.pair(dev("REPL", "29 03"))
        controller.confirmReplace()
        bonds.listener!!("REPL", BondState.BONDING)
        bonds.listener!!("REPL", BondState.NONE) // at once: the adapter refused
        assertEquals(PairingProblem.REFUSED, controller.state.value.problem)
    }

    // ---- why a device lost the adapter ----

    private class Result { var value: Boolean? = null }

    private fun detect(storedGen: Int, seen: String?): Boolean? {
        val s = FakeScan()
        val r = Result()
        val d = ReplacedDetector(s, scheduler)
        d.check("AA", storedGen) { r.value = it }
        if (seen != null) s.listener!!.onResult(dev("AA", seen))
        return r.value
    }

    @Test
    fun aDifferentGenerationOnABondedAdapterMeansReplaced() {
        assertEquals(true, detect(3, "21 04"))
        assertEquals(true, detect(3, "29 04"))
    }

    @Test
    fun theSameGenerationOrAnOpenUnpairedAdapterIsNotReplaced() {
        assertEquals(false, detect(3, "21 03"))
        // the adapter was wiped (no bond, window open): the phone's pairing is gone, but nobody took it over
        assertEquals(false, detect(3, "22 04"))
    }

    @Test
    fun nothingSeenInTimeIsNotReplacedAndTheScanIsStopped() {
        val s = FakeScan()
        val r = Result()
        val d = ReplacedDetector(s, scheduler, timeoutMs = 8_000)
        d.check("AA", 3) { r.value = it }
        assertTrue(d.running)
        scheduler.advance(7_999)
        assertNull(r.value)
        scheduler.advance(2)
        assertEquals(false, r.value)
        assertEquals(1, s.stopped)
        assertFalse(d.running)
    }

    @Test
    fun otherDevicesAndOldFormatsAreIgnoredAndOnlyOneCheckRuns() {
        val s = FakeScan()
        val r = Result()
        val d = ReplacedDetector(s, scheduler)
        d.check("AA", 3) { r.value = it }
        s.listener!!.onResult(dev("BB", "21 09")) // someone else's adapter
        s.listener!!.onResult(dev("AA", "01")) // old layout: no generation to compare
        s.listener!!.onResult(dev("AA", null))
        assertNull(r.value)
        d.check("AA", 3) { r.value = true } // ignored: one runs already
        assertEquals(1, s.started)
        s.listener!!.onResult(dev("AA", "21 05"))
        assertEquals(true, r.value)
    }

    @Test
    fun aScanFailureEndsTheCheckAsNotReplaced() {
        val s = FakeScan()
        val r = Result()
        ReplacedDetector(s, scheduler).check("AA", 3) { r.value = it }
        s.listener!!.onFailed(1)
        assertEquals(false, r.value)
    }

    @Test
    fun advertisementHelpers() {
        val a = Advertisement(0x29, 2)
        assertTrue(a.bonded && a.replaceOpen)
        assertEquals(AdvCompat.OK, a.compat)
    }
}
