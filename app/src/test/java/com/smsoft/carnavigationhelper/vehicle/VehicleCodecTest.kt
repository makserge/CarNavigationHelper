package com.smsoft.carnavigationhelper.vehicle

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

// Hand-built byte arrays for every record type (little-endian), truncated and garbage input
class VehicleCodecTest {

    private fun frame(hex: String): FrameParseResult = VehicleFrameCodec.parse(hexToBytes(hex))

    private fun ok(hex: String): VehicleFrame = (frame(hex) as FrameParseResult.Ok).frame

    private fun rec(recordHex: String): SignalRecord = ok("01 00 00 00 00 00 00 00  $recordHex").records.single()

    // ---- Vehicle Data ----

    @Test
    fun specExampleRecordDecodes() {
        // header: major 1, flags 0, seq 5, t_ms 10000; record: SOC_DISPLAY 81.4 %, valid, UDS, 0.3 s old
        val f = ok("01 00 05 00 10 27 00 00  01 02 04 03 00 2E 03")
        assertEquals(1, f.header.protoMajor)
        assertEquals(5, f.header.seq)
        assertEquals(10_000L, f.header.tMs)
        assertFalse(f.header.snapshot)
        assertEquals(1, f.records.size)
        val r = f.records[0]
        assertEquals(SignalIds.SOC_DISPLAY, r.id)
        assertEquals(QualityState.VALID, r.quality.state)
        assertEquals(QualitySource.UDS, r.quality.source)
        assertEquals(300L, r.ageMs)
        assertEquals(814L, r.raw)
        assertEquals(81.4, r.physical!!, 1e-9)
    }

    @Test
    fun headerFlagsAndSequenceAreLittleEndian() {
        val f = ok("01 07 34 12 78 56 34 12")
        assertTrue(f.header.snapshot)
        assertTrue(f.header.moreFollows)
        assertTrue(f.header.mock)
        assertEquals(0x1234, f.header.seq)
        assertEquals(0x12345678L, f.header.tMs)
        assertTrue(f.records.isEmpty())
    }

    @Test
    fun everyCatalogueTypeDecodesFromHandBuiltBytes() {
        // u16 0.1: SOC_BMS 100.0 % = 1000 = 0xE8 0x03
        assertEquals(100.0, rec("02 02 00 00 00 E8 03").physical!!, 1e-9)
        // s16 0.1: HV_CURRENT -123.4 A = -1234 = 0xFB2E
        assertEquals(-123.4, rec("04 02 00 00 00 2E FB").physical!!, 1e-9)
        // s16 0.01: HV_POWER -120.00 kW = -12000 = 0xD120
        assertEquals(-120.0, rec("05 02 00 00 00 20 D1").physical!!, 1e-9)
        // u16 1: CELL_V_MIN 3815 mV = 0x0EE7
        assertEquals(3815.0, rec("08 02 00 00 00 E7 0E").physical!!, 1e-9)
        // u16 0.001: V12_CAR 12.450 V = 12450 = 0x30A2
        assertEquals(12.45, rec("0D 02 00 00 00 A2 30").physical!!, 1e-9)
        // u8 1: V12_SOC_EST 80 %
        assertEquals(80.0, rec("0E 01 00 00 00 50").physical!!, 1e-9)
        // u32 0.1: ODOMETER 123456.7 km = 1234567 = 0x0012D687
        assertEquals(123456.7, rec("10 04 00 00 00 87 D6 12 00").physical!!, 1e-6)
        // u16 0.01: SPEED 100.00 km/h = 10000 = 0x2710
        assertEquals(100.0, rec("11 02 00 00 00 10 27").physical!!, 1e-9)
        // s16 0.1: OUTSIDE_TEMP -5.5 = -55 = 0xFFC9
        assertEquals(-5.5, rec("12 02 00 00 00 C9 FF").physical!!, 1e-9)
        // enum u8: CHARGE_STATE 3 (DC)
        assertEquals(3.0, rec("13 01 00 00 00 03").physical!!, 1e-9)
        // u32 1: ENERGY_IN_TOTAL 70000 Wh = 0x00011170
        assertEquals(70000.0, rec("16 04 00 00 00 70 11 01 00").physical!!, 1e-9)
        // u8: CELL_COUNT 96
        assertEquals(96.0, rec("19 01 00 00 00 60").physical!!, 1e-9)
    }

