package com.smsoft.carnavigationhelper.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Change spec 2026-12-08, batch 2: catalogue rows, cell page trailer, the models of C.3
class VehicleBatch2Test {
    private fun rec(recordHex: String): SignalRecord {
        val r = VehicleFrameCodec.parse(hexToBytes("01 00 00 00 00 00 00 00  $recordHex"))
        return (r as FrameParseResult.Ok).frame.records.single()
    }

    private fun le16(v: Int) = String.format("%02X %02X", v and 0xFF, (v shr 8) and 0xFF)

    @Test
    fun catalogueIdsAreContiguousTo0x26() {
        assertEquals((1..0x26).toList(), SignalCatalogue.all.map { it.id })
        assertEquals(SignalType.S16, SignalCatalogue.byId(SignalIds.V12_CURRENT)!!.type)
        assertEquals(SignalType.U8, SignalCatalogue.byId(SignalIds.CELL_V_MIN_NO)!!.type)
        assertEquals(600_000L, SignalCatalogue.byId(SignalIds.ENERGY_MAX)!!.intervalMs)
    }

    @Test
    fun newRowsDecodeTheB3Examples() {
        assertEquals(33.08, rec("1A 02 00 00 00 " + le16(3308)).physical!!, 1e-9)
        assertEquals(116.0, rec("1B 02 00 00 00 " + le16(1160)).physical!!, 1e-9)
        assertEquals(-9.23, rec("1C 02 00 00 00 " + le16(-923)).physical!!, 1e-9)
        assertEquals(66.75, rec("1D 02 00 00 00 " + le16(6675)).physical!!, 1e-9)
        assertEquals(65.61, rec("1E 02 00 00 00 " + le16(6561)).physical!!, 1e-9)
        assertEquals(52.75, rec("1F 02 00 00 00 " + le16(5275)).physical!!, 1e-9)
        assertEquals(0.0, rec("20 02 00 00 00 00 00").physical!!, 1e-9)
        assertEquals(34.0, rec("21 01 00 00 00 22").physical!!, 1e-9)
        assertEquals(14.0, rec("22 01 00 00 00 0E").physical!!, 1e-9)
        assertEquals(30.0, rec("23 02 00 00 00 " + le16(300)).physical!!, 1e-9)
        assertEquals(1938.0, rec("24 02 00 00 00 " + le16(1938)).physical!!, 1e-9)
        assertEquals(16.3, rec("25 02 00 00 00 " + le16(163)).physical!!, 1e-9)
        assertEquals(411.2, rec("26 02 00 00 00 " + le16(4112)).physical!!, 1e-9)
    }

    @Test
    fun cellPagesWithAndWithoutTrailer() {
        val cells = List(108) { 3800 + it }
        val old = CellBlockCodec.buildPages(cells, 5000)
        assertEquals(7, old.size)
        assertEquals(40, old[0].size)
        assertNull(CellBlockCodec.parse(old[0])!!.attempted)
        val partial = cells.mapIndexed { i, v -> if (i < 40) v else null }
        val chunked = CellBlockCodec.buildPages(partial, 5000, attempted = 40, passComplete = false)
        assertEquals(42, chunked[0].size)
        val p = CellBlockCodec.parse(chunked[3])!!
        assertEquals(40, p.attempted)
        assertFalse(p.passComplete)
        assertEquals(108, p.cellCount)
        val a = CellBlockAssembler()
        var res: CellBlockResult = CellBlockResult.Rejected
        for (b in chunked) res = a.accept(b, 99)
        val block = (res as CellBlockResult.Complete).block
        assertEquals(40, block.attempted)
        assertFalse(block.complete)
        assertEquals(68, block.cellMv.count { it == null })
        val full = CellBlockCodec.buildPages(cells, 5000, attempted = 108, passComplete = true)
        for (b in full) res = a.accept(b, 100)
        val done = (res as CellBlockResult.Complete).block
        assertTrue(done.complete)
        assertEquals(108, done.cellMv.size)
    }

    @Test
    fun oldBlockIsCompleteWithoutTrailer() {
        val a = CellBlockAssembler()
        var res: CellBlockResult = CellBlockResult.Rejected
        for (b in CellBlockCodec.buildPages(List(96) { 3700 }, 1)) res = a.accept(b, 5)
        val blk = (res as CellBlockResult.Complete).block
        assertNull(blk.attempted)
        assertTrue(blk.complete)
    }

    @Test
    fun capabilityBit() {
        assertEquals(0x40L, VehicleProtocol.CAP_CELL_CHUNKS)
        val info = DeviceInfo(1, 0, 0, 1, 0, 0, 1, "A1B2C3D4E5F6", 1, false, 0x7FL)
        assertTrue(info.hasCellChunks)
        assertFalse(info.copy(capabilities = 0x3FL).hasCellChunks)
        assertEquals(45, VehicleProtocol.MIN_MTU)
    }

