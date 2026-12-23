package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ble.AdapterWire
import com.smsoft.carnavigationhelper.vehicle.ble.AdvCompat
import com.smsoft.carnavigationhelper.vehicle.ble.AdvertisementParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// The wire constants of the web switch / bond replacement change (AdapterWire.kt), the 0x24 command, the advertisement
// parser and the switch rules. The constants are the spec values: they are compared with firmware WIRE.md by hand
class AdapterWireTest {
    private fun hex(s: String) = hexToBytes(s)
    private fun ByteArray.ints() = map { it.toInt() and 0xFF }

    // ---- constants ----

    @Test
    fun specValues() {
        assertEquals(0x24, AdapterWire.OP_SET_WEB)
        assertEquals(0x80L, AdapterWire.CAP_WEB_SWITCH)
        assertEquals(0x40, AdapterWire.STATUS_FLAG_WEB_OFF)
        assertEquals(0x80, AdapterWire.STATUS_FLAG_WEB_AP_UP)
        assertEquals(0x08, AdapterWire.ADV_F_REPLACE)
        assertEquals(0xFFFF, AdapterWire.ADV_COMPANY_ID)
        assertEquals(2, AdapterWire.ADV_FORMAT)
        assertEquals(2, AdapterWire.ADV_PAYLOAD_SIZE)
        assertEquals(1, AdapterWire.GEN_STEP_ON_BOND)
        assertEquals(1, VehicleProtocol.APP_MINOR)
        assertEquals(0x84, ControlErrors.NOT_ALLOWED_NOW)
        assertEquals(0x83, ControlErrors.RATE_LIMITED)
    }

    // ---- SetWeb command ----