    @Test
    fun everyCatalogueSignalRoundTripsThroughBuildAndParse() {
        val records = SignalCatalogue.all.map { d ->
            val value = if (d.type.signed) -12.5 else 42.0
            SignalRecord.of(d, value, QualityState.VALID, QualitySource.MOCK, 1500)
        }
        val frames = VehicleFrameCodec.buildBatch(0, 1234, FrameHeader.FLAG_MOCK, records)
        val back = frames.flatMap { (VehicleFrameCodec.parse(it) as FrameParseResult.Ok).frame.records }
        assertEquals(records, back)
        assertEquals(SignalCatalogue.all.size, back.size)
    }

    @Test
    fun catalogueHasUniqueIdsAndNames() {
        assertEquals(SignalCatalogue.all.size, SignalCatalogue.all.map { it.id }.toSet().size)
        assertEquals(SignalCatalogue.all.size, SignalCatalogue.all.map { it.name }.toSet().size)
        assertEquals(38, SignalCatalogue.all.size)
        assertTrue(SignalCatalogue.all.all { it.id in 1..0xEF })
    }

    @Test
    fun unknownRecordsAreSkippedByLength() {
        // unknown id 0x7E (3 bytes), id 0x00, reserved 0xF1, then a known SPEED record that must still decode
        val f = ok(
            "01 00 00 00 00 00 00 00  7E 03 00 00 00 AA BB CC  00 01 00 00 00 11  F1 00 00 00 00  11 02 00 00 00 10 27",
        )
        assertEquals(3, f.skippedRecords)
        assertEquals(listOf(SignalIds.SPEED), f.records.map { it.id })
    }

    @Test
    fun knownIdWithWrongLengthIsSkippedNotGuessed() {
        // SOC_DISPLAY announced with 1 byte instead of 2
        val f = ok("01 00 00 00 00 00 00 00  01 01 00 00 00 05")
        assertTrue(f.records.isEmpty())
        assertEquals(1, f.skippedRecords)
    }

    @Test
    fun reservedQualityBitsAreIgnored() {
        val r = rec("01 02 F5 00 00 10 00") // 0xF5 = reserved bits set, state STALE, source UDS
        assertEquals(QualityState.STALE, r.quality.state)
        assertEquals(QualitySource.UDS, r.quality.source)
    }

    @Test
    fun invalidAndNotAvailableValuesNeverBecomeNumbers() {
        // INVALID carries the raw value for debugging, but no number
        val invalid = rec("01 02 02 00 00 E8 03")
        assertEquals(QualityState.INVALID, invalid.quality.state)
        assertEquals(1000L, invalid.raw)
        assertNull(invalid.physical)
        // NOT_AVAILABLE quality
        assertNull(rec("01 02 03 00 00 FF FF").physical)
        // VALID but the reserved raw value of the type: u16 0xFFFF, s16 0x7FFF, u8 0xFF, u32 0xFFFFFFFF
        assertNull(rec("01 02 00 00 00 FF FF").physical)
        assertNull(rec("04 02 00 00 00 FF 7F").physical)
        assertNull(rec("0E 01 00 00 00 FF").physical)
        assertNull(rec("10 04 00 00 00 FF FF FF FF").physical)
        // 0x7FFE is the largest real s16 value
        assertNotNull(rec("04 02 00 00 00 FE 7F").physical)
    }

    @Test
    fun ageUnknownIsNull() {
        assertNull(rec("01 02 00 FF FF 10 00").ageMs)
        assertEquals(6_553_400L, rec("01 02 00 FE FF 10 00").ageMs) // 0xFFFE, the largest known age
    }

