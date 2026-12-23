package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ble.AdvCompat
import com.smsoft.carnavigationhelper.vehicle.ble.AdvertisementParser
import com.smsoft.carnavigationhelper.vehicle.ble.BleEnvironment
import com.smsoft.carnavigationhelper.vehicle.ble.BondState
import com.smsoft.carnavigationhelper.vehicle.ble.BondTransport
import com.smsoft.carnavigationhelper.vehicle.ble.PairingController
import com.smsoft.carnavigationhelper.vehicle.ble.RowState
import com.smsoft.carnavigationhelper.vehicle.ble.ScanListener
import com.smsoft.carnavigationhelper.vehicle.ble.ScanMatcher
import com.smsoft.carnavigationhelper.vehicle.ble.ScanTransport
import com.smsoft.carnavigationhelper.vehicle.ble.ScannedDevice
import com.smsoft.carnavigationhelper.vehicle.ui.PairingScreenState
import com.smsoft.carnavigationhelper.vehicle.ui.toView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

// The advertisement exactly as the firmware sends it (ble_gatt.c advertise(), cn_pairing.h format 2): the advertising packet holds
// the flags and the service UUID, the scan response the name and the manufacturer data 05 FF FF FF <flags> <gen>
class PairingScanRecordTest {
    private fun hex(s: String) = s.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()

    // 02 01 06 | 11 07 <7d3a0001-5c2e-4b91-a6f4-2e8d19c0b7e3, little endian>
    private val advPacket = hex("02 01 06 11 07 E3 B7 C0 19 8D 2E F4 A6 91 4B 2E 5C 01 00 3A 7D")