    @Test
    fun setWebBytesParseAndErrors() {
        assertEquals(listOf(0x24, 0), ControlCommand.SetWeb(0).toBytes().ints())
        assertEquals(listOf(0x24, 1), ControlCommand.SetWeb(1).toBytes().ints())
        assertEquals(listOf(0x24, 2), ControlCommand.SetWeb(2).toBytes().ints())
        assertEquals(ControlCommand.SetWeb(2), ControlCommand.parse(hex("24 02")))
        assertNull(ControlCommand.parse(hex("24 03")))
        assertNull(ControlCommand.parse(hex("24")))
        assertNull(ControlCommand.parse(hex("24 01 00")))
        assertEquals(ControlErrors.BAD_ARGUMENT, ControlCommand.errorFor(hex("24 03")))
        assertEquals(ControlErrors.UNKNOWN_OPCODE_OR_LENGTH, ControlCommand.errorFor(hex("24")))
        assertEquals(ControlErrors.UNKNOWN_OPCODE_OR_LENGTH, ControlCommand.errorFor(hex("24 01 00")))
        var rejected = false
        try {
            ControlCommand.SetWeb(3)
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    // ---- status flags and capability ----

    @Test
    fun statusFlagsAndCapability() {
        fun st(flags: Int) = StatusCodec.parse(hex("03 03 03 %02X 78 37 10 0E 00 00 00 00 01 20 00 00".format(flags)))!!
        assertFalse(st(0x00).webOff)
        assertFalse(st(0x00).webApUp)
        assertTrue(st(0x80).webApUp)
        assertFalse(st(0x80).webOff)
        assertTrue(st(0x40).webOff)
        assertFalse(st(0x40).webApUp)
        assertTrue(st(0xC0).webOff && st(0xC0).webApUp)
        // the old flags are untouched by the new bits
        assertTrue(st(0xA1).txGateOpen && st(0xA1).awakeQualified && st(0xA1).webApUp)
        val with = DeviceInfoCodec.parse(hex("01 01 01  00 01 02  07 00  01 02 03 04 05 06  02  00  FF 00 00 00"))!!
        val without = DeviceInfoCodec.parse(hex("01 01 01  00 01 02  07 00  01 02 03 04 05 06  02  00  7F 00 00 00"))!!
        assertTrue(with.hasWebSwitch)
        assertFalse(without.hasWebSwitch)
    }

    // ---- advertisement parser (A1), WIRE.md section 4: payload [flags, gen], format 2 in the high nibble ----

    @Test
    fun payloadFlagsAndGen() {
        val a = AdvertisementParser.parsePayload(hex("29 07"))!!
        assertEquals(AdvCompat.OK, a.compat)
        assertTrue(a.bonded && a.replaceOpen)
        assertFalse(a.windowOpen)
        assertFalse(a.blocked)
        assertEquals(7, a.gen)
        assertEquals(2, a.format)
        val open = AdvertisementParser.parsePayload(hex("22 FF"))!!
        assertTrue(open.windowOpen && !open.bonded && !open.replaceOpen)
        assertEquals(255, open.gen)
        assertTrue(AdvertisementParser.parsePayload(hex("26 00"))!!.let { it.blocked && it.windowOpen && !it.bonded })
        assertTrue(AdvertisementParser.parsePayload(hex("2D 00"))!!.let { it.blocked && it.replaceOpen })
        assertTrue(AdvertisementParser.parsePayload(hex("21 00"))!!.let { it.bonded && !it.windowOpen && !it.replaceOpen })
    }

    @Test
    fun oldNewAndGarbagePayloads() {
        // the old layouts (1 byte, or 3 bytes with the state byte first) and wrong sizes: unknown version
        assertEquals(AdvCompat.UNKNOWN_VERSION, AdvertisementParser.parsePayload(hex("01"))!!.compat)
        assertEquals(AdvCompat.UNKNOWN_VERSION, AdvertisementParser.parsePayload(hex("01 11 03"))!!.compat)
        assertEquals(AdvCompat.UNKNOWN_VERSION, AdvertisementParser.parsePayload(hex("22 03 00"))!!.compat)
        // another format number: format 1 and format 3
        assertEquals(AdvCompat.UNKNOWN_VERSION, AdvertisementParser.parsePayload(hex("12 03"))!!.compat)
        assertEquals(AdvCompat.UNKNOWN_VERSION, AdvertisementParser.parsePayload(hex("32 03"))!!.compat)
        assertNull(AdvertisementParser.parsePayload(null))
        assertNull(AdvertisementParser.parsePayload(ByteArray(0)))
    }

    @Test
    fun scanRecordWalk() {
        // flags, a short uuid, name, manufacturer data 05 FF FF FF 29 07
        val record = hex("02 01 06  03 03 AA BB  0C 09 43 61 72 4E 61 76 2D 39 45 34 32  05 FF FF FF 29 07  00 00 00")
        val a = AdvertisementParser.parseScanRecord(record)!!
        assertTrue(a.bonded && a.replaceOpen)
        assertEquals(7, a.gen)
        // the old 5-byte record FF FF <state> <flags> <gen>: unknown version
        assertEquals(AdvCompat.UNKNOWN_VERSION, AdvertisementParser.parseScanRecord(hex("02 01 06  06 FF FF FF 01 19 07"))!!.compat)
        // someone else's manufacturer data
        assertNull(AdvertisementParser.parseScanRecord(hex("02 01 06  05 FF 4C 00 29 07")))
        // no manufacturer record, empty, truncated, zero length in front
        assertNull(AdvertisementParser.parseScanRecord(hex("02 01 06  03 03 AA BB")))
        assertNull(AdvertisementParser.parseScanRecord(ByteArray(0)))
        assertNull(AdvertisementParser.parseScanRecord(null))
        assertNull(AdvertisementParser.parseScanRecord(hex("05 FF FF FF 29")))
        assertNull(AdvertisementParser.parseScanRecord(hex("00 05 FF FF FF 29 07")))
        assertNull(AdvertisementParser.parseScanRecord(hex("FF FF FF")))
    }

    // ---- web switch rules and sender ----

    private fun info(caps: Long) = DeviceInfo(1, 1, 1, 1, 0, 0, 1, "A1B2C3D4E5F6", 1, false, caps)
    private fun status(flags: Int) = AdapterStatus(3, 3, 3, flags, 14_000, 100, 0, 0, 0)

    @Test
    fun switchIsShownOnlyWithLinkCapabilityAndStatus() {
        val caps = AdapterWire.CAP_WEB_SWITCH
        assertFalse(WebSwitchRules.ui(LinkState.CONNECTED, info(0x7F), status(0)).visible) // no capability
        assertFalse(WebSwitchRules.ui(LinkState.WAITING_RETRY, info(caps), status(0)).visible) // no link
        assertFalse(WebSwitchRules.ui(LinkState.CONNECTED, null, status(0)).visible)
        assertFalse(WebSwitchRules.ui(LinkState.CONNECTED, info(caps), null).visible) // no Status yet
        val on = WebSwitchRules.ui(LinkState.CONNECTED, info(caps), status(0x80))
        assertTrue(on.visible && !on.off && on.apUp && !on.onceOffered)
        assertEquals("CarNav-E5F6", on.network) // "CarNav-" + the last 4 hex digits of hw_id (A1B2C3D4E5F6)
        val onDown = WebSwitchRules.ui(LinkState.CONNECTED, info(caps), status(0x00))
        assertTrue(onDown.visible && !onDown.off && !onDown.apUp)
        // the state is the Status flags: off, and off with an "on until parked" network up
        val off = WebSwitchRules.ui(LinkState.CONNECTED, info(caps), status(0x40))
        assertTrue(off.off && !off.apUp && off.onceOffered)
        val offOnce = WebSwitchRules.ui(LinkState.CONNECTED, info(caps), status(0xC0))
        assertTrue(offOnce.off && offOnce.apUp && offOnce.onceOffered)
    }

    @Test
    fun refusalsBecomeMessages() {
        assertEquals(WebSwitchMessage.BUSY, WebSwitchRules.message(ControlResult(0x24, 0x84)))
        assertEquals(WebSwitchMessage.FAILED, WebSwitchRules.message(ControlResult(0x24, 0x83)))
        assertEquals(WebSwitchMessage.FAILED, WebSwitchRules.message(ControlResult(0x24, 0x81)))
        assertEquals(WebSwitchMessage.FAILED, WebSwitchRules.message(ControlResult(0x24, 0x80)))
        assertEquals(WebSwitchMessage.NONE, WebSwitchRules.message(ControlResult(0x24, 0)))
        // another opcode's refusal is not the switch's business
        assertEquals(WebSwitchMessage.NONE, WebSwitchRules.message(ControlResult(0x03, 0x84)))
    }

    @Test
    fun senderKeepsTheAdapterSpacingAndOnlySendsValidModes() {
        var now = 10_000L
        val sent = ArrayList<ControlCommand>()
        val sender = WebSwitchSender({ sent += it }, { now })
        assertEquals(WebSwitchSender.Outcome.SENT, sender.set(0))
        now += 1_500
        assertEquals(WebSwitchSender.Outcome.TOO_SOON, sender.set(1)) // not sent: the adapter would answer 0x83
        now += 700 // 2.2 s after the first
        assertEquals(WebSwitchSender.Outcome.SENT, sender.set(1))
        // a refused tap did not move the clock
        assertEquals(WebSwitchSender.Outcome.BAD_MODE, sender.set(3))
        assertEquals(WebSwitchSender.Outcome.BAD_MODE, sender.set(-1))
        assertEquals(listOf(ControlCommand.SetWeb(0), ControlCommand.SetWeb(1)), sent)
    }
}