    @Test
    fun truncatedAndWrongVersionFramesAreRejected() {
        assertEquals(RejectReason.TOO_SHORT, (frame("") as FrameParseResult.Rejected).reason)
        assertEquals(RejectReason.TOO_SHORT, (frame("01 00 00 00 00 00 00") as FrameParseResult.Rejected).reason)
        assertEquals(RejectReason.MAJOR_MISMATCH, (frame("02 00 00 00 00 00 00 00") as FrameParseResult.Rejected).reason)
        // record header cut short (3 bytes after the frame header)
        assertEquals(
            RejectReason.MALFORMED_RECORD,
            (frame("01 00 00 00 00 00 00 00  01 02 00") as FrameParseResult.Rejected).reason,
        )
        // record says 2 value bytes, only 1 present
        assertEquals(
            RejectReason.MALFORMED_RECORD,
            (frame("01 00 00 00 00 00 00 00  01 02 00 00 00 05") as FrameParseResult.Rejected).reason,
        )
        // a good record followed by a cut one: the whole frame is rejected
        assertTrue(frame("01 00 00 00 00 00 00 00  11 02 00 00 00 10 27  11 02 00") is FrameParseResult.Rejected)
        // an unknown id with a length that runs past the end
        assertTrue(frame("01 00 00 00 00 00 00 00  7E FF 00 00 00 01") is FrameParseResult.Rejected)
    }

    @Test
    fun everyTruncationOfAValidFrameIsHandledWithoutException() {
        val full = hexToBytes("01 00 05 00 10 27 00 00  01 02 04 03 00 2E 03  04 02 00 00 00 2E FB  10 04 00 00 00 87 D6 12 00")
        for (n in 0..full.size) {
            val r = VehicleFrameCodec.parse(full.copyOf(n))
            // only the exact record boundaries are complete frames
            val boundary = n == 8 || n == 15 || n == 22 || n == 31
            assertEquals("length $n", boundary, r is FrameParseResult.Ok)
        }
    }

    @Test
    fun garbageNeverThrows() {
        val rnd = Random(42)
        repeat(20_000) {
            val b = ByteArray(rnd.nextInt(80)).also { rnd.nextBytes(it) }
            if (b.isNotEmpty() && rnd.nextBoolean()) b[0] = 1
            val r = VehicleFrameCodec.parse(b)
            if (r is FrameParseResult.Ok) assertTrue(r.frame.records.all { it.def != null })
            StatusCodec.parse(b)
            DeviceInfoCodec.parse(b)
            CellBlockCodec.parse(b)
            ControlCommand.parse(b)
        }
    }

    @Test
    fun batchSplitsIntoSelfContainedFramesWithMoreFlagAndSeq() {
        val def = SignalCatalogue.byId(SignalIds.SOC_DISPLAY)!!
        val records = (1..10).map { SignalRecord.of(def, it.toDouble(), QualityState.VALID, QualitySource.UDS, 0) }
        // 8 header + 3 records of 7 bytes = 29 <= 30; the 4th does not fit
        val frames = VehicleFrameCodec.buildBatch(0xFFFE, 99, 0, records, maxLen = 30)
        assertEquals(4, frames.size)
        val parsed = frames.map { (VehicleFrameCodec.parse(it) as FrameParseResult.Ok).frame }
        assertEquals(listOf(0xFFFE, 0xFFFF, 0, 1), parsed.map { it.header.seq })
        assertEquals(listOf(true, true, true, false), parsed.map { it.header.moreFollows })
        assertEquals(10, parsed.sumOf { it.records.size })
        assertTrue(frames.all { it.size <= 30 })
    }

    @Test
    fun physicalToRawRoundsAndClamps() {
        val soc = SignalCatalogue.byId(SignalIds.SOC_DISPLAY)!!
        assertEquals(814L, soc.toRaw(81.4))
        val cur = SignalCatalogue.byId(SignalIds.HV_CURRENT)!!
        assertEquals(-1234L, cur.toRaw(-123.4))
        assertEquals(0x7FFEL, cur.toRaw(1e9)) // never the reserved value
        assertEquals(0L, soc.toRaw(-5.0))
    }

    // ---- Status ----