    @Test
    fun chargingRule() {
        assertTrue(ChargingModel.isCharging(-15.3, null))
        assertTrue(ChargingModel.isCharging(-15.3, 0.0))
        assertFalse(ChargingModel.isCharging(-15.3, 30.0))
        assertFalse(ChargingModel.isCharging(-0.5, 0.0))
        assertFalse(ChargingModel.isCharging(null, 0.0))
    }

    @Test
    fun cableThresholds() {
        assertEquals(CableState.PLUGGED, CableModel.state(1938.0))
        assertEquals(CableState.NOT_PLUGGED, CableModel.state(4656.0))
        assertEquals(CableState.UNKNOWN, CableModel.state(3900.0))
        assertEquals(CableState.UNKNOWN, CableModel.state(3500.0))
        assertEquals(CableState.UNKNOWN, CableModel.state(null))
    }

    @Test
    fun chargerOutput() {
        assertEquals(6.7, ChargerOutputModel.kw(16.3, 411.2)!!, 0.05)
        assertEquals(0.0, ChargerOutputModel.kw(0.0, 444.7)!!, 0.0001) // both inputs read, no output: 0.0 kW
        assertEquals(0.0, ChargerOutputModel.kw(0.4, 411.2)!!, 0.0001)
        assertNull(ChargerOutputModel.kw(null, 411.2))
        assertNotNull(ChargerOutputModel.kw(0.5, 400.0))
        assertNull(ChargerOutputModel.kw(5.0, null))
    }

    @Test
    fun timeToFull() {
        val cap = TimeToFullModel.capacityKwh(33.08, 67.2, 58.0)
        assertEquals(49.2, cap, 0.1)
        assertEquals(58.0, TimeToFullModel.capacityKwh(null, 67.2, 58.0), 0.0)
        assertEquals(150, TimeToFullModel.minutes(67.2, cap, 6.5, null, null))
        // capped at 10 A x 400 V = 4 kW
        assertEquals(240, TimeToFullModel.minutes(67.2, cap, 6.5, 10.0, 400.0))
        assertNull(TimeToFullModel.minutes(67.2, cap, 0.4, null, null))
        assertNull(TimeToFullModel.minutes(null, cap, 6.5, null, null))
        assertNull(TimeToFullModel.minutes(67.2, cap, null, null, null))
        assertEquals("~2:30" to false, TimeToFullModel.text(150))
        assertEquals("~45" to true, TimeToFullModel.text(45))
    }

    @Test
    fun powerAverageIsSixtySeconds() {
        val a = ChargePowerAverager()
        assertNull(a.mean(0))
        a.add(0, 6.0)
        a.add(30_000, 7.0)
        a.add(40_000, null)
        assertEquals(6.5, a.mean(40_000)!!, 1e-9)
        assertEquals(7.0, a.mean(70_000)!!, 1e-9)
        assertNull(a.mean(200_000))
    }

    @Test
    fun cellStatsFromTheDecodeSample() {
        val cells = MutableList<Int?>(108) { 3853 }
        cells[33] = 3844 // cell 34 (DID 1E61)
        cells[13] = 3856 // cell 14
        cells[76] = 3900 // cell 77
        cells[5] = null
        val s = CellStats.of(cells)!!
        assertEquals(34, s.minCell)
        assertEquals(77, s.maxCell)
        assertEquals(56, s.spreadMv)
        assertEquals(3853.0, s.medianMv, 0.0)
        assertEquals(107, s.readCount)
        assertEquals(listOf(77), s.outliers)
        assertEquals(HeatLevel.UNREAD, s.heat(null))
        assertEquals(HeatLevel.NEUTRAL, s.heat(3853))
        assertEquals(HeatLevel.OUTLIER, s.heat(3900))
        assertEquals(HeatLevel.BELOW_STRONG, s.heat(3844))
        assertEquals(HeatLevel.ABOVE, s.heat(3856))
        assertEquals(HeatLevel.FAR, CellStats.of(List(108) { if (it == 0) 3700 else 3853 })!!.heat(3700))
        assertNull(CellStats.of(List(108) { null }))
    }

    @Test
    fun all38SignalsSplitIntoTwoFramesAndParseBack() {
        val q = Quality.fromByte(0)
        val records = SignalCatalogue.all.map { SignalRecord(it.id, q, 0, 1) }
        val frames = VehicleFrameCodec.buildBatch(0, 1, 0, records)
        assertEquals(2, frames.size)
        val parsed = frames.map { (VehicleFrameCodec.parse(it) as FrameParseResult.Ok).frame }
        assertTrue(parsed[0].header.moreFollows)
        assertFalse(parsed[1].header.moreFollows)
        assertEquals(38, parsed.sumOf { it.records.size })
        assertTrue(frames.all { it.size <= 244 })
    }

    @Test
    fun oldFirmwareFrameWithoutNewIdsParses() {
        val records = SignalCatalogue.all.filter { it.id <= 0x19 }.map { SignalRecord(it.id, Quality.fromByte(0), 0, 1) }
        val f = (VehicleFrameCodec.parse(VehicleFrameCodec.buildBatch(0, 1, 0, records).single()) as FrameParseResult.Ok).frame
        assertEquals(25, f.records.size)
    }
}