    // 0C 09 "CarNav-9E42" | 05 FF FF FF <flags> <gen>
    private fun scanResponse(flags: Int, gen: Int) =
        hex("0C 09 43 61 72 4E 61 76 2D 39 45 34 32") + byteArrayOf(0x05, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), flags.toByte(), gen.toByte())

    // The raw record of Android: the advertising data as sent, then the scan response
    private fun packed(flags: Int, gen: Int) = advPacket + scanResponse(flags, gen)

    // The same, with the advertising data padded to 31 bytes
    private fun padded(flags: Int, gen: Int) = advPacket + ByteArray(31 - advPacket.size) + scanResponse(flags, gen)

    private val all = listOf(0x29, 0x22, 0x21, 0x2D, 0x26, 0x20)

    @Test
    fun everyFlagValueParsesFromTheScanResponseBytes() {
        for (flags in all) {
            for (raw in listOf(packed(flags, 7), padded(flags, 7), scanResponse(flags, 7))) {
                val adv = AdvertisementParser.parseScanRecord(raw)
                assertNotNull("0x%02X".format(flags), adv)
                assertEquals(flags, adv!!.flags)
                assertEquals(7, adv.gen)
                assertEquals(AdvCompat.OK, adv.compat)
            }
        }
    }

    @Test
    fun theFlagMeaningsOf0x29And0x22And0x21And0x2DAnd0x26And0x20() {
        val a29 = AdvertisementParser.parseScanRecord(padded(0x29, 0))!!
        assertTrue(a29.bonded && a29.replaceOpen && !a29.windowOpen && !a29.blocked)
        val a22 = AdvertisementParser.parseScanRecord(padded(0x22, 0))!!
        assertTrue(!a22.bonded && a22.windowOpen && !a22.replaceOpen && !a22.blocked)
        val a21 = AdvertisementParser.parseScanRecord(padded(0x21, 0))!!
        assertTrue(a21.bonded && !a21.windowOpen && !a21.replaceOpen && !a21.blocked)
        val a2d = AdvertisementParser.parseScanRecord(padded(0x2D, 0))!!
        assertTrue(a2d.bonded && a2d.replaceOpen && a2d.blocked)
        val a26 = AdvertisementParser.parseScanRecord(padded(0x26, 0))!!
        assertTrue(!a26.bonded && a26.windowOpen && a26.blocked)
        val a20 = AdvertisementParser.parseScanRecord(padded(0x20, 0))!!
        assertTrue(!a20.bonded && !a20.windowOpen && !a20.replaceOpen && !a20.blocked)
    }

    @Test
    fun theAdvertisingPacketAloneHasNoManufacturerData() {
        assertNull(AdvertisementParser.parseScanRecord(advPacket))
        assertNull(AdvertisementParser.parseScanRecord(advPacket + ByteArray(31 - advPacket.size)))
    }

    @Test
    fun anyOneSignOfTheAdapterIsEnoughForTheScanFilter() {
        val adv = AdvertisementParser.parseScanRecord(scanResponse(0x29, 0))
        assertTrue(ScanMatcher.accept(hasService = true, name = null, adv = null)) // the advertising packet
        assertTrue(ScanMatcher.accept(hasService = false, name = "CarNav-9E42", adv = null))
        assertTrue(ScanMatcher.accept(hasService = false, name = null, adv = adv)) // manufacturer data alone
        assertFalse(ScanMatcher.accept(hasService = false, name = "JBL Flip", adv = null))
        assertFalse(ScanMatcher.accept(hasService = false, name = null, adv = null))
    }

    // ---- scan results through the controller to the screen ----

    private class FakeScan : ScanTransport {
        var listener: ScanListener? = null
        var started = 0
        override fun start(serviceUuid: UUID, listener: ScanListener): Boolean {
            this.listener = listener
            started++
            return true
        }

        override fun stop() {}
    }

    private class FakeBonds : BondTransport {
        override fun start(listener: (address: String, state: BondState) -> Unit) {}
        override fun stop() {}
        override fun bondState(address: String) = BondState.NONE
        override fun createBond(address: String) = true
    }

    private class FakeEnv : BleEnvironment {
        override fun bluetoothEnabled() = true
        override fun hasPermissions() = true
        override fun isBonded(address: String) = false
    }

    private val address = "10:B4:1D:EA:9E:42"
    private val scan = FakeScan()
    private val scheduler = FakeScheduler()
    private val controller = PairingController(
        scan, FakeBonds(), FakeEnv(), { true }, scheduler, { _, _ -> }, hasStored = { false }, nowMs = { scheduler.now },
    )

    private fun result(raw: ByteArray, name: String?) =
        ScannedDevice(address, name, -55, AdvertisementParser.parseScanRecord(raw))

    private fun view() = controller.state.value.toView(null)

    @Test
    fun adapterWithReplaceWindowIsOfferedAndAsksBeforeReplacing() {
        controller.startScan()
        // the advertising packet first (UUID, no manufacturer data), then the scan response (name and flags 0x29)
        scan.listener!!.onResult(result(advPacket, null))
        assertEquals(PairingScreenState.FOUND, view().state)
        scan.listener!!.onResult(result(scanResponse(0x29, 0), "CarNav-9E42"))
        val ui = controller.state.value
        assertEquals(RowState.SELECTABLE, ui.rowState(address))
        assertEquals(0x29, ui.devices.single().adv!!.flags)
        assertEquals("CarNav-9E42", ui.devices.single().name)
        assertTrue(ui.replacesOtherDevice(address))
        assertEquals(PairingScreenState.FOUND_REPLACE, view().state)
        assertEquals(address, view().selected)
    }

    @Test
    fun theWholeRecordOfOneResultGivesTheSameScreen() {
        controller.startScan()
        scan.listener!!.onResult(result(padded(0x29, 0), "CarNav-9E42"))
        assertEquals(PairingScreenState.FOUND_REPLACE, view().state)
    }

    @Test
    fun everyFlagValueGivesItsScreen() {
        val expected = mapOf(
            0x29 to PairingScreenState.FOUND_REPLACE,
            0x22 to PairingScreenState.FOUND,
            0x21 to PairingScreenState.OTHER,
            0x2D to PairingScreenState.BLOCKED,
            0x26 to PairingScreenState.BLOCKED,
            0x20 to PairingScreenState.CLOSED,
        )
        for ((flags, screen) in expected) {
            val c = PairingController(scan, FakeBonds(), FakeEnv(), { true }, FakeScheduler(), { _, _ -> }, hasStored = { false })
            c.startScan()
            scan.listener!!.onResult(result(packed(flags, 3), "CarNav-9E42"))
            assertEquals("0x%02X".format(flags), screen, c.state.value.toView(null).state)
        }
    }

    @Test
    fun aRepeatedSearchFindsTheAdapterAgain() {
        controller.startScan()
        scan.listener!!.onResult(result(padded(0x29, 0), "CarNav-9E42"))
        controller.stopScan()
        controller.startScan() // "Search again": the list starts empty and the new scan finds it again
        assertEquals(PairingScreenState.SEARCHING, view().state)
        scan.listener!!.onResult(result(padded(0x29, 0), "CarNav-9E42"))
        assertEquals(PairingScreenState.FOUND_REPLACE, view().state)
        assertEquals(2, scan.started)
    }

    @Test
    fun theSearchRunsOnForTenMinutesWithoutAnyResult() {
        val c = PairingController(scan, FakeBonds(), FakeEnv(), { true }, scheduler, { _, _ -> }, hasStored = { false }, nowMs = { scheduler.now })
        c.startScan()
        scheduler.advance(9 * 60_000L)
        assertTrue(c.state.value.scanning)
        // the adapter is replugged late in the 10 minutes and still found
        scan.listener!!.onResult(result(padded(0x29, 0), "CarNav-9E42"))
        assertEquals(PairingScreenState.FOUND_REPLACE, c.state.value.toView(null).state)
        scheduler.advance(2 * 60_000L)
        assertFalse(c.state.value.scanning)
    }
}