    @Test
    fun statusDecodesAllFields() {
        val s = StatusCodec.parse(hexToBytes("03 03 03 21 78 37 10 0E 00 00 10 00 01 FF 00 00"))!!
        assertEquals(AdapterState.ACTIVE_POLLING, s.adapterState)
        assertEquals(CanLink.NORMAL, s.canLink)
        assertEquals(CarState.READY_DRIVING, s.carState)
        assertTrue(s.txGateOpen)
        assertTrue(s.awakeQualified)
        assertFalse(s.mock)
        assertFalse(s.faultLatched)
        assertEquals(14200, s.v12mV)
        assertEquals(3600L, s.uptimeS)
        assertEquals(ErrorCodes.UDS_TIMEOUT_BACKOFF, s.lastError)
        assertEquals(PollProfile.DASHBOARD, s.pollProfile)
        assertEquals(255, s.qualifyS)
    }

    @Test
    fun statusFlagsAndUnknownValues() {
        val s = StatusCodec.parse(hexToBytes("09 02 06 1E 00 00 00 00 00 00 50 00 07 00 AA BB"))!!
        assertNull(s.adapterState) // 9 is not a known state: shown as unknown, not a failure
        assertEquals(CanLink.LISTEN_TRAFFIC, s.canLink)
        assertEquals(CarState.GOING_TO_SLEEP, s.carState)
        assertTrue(s.undervoltageGuard && s.rateLimited && s.faultLatched && s.mock)
        assertFalse(s.txGateOpen)
        assertNull(s.pollProfile)
        assertEquals(ErrorCodes.BLE_AUTH_FAILURE, s.lastError)
    }

    @Test
    fun statusTruncatedIsNullLongerIsAccepted() {
        val full = hexToBytes("01 01 01 00 00 00 00 00 00 00 00 00 00 00 00 00")
        for (n in 0 until 16) assertNull(StatusCodec.parse(full.copyOf(n)))
        assertNotNull(StatusCodec.parse(full + byteArrayOf(1, 2, 3)))
    }

    @Test
    fun statusBuildMatchesHandBuiltBytes() {
        val bytes = hexToBytes("03 03 03 21 78 37 10 0E 00 00 10 00 01 FF 00 00")
        assertArrayEquals(bytes, StatusCodec.build(StatusCodec.parse(bytes)!!))
    }

    // ---- Device Info ----

    @Test
    fun deviceInfoDecodes() {
        val d = DeviceInfoCodec.parse(hexToBytes("01 01 01  00 01 02  07 00  01 02 03 04 05 06  02  01  0F 00 00 00"))!!
        assertEquals(1, d.protoMajor)
        assertEquals(1, d.protoMinor)
        assertEquals("0.1.2+7", d.fwVersion)
        assertEquals("010203040506", d.hwId)
        assertEquals(2, d.hwRev)
        assertTrue(d.mock)
        assertEquals(0x0FL, d.capabilities)
        assertTrue(d.hasCellBlock)
        assertEquals(Compat.OK, ProtocolCompat.check(d))
    }

    // Capability bit 4 = on-demand DTC read (secure firmware 2026-12-02); the other bits keep their meaning
    @Test
    fun deviceInfoDtcReadBit() {
        val dtc = DeviceInfoCodec.parse(hexToBytes("01 01 01  00 01 02  07 00  01 02 03 04 05 06  02  00  11 00 00 00"))!!
        assertTrue(dtc.hasDtcRead)
        assertTrue(dtc.hasCellBlock)
        val old = DeviceInfoCodec.parse(hexToBytes("01 01 01  00 01 02  07 00  01 02 03 04 05 06  02  00  0F 00 00 00"))!!
        assertFalse(old.hasDtcRead)
        assertEquals(1L shl 4, VehicleProtocol.CAP_DTC_READ)
    }

    @Test
    fun releaseBondCommandBytesParseAndCapability() {
        assertEquals(listOf(0x23, 0xA5), ControlCommand.ReleaseBond.toBytes().map { it.toInt() and 0xFF })
        assertEquals(ControlCommand.ReleaseBond, ControlCommand.parse(hexToBytes("23 A5")))
        assertEquals(null, ControlCommand.parse(hexToBytes("23")))
        assertEquals(null, ControlCommand.parse(hexToBytes("23 00")))
        assertEquals(null, ControlCommand.parse(hexToBytes("23 A5 00")))
        assertEquals(ControlErrors.BAD_ARGUMENT, ControlCommand.errorFor(hexToBytes("23 00")))
        assertEquals(ControlErrors.UNKNOWN_OPCODE_OR_LENGTH, ControlCommand.errorFor(hexToBytes("23")))
        val with = DeviceInfoCodec.parse(hexToBytes("01 01 01  00 01 02  07 00  01 02 03 04 05 06  02  00  2F 00 00 00"))!!
        val without = DeviceInfoCodec.parse(hexToBytes("01 01 01  00 01 02  07 00  01 02 03 04 05 06  02  00  1F 00 00 00"))!!
        assertTrue(with.hasBondRelease)
        assertFalse(without.hasBondRelease)
        assertEquals(1L shl 5, VehicleProtocol.CAP_BOND_RELEASE)
    }

    @Test
    fun requestDtcCommandBytesAndParse() {
        assertEquals("04 02", ControlCommand.RequestDtc(2).toBytes().toHex())
        assertEquals(ControlCommand.RequestDtc(1), ControlCommand.parse(hexToBytes("04 01")))
        assertEquals(null, ControlCommand.parse(hexToBytes("04 03")))
        assertEquals(null, ControlCommand.parse(hexToBytes("04")))
        assertEquals(ControlErrors.BAD_ARGUMENT, ControlCommand.errorFor(hexToBytes("04 09")))
    }

    @Test
    fun dtcResultParsing() {
        // BMS with one record 00A624, status 0x08 (confirmed); real value of the car, DTC_FINDINGS.md
        val ok = DtcCodec.parse(hexToBytes("00 00  59 02 0C  00 A6 24 08"))!!
        assertTrue(ok.ok)
        assertEquals(0, ok.ecu)
        assertEquals(listOf(DtcRecord("00A624", 0x08)), ok.records)
        assertTrue(ok.records[0].confirmed)
        assertFalse(ok.records[0].pending)
        // no fault: header only
        assertEquals(emptyList<DtcRecord>(), DtcCodec.parse(hexToBytes("01 00  59 02 0C"))!!.records)
        // failure with the NRC, or 0 for a timeout
        val bad = DtcCodec.parse(hexToBytes("02 01 31"))!!
        assertFalse(bad.ok)
        assertEquals(0x31, bad.nrc)
        // garbage
        assertEquals(null, DtcCodec.parse(hexToBytes("05 00  59 02 0C")))
        assertEquals(null, DtcCodec.parse(hexToBytes("00 00  59 02 0C  00 A6")))
        assertEquals(null, DtcCodec.parse(hexToBytes("00 02 00")))
    }

    @Test
    fun deviceInfoCompatibilityRules() {
        fun info(major: Int, minAppMinor: Int) = DeviceInfoCodec.parse(
            hexToBytes("%02X 01 %02X  00 01 02  07 00  01 02 03 04 05 06  02  00  00 00 00 00".format(major, minAppMinor)),
        )!!
        assertEquals(Compat.MAJOR_MISMATCH, ProtocolCompat.check(info(2, 0)))
        assertEquals(Compat.APP_UPDATE_REQUIRED, ProtocolCompat.check(info(1, 2)))
        assertEquals(Compat.OK, ProtocolCompat.check(info(1, 1)))
        assertEquals(Compat.OK, ProtocolCompat.check(info(1, 2), appMinor = 2))
        // An adapter of the old minor 0 (before the web switch and the bond replacement): update the adapter
        assertEquals(Compat.ADAPTER_UPDATE_REQUIRED, ProtocolCompat.check(info(1, 1), minAdapterMinor = 2))
        assertFalse(info(1, 0).hasCellBlock)
    }

    @Test
    fun deviceInfoTruncatedIsNullAndRoundTrips() {
        val bytes = hexToBytes("01 01 01  00 01 02  07 00  01 02 03 04 05 06  02  01  0F 00 00 00")
        for (n in 0 until 20) assertNull(DeviceInfoCodec.parse(bytes.copyOf(n)))
        assertArrayEquals(bytes, DeviceInfoCodec.build(DeviceInfoCodec.parse(bytes)!!))
    }

    // ---- Control ----

    @Test
    fun controlOpcodeBytes() {
        assertArrayEquals(hexToBytes("01 03"), ControlCommand.SetPollProfile(PollProfile.CHARGING).toBytes())
        assertArrayEquals(hexToBytes("02"), ControlCommand.RequestSnapshot.toBytes())
        assertArrayEquals(hexToBytes("03"), ControlCommand.RequestCellBlock.toBytes())
        assertArrayEquals(hexToBytes("10 04 08"), ControlCommand.SetMockScenario(4, 8).toBytes())
        assertArrayEquals(hexToBytes("20"), ControlCommand.RequestDisconnect.toBytes())
        assertArrayEquals(hexToBytes("21"), ControlCommand.RequestAdapterSleep.toBytes())
        assertArrayEquals(hexToBytes("22"), ControlCommand.ClearFault.toBytes())
    }

    @Test
    fun controlParseIsStrict() {
        assertEquals(ControlCommand.SetPollProfile(PollProfile.DRIVING), ControlCommand.parse(hexToBytes("01 02")))
        assertNull(ControlCommand.parse(hexToBytes("01 04"))) // profile out of range
        assertNull(ControlCommand.parse(hexToBytes("01")))
        assertNull(ControlCommand.parse(hexToBytes("01 01 00"))) // extra byte
        assertNull(ControlCommand.parse(hexToBytes("02 00"))) // extra byte
        assertNull(ControlCommand.parse(hexToBytes("10 01 03"))) // speed 3 is not 1, 2, 4, 8
        assertNull(ControlCommand.parse(ByteArray(0)))
        assertEquals(ControlErrors.BAD_ARGUMENT, ControlCommand.errorFor(hexToBytes("01 09")))
        assertEquals(ControlErrors.UNKNOWN_OPCODE_OR_LENGTH, ControlCommand.errorFor(hexToBytes("01")))
        assertEquals(ControlErrors.UNKNOWN_OPCODE_OR_LENGTH, ControlCommand.errorFor(hexToBytes("55")))
    }

    @Test
    fun onlyElevenOpcodesExistAndNoOtherByteStringParses() {
        // INV-11 on the app side: nothing but the eleven opcodes can be expressed
        val accepted = HashSet<String>()
        fun probe(b: ByteArray) {
            if (ControlCommand.parse(b) != null) accepted += b.toHex()
        }
        probe(ByteArray(0))
        for (a in 0..255) {
            probe(byteArrayOf(a.toByte()))
            for (b in 0..255) {
                probe(byteArrayOf(a.toByte(), b.toByte()))
                for (c in intArrayOf(0, 1, 2, 3, 4, 8, 9, 0x55, 0xFF)) probe(byteArrayOf(a.toByte(), b.toByte(), c.toByte()))
            }
        }
        for (a in 0..255) for (len in 4..8) probe(ByteArray(len) { if (it == 0) a.toByte() else 1 })
        assertEquals(setOf("02", "03", "05", "20", "21", "22"), accepted.filter { it.length == 2 }.toSet())
        assertEquals(4, accepted.count { it.length == 5 && it.startsWith("01") }) // profiles 0..3
        assertEquals(4 * 256, accepted.count { it.length == 8 && it.startsWith("10") }) // speed 1,2,4,8 x 256 scenarios
        assertEquals(3, accepted.count { it.length == 5 && it.startsWith("04") }) // DTC read of ECU 0..2
        assertEquals(1, accepted.count { it.length == 5 && it.startsWith("23") }) // release bond: only [23 A5]
        assertEquals(3, accepted.count { it.length == 5 && it.startsWith("24") }) // web switch: modes 0..2 only
        assertEquals(6 + 4 + 3 + 1 + 3 + 4 * 256, accepted.size)
    }

    // ---- Cell Block ----

    @Test
    fun cellBlockPageDecodesFromHandBuiltBytes() {
        // major 1, page 0 of 6, 96 cells, t_ms 1000; cells 3700, 3701, then unread (0xFFFF) and 13 x 3800
        val hex = "01 00 06 60 E8 03 00 00  74 0E 75 0E FF FF " + "D8 0E ".repeat(13)
        val p = CellBlockCodec.parse(hexToBytes(hex))!!
        assertEquals(0, p.page)
        assertEquals(6, p.pageCount)
        assertEquals(96, p.cellCount)
        assertEquals(1000L, p.tMs)
        assertEquals(listOf(3700, 3701, null) + List(13) { 3800 }, p.cellMv)
        assertNull(CellBlockCodec.parse(hexToBytes(hex).copyOf(39)))
        assertNull(CellBlockCodec.parse(hexToBytes(hex).also { it[0] = 2 }))
    }

    private fun pages(cells: List<Int?>, t: Long = 5000) = CellBlockCodec.buildPages(cells, t)

    private val cells96 = List(96) { 3700 + it }

    @Test
    fun cellBlockAssemblesSixPages() {
        val a = CellBlockAssembler()
        val p = pages(cells96)
        assertEquals(6, p.size)
        assertTrue(p.all { it.size == 40 })
        for (i in 0 until 5) assertEquals(CellBlockResult.Progress(i + 1, 6), a.accept(p[i], 100))
        val done = a.accept(p[5], 777) as CellBlockResult.Complete
        assertEquals(cells96, done.block.cellMv)
        assertEquals(5000L, done.block.tMs)
        assertEquals(777L, done.block.receivedAtMs)
        assertEquals(3700, done.block.minMv)
        assertEquals(3795, done.block.maxMv)
        assertEquals(95, done.block.deltaMv)
        assertFalse(a.inProgress)
    }

    @Test
    fun cellBlockPagesInAnyOrderAndRepeatedPagesWork() {
        val a = CellBlockAssembler()
        val p = pages(cells96)
        for (i in listOf(3, 1, 1, 5, 0, 4)) a.accept(p[i], 0)
        val done = a.accept(p[2], 0) as CellBlockResult.Complete
        assertEquals(cells96, done.block.cellMv)
    }

    @Test
    fun cellBlockNewTimestampStartsOver() {
        val a = CellBlockAssembler()
        val old = pages(cells96, 1000)
        val fresh = pages(cells96.map { it + 10 }, 2000)
        for (i in 0 until 4) a.accept(old[i], 0)
        // a page of a newer block drops the half-received old one
        assertEquals(CellBlockResult.Progress(1, 6), a.accept(fresh[0], 0))
        for (i in 1 until 5) a.accept(fresh[i], 0)
        val done = a.accept(fresh[5], 0) as CellBlockResult.Complete
        assertEquals(3710, done.block.minMv)
    }

    @Test
    fun cellBlockLostPageNeverCompletes() {
        val a = CellBlockAssembler()
        val p = pages(cells96)
        for (i in listOf(0, 1, 2, 4, 5)) assertTrue(a.accept(p[i], 0) is CellBlockResult.Progress)
        assertTrue(a.inProgress)
        a.reset()
        assertFalse(a.inProgress)
    }

    @Test
    fun cellBlockKeepsUnreadCellsAsNullAndTrimsPadding() {
        val cells = List(20) { if (it == 3) null else 3600 + it }
        val a = CellBlockAssembler()
        val p = pages(cells)
        assertEquals(2, p.size)
        a.accept(p[0], 0)
        val done = a.accept(p[1], 0) as CellBlockResult.Complete
        assertEquals(20, done.block.cellMv.size)
        assertNull(done.block.cellMv[3])
        assertEquals(3600, done.block.minMv)
    }

    @Test
    fun cellBlockBadPagesAreRejected() {
        val a = CellBlockAssembler()
        val good = pages(cells96)[0]
        assertEquals(CellBlockResult.Rejected, a.accept(good.copyOf(39), 0))
        assertEquals(CellBlockResult.Rejected, a.accept(good.copyOf().also { it[0] = 3 }, 0))
        assertEquals(CellBlockResult.Rejected, a.accept(good.copyOf().also { it[1] = 6 }, 0)) // page >= count
        assertEquals(CellBlockResult.Rejected, a.accept(good.copyOf().also { it[2] = 0 }, 0)) // zero pages
        assertEquals(CellBlockResult.Rejected, a.accept(good.copyOf().also { it[3] = 120 }, 0)) // cells do not fit
        assertEquals(CellBlockResult.Rejected, a.accept(good.copyOf().also { it[3] = 10 }, 0)) // too few for 6 pages
        assertFalse(a.inProgress)
    }
}
