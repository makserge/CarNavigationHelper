package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ui.VehicleUiModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Quality and age handling: a stale signal is never shown as fresh (INV-12), invalid ones never as numbers
class VehicleDataStoreTest {
    private val clock = FakeClock()
    private val store = VehicleDataStore(clock)

    private fun def(id: Int) = SignalCatalogue.byId(id)!!

    private fun record(
        id: Int,
        value: Double?,
        state: QualityState = QualityState.VALID,
        ageMs: Long? = 0,
        source: QualitySource = QualitySource.UDS,
    ) = SignalRecord.of(def(id), value, state, source, ageMs)

    private var seq = 0

    private fun feed(vararg records: SignalRecord, flags: Int = 0, seqOverride: Int? = null): FrameParseResult {
        val bytes = VehicleFrameCodec.build(
            VehicleFrame(FrameHeader(1, flags, seqOverride ?: seq++, 1000), records.toList()),
        )
        return store.onVehicleData(bytes)
    }

    private fun freshness(id: Int, profile: PollProfile? = PollProfile.DASHBOARD) =
        store.signals.value.getValue(id).freshness(clock.now, profile)

    @Test
    fun freshValueTurnsStaleAfterThreeIntervalsButNotBeforeTwoBatchPeriods() {
        // SPEED has a 10 s interval (the slowest real read cadence): stale after 3 x 10 s = 30 s
        feed(record(SignalIds.SPEED, 50.0))
        clock.now = 1501
        assertEquals(Freshness.FRESH, freshness(SignalIds.SPEED))
        clock.now = 30_000
        assertEquals(Freshness.FRESH, freshness(SignalIds.SPEED))
        clock.now = 30_001
        assertEquals(Freshness.STALE, freshness(SignalIds.SPEED))
        // the value itself is still known, it is only no longer live
        assertEquals(50.0, store.signals.value.getValue(SignalIds.SPEED).physical!!, 1e-9)
    }

    @Test
    fun aShortIntervalStillWaitsForTheBatchFloor() {
        // V12_ADAPTER has a 1 s interval, 3 x = 3 s, but the adapter is asked for a batch every 2 s: the floor BATCH_STALE_FLOOR_MS (12 s) applies
        feed(record(SignalIds.V12_ADAPTER, 12.4))
        clock.now = 3_001
        assertEquals(Freshness.FRESH, freshness(SignalIds.V12_ADAPTER))
        clock.now = BATCH_STALE_FLOOR_MS
        assertEquals(Freshness.FRESH, freshness(SignalIds.V12_ADAPTER))
        clock.now = BATCH_STALE_FLOOR_MS + 1
        assertEquals(Freshness.STALE, freshness(SignalIds.V12_ADAPTER))
    }

    @Test
    fun ageOnTheWirePlusTimeSinceReceiveCounts() {
        // SOC interval 10 s -> limit 30 s. 12 s old when it arrived: fresh for 18 more seconds only
        feed(record(SignalIds.SOC_DISPLAY, 80.0, ageMs = 12_000))
        assertEquals(Freshness.FRESH, freshness(SignalIds.SOC_DISPLAY))
        clock.now = 18_000
        assertEquals(Freshness.FRESH, freshness(SignalIds.SOC_DISPLAY))
        clock.now = 18_001
        assertEquals(Freshness.STALE, freshness(SignalIds.SOC_DISPLAY))
        assertEquals(30_001L, store.signals.value.getValue(SignalIds.SOC_DISPLAY).ageMs(clock.now))
    }

    @Test
    fun valueAlreadyTooOldOnArrivalIsStaleAtOnce() {
        feed(record(SignalIds.SPEED, 50.0, ageMs = 30_200))   // 3 x the 10 s interval = 30 s; the wire age is in 100 ms units
        assertEquals(Freshness.STALE, freshness(SignalIds.SPEED))
    }

    @Test
    fun unknownAgeIsNeverFresh() {
        feed(record(SignalIds.SOC_DISPLAY, 80.0, ageMs = null))
        val s = store.signals.value.getValue(SignalIds.SOC_DISPLAY)
        assertNull(s.ageMs(clock.now))
        assertEquals(Freshness.STALE, freshness(SignalIds.SOC_DISPLAY))
        assertEquals(AgeText.Unknown, AgeText.of(s.ageMs(clock.now)))
    }

    @Test
    fun adapterMarkedStaleIsStaleEvenWhenYoung() {
        feed(record(SignalIds.SOC_DISPLAY, 80.0, state = QualityState.STALE, ageMs = 100))
        assertEquals(Freshness.STALE, freshness(SignalIds.SOC_DISPLAY))
    }

    @Test
    fun invalidAndNotAvailableAreNeverNumbers() {
        feed(
            SignalRecord(SignalIds.SOC_DISPLAY, Quality(QualityState.INVALID, QualitySource.UDS), 0, 1234),
            record(SignalIds.SPEED, null),
        )
        assertEquals(Freshness.NO_READING, freshness(SignalIds.SOC_DISPLAY))
        assertEquals(Freshness.UNAVAILABLE, freshness(SignalIds.SPEED))
        val shown = VehicleUiModel.displays(store.signals.value, null, clock.now)
        assertNull(shown.getValue(SignalIds.SOC_DISPLAY).text)
        assertNull(shown.getValue(SignalIds.SPEED).text)
        // a signal that never arrived
        assertNull(shown.getValue(SignalIds.ODOMETER).text)
        assertEquals(Freshness.UNAVAILABLE, shown.getValue(SignalIds.ODOMETER).freshness)
    }

    @Test
    fun invalidAfterValidReplacesTheNumber() {
        feed(record(SignalIds.SOC_DISPLAY, 80.0))
        feed(SignalRecord(SignalIds.SOC_DISPLAY, Quality(QualityState.INVALID, QualitySource.UDS), 0, 0xFFF))
        // the last known value stays, as stale, and its age keeps growing
        val d = VehicleUiModel.displays(store.signals.value, null, clock.now).getValue(SignalIds.SOC_DISPLAY)
        assertEquals(Freshness.STALE, d.freshness)
        assertEquals(80.0, d.value!!, 0.0)
    }

    @Test
    fun invalidWithoutEarlierValueIsNoReading() {
        feed(SignalRecord(SignalIds.SOC_DISPLAY, Quality(QualityState.INVALID, QualitySource.UDS), 0, 0xFFF))
        val d = VehicleUiModel.displays(store.signals.value, null, clock.now).getValue(SignalIds.SOC_DISPLAY)
        assertEquals(Freshness.NO_READING, d.freshness)
        assertNull(d.text)
    }

    @Test
    fun noUserVisibleStateOrStringSaysInvalid() {
        val bad = Regex("invalid|ungültig|ungueltig|unplausibel|implausible", RegexOption.IGNORE_CASE)
        for (q in QualityState.values()) for (first in listOf(true, false)) {
            val st = VehicleDataStore(clock)
            if (first) st.onVehicleData(VehicleFrameCodec.build(VehicleFrame(FrameHeader(1, 0, 0, 1000), listOf(record(SignalIds.SOC_DISPLAY, 80.0)))))
            st.onVehicleData(VehicleFrameCodec.build(VehicleFrame(FrameHeader(1, 0, 1, 1000), listOf(SignalRecord(SignalIds.SOC_DISPLAY, Quality(q, QualitySource.UDS), 0, 0xFFF)))))
            for (d in VehicleUiModel.displays(st.signals.value, null, clock.now).values) {
                assertFalse(d.toString(), d.text?.contains(bad) == true)
                assertFalse(d.freshness.name, bad.containsMatchIn(d.freshness.name.replace("_", " ")))
            }
        }
        val root = java.io.File("src/main")
        val files = root.walkTopDown().filter { it.isFile && (it.invariantSeparatorsPath.contains("/res/values") && it.extension == "xml") }
        val xmlString = Regex("<string name=\"[^\"]*\"[^>]*>([^<]*)</string>")
        for (f in files) for (m in xmlString.findAll(f.readText())) assertFalse(f.name + ": " + m.groupValues[1], bad.containsMatchIn(m.groupValues[1]))
        for (ftb in 0..0xFF) for (de in listOf(true, false)) {
            val d = DtcDescriber.describe(1, "C07300".dropLast(2) + "%02X".format(ftb), de)
            val t = "${d.failureType} ${d.known}"
            assertFalse(t, bad.containsMatchIn(t))
        }
    }

    @Test
    fun linkLossMakesEverythingStaleAtOnce() {
        feed(record(SignalIds.ODOMETER, 1234.5), record(SignalIds.SPEED, 10.0))
        assertEquals(Freshness.FRESH, freshness(SignalIds.ODOMETER))
        store.markLinkLost()
        // 0 ms later and an interval of 60 s: still stale, nothing is known about the car any more
        assertEquals(Freshness.STALE, freshness(SignalIds.ODOMETER))
        assertEquals(Freshness.STALE, freshness(SignalIds.SPEED))
        // a new frame makes it live again
        feed(record(SignalIds.ODOMETER, 1235.0))
        assertEquals(Freshness.FRESH, freshness(SignalIds.ODOMETER))
        assertEquals(Freshness.STALE, freshness(SignalIds.SPEED))
    }

    @Test
    fun everyProfileUsesTheSameLimit() {
        feed(record(SignalIds.SOC_DISPLAY, 50.0)) // one interval for all profiles (10 s -> limit 30 s); there is no charging variant any more
        clock.now = 20_000
        assertEquals(Freshness.FRESH, freshness(SignalIds.SOC_DISPLAY, PollProfile.DRIVING))
        assertEquals(Freshness.FRESH, freshness(SignalIds.SOC_DISPLAY, PollProfile.CHARGING))
        clock.now = 30_001
        assertEquals(Freshness.STALE, freshness(SignalIds.SOC_DISPLAY, PollProfile.DRIVING))
        assertEquals(Freshness.STALE, freshness(SignalIds.SOC_DISPLAY, PollProfile.CHARGING))
    }

    @Test
    fun ageTextPicksTheUnit() {
        assertEquals(AgeText.Seconds(12), AgeText.of(12_400))
        assertEquals(AgeText.Seconds(59), AgeText.of(59_999))
        assertEquals(AgeText.Minutes(1), AgeText.of(60_000))
        assertEquals(AgeText.Minutes(59), AgeText.of(3_599_999))
        assertEquals(AgeText.Hours(2), AgeText.of(7_200_000))
    }

    @Test
    fun displayFormatsTheUnitsAndDecimals() {
        feed(
            record(SignalIds.SOC_DISPLAY, 81.4),
            record(SignalIds.HV_POWER, -120.0),
            record(SignalIds.CELL_V_MIN, 3815.0),
            record(SignalIds.V12_CAR, 12.45),
            record(SignalIds.OUTSIDE_TEMP, -5.5),
        )
        val d = VehicleUiModel.displays(store.signals.value, null, clock.now)
        assertEquals("81.4", d.getValue(SignalIds.SOC_DISPLAY).text)
        assertEquals("%", d.getValue(SignalIds.SOC_DISPLAY).unit)
        assertEquals("-120.00", d.getValue(SignalIds.HV_POWER).text)
        assertEquals("3815", d.getValue(SignalIds.CELL_V_MIN).text)
        assertEquals("12.450", d.getValue(SignalIds.V12_CAR).text)
        assertEquals("-5.5", d.getValue(SignalIds.OUTSIDE_TEMP).text)
    }

    @Test
    fun staleDisplayKeepsTheNumberButIsMarkedStaleWithAge() {
        feed(record(SignalIds.SPEED, 50.0))
        clock.now = 40_000
        val shown = VehicleUiModel.displays(store.signals.value, null, clock.now).getValue(SignalIds.SPEED)
        assertEquals(Freshness.STALE, shown.freshness)
        assertEquals("50.00", shown.text)
        assertEquals(AgeText.Seconds(40), shown.age)
    }

    // ---- sequence, rejected frames, mock marking ----

    @Test
    fun sequenceGapsCountLostFramesAcrossWrap() {
        feed(record(SignalIds.SPEED, 1.0), seqOverride = 0xFFFE)
        feed(record(SignalIds.SPEED, 1.0), seqOverride = 0xFFFF)
        assertEquals(0L, store.lostFrames)
        feed(record(SignalIds.SPEED, 1.0), seqOverride = 2) // 0 and 1 are missing
        assertEquals(2L, store.lostFrames)
        // a repeat or an older frame is not a loss
        feed(record(SignalIds.SPEED, 1.0), seqOverride = 2)
        feed(record(SignalIds.SPEED, 1.0), seqOverride = 1)
        assertEquals(2L, store.lostFrames)
    }

    @Test
    fun rejectedFramesChangeNothingAndAreCounted() {
        feed(record(SignalIds.SPEED, 50.0))
        val before = store.signals.value
        assertTrue(store.onVehicleData(byteArrayOf(1, 0, 0)) is FrameParseResult.Rejected)
        assertTrue(store.onVehicleData(hexToBytes("02 00 00 00 00 00 00 00")) is FrameParseResult.Rejected)
        assertEquals(before, store.signals.value)
        assertEquals(2L, store.rejectedFrames)
    }

    @Test
    fun mockIsRememberedFromFrameRecordStatusAndDeviceInfo() {
        assertFalse(store.mockSeen.value)
        feed(record(SignalIds.SPEED, 1.0))
        assertFalse(store.mockSeen.value)
        feed(record(SignalIds.SPEED, 1.0), flags = FrameHeader.FLAG_MOCK)
        assertTrue(store.mockSeen.value)
        store.reset()
        assertFalse(store.mockSeen.value)
        feed(record(SignalIds.SPEED, 1.0, source = QualitySource.MOCK))
        assertTrue(store.mockSeen.value)
        store.reset()
        store.onStatus(hexToBytes("01 01 01 10 00 00 00 00 00 00 00 00 00 00 00 00"))
        assertTrue(store.mockSeen.value)
        store.reset()
        store.onDeviceInfo(hexToBytes("01 01 01  00 01 02  07 00  01 02 03 04 05 06  02  01  0F 00 00 00"))
        assertTrue(store.mockSeen.value)
        assertTrue(store.signals.value.isEmpty())
    }

    @Test
    fun cellBlockStateFollowsRequestPagesAndLinkLoss() {
        assertEquals(CellBlockState.Idle, store.cellBlock.value)
        store.beginCellRequest()
        assertEquals(CellBlockState.Loading(0, 0), store.cellBlock.value)
        val pages = CellBlockCodec.buildPages(List(96) { 3700 + it }, 100)
        store.onCellBlock(pages[0])
        assertEquals(CellBlockState.Loading(1, 6), store.cellBlock.value)
        store.markLinkLost()
        assertEquals(CellBlockState.Failed, store.cellBlock.value)
        store.beginCellRequest()
        pages.forEach { store.onCellBlock(it) }
        val ready = store.cellBlock.value as CellBlockState.Ready
        assertEquals(96, ready.block.cellMv.size)
    }


    @Test
    fun partialChunkThenCompleteBlockReachTheState() {
        val cells = List(108) { 3800 + it }
        val part = cells.mapIndexed { i, v -> if (i < 20) v else null }
        store.beginCellRequest()
        CellBlockCodec.buildPages(part, 100, attempted = 20, passComplete = false).forEach { store.onCellBlock(it) }
        val first = (store.cellBlock.value as CellBlockState.Ready).block
        assertEquals(108, first.cellMv.size)
        assertEquals(88, first.cellMv.count { it == null })
        assertEquals(20, first.attempted)
        assertEquals(false, first.complete)
        store.beginCellRequest()
        CellBlockCodec.buildPages(cells, 100, attempted = 108, passComplete = true).forEach { store.onCellBlock(it) }
        val done = (store.cellBlock.value as CellBlockState.Ready).block
        assertEquals(108, done.attempted)
        assertEquals(true, done.complete)
        assertEquals(cells, done.cellMv)
    }

    @Test
    fun oldFirmwareBlockWithoutTrailerIsCompleteAndNewIdsAreSkippedByLength() {
        store.beginCellRequest()
        CellBlockCodec.buildPages(List(96) { 3700 }, 5).forEach { store.onCellBlock(it) }
        val b = (store.cellBlock.value as CellBlockState.Ready).block
        assertEquals(null, b.attempted)
        assertEquals(true, b.complete)
        assertEquals(null, store.signals.value[SignalIds.ENERGY_NOW])
    }
    @Test
    fun adapterChoiceIsAlwaysTheRealAdapter() {
        assertEquals(AdapterChoice.REAL, AdapterChoice.fromStored(null))
        assertEquals(AdapterChoice.REAL, AdapterChoice.fromStored("garbage"))
        assertEquals(AdapterChoice.REAL, AdapterChoice.fromStored("real"))
        assertEquals(AdapterChoice.REAL, AdapterChoice.fromStored(AdapterChoice.MOCK.stored))
    }
}

// 2026-12-10m: a cell request the user stopped is no failure and keeps what was read
class VehicleDataStoreAbortTest {
    private val store = VehicleDataStore(FakeClock())

    private fun feed(attempted: Int, complete: Boolean) {
        val cells = List(108) { if (it < attempted) 3850 else null }
        for (p in CellBlockCodec.buildPages(cells, 3, attempted = attempted, passComplete = complete)) store.onCellBlock(p)
    }

    @Test
    fun abortWhileLoadingFallsBackToTheLastBlockReceived() {
        feed(20, false)
        store.beginCellRequest()
        assertTrue(store.cellBlock.value is CellBlockState.Loading)
        store.abortCellRequest()
        val s = store.cellBlock.value
        assertTrue(s is CellBlockState.Ready)
        assertEquals(20, (s as CellBlockState.Ready).block.cellMv.count { it != null })
    }

    @Test
    fun abortWithNothingReadIsIdleAndNeverFailed() {
        store.beginCellRequest()
        store.abortCellRequest()
        assertEquals(CellBlockState.Idle, store.cellBlock.value)
    }

    @Test
    fun abortDropsAHalfReceivedBlockAndIsNoOpOtherwise() {
        feed(20, false)
        store.beginCellRequest()
        val pages = CellBlockCodec.buildPages(List(108) { 3900 }, 4, attempted = 108, passComplete = true)
        store.onCellBlock(pages[0])
        store.abortCellRequest()
        assertEquals(20, (store.cellBlock.value as CellBlockState.Ready).block.cellMv.count { it != null })
        val before = store.cellBlock.value
        store.abortCellRequest()
        assertTrue(before === store.cellBlock.value)
        store.failCellRequest()
        store.abortCellRequest()
        assertEquals(CellBlockState.Failed, store.cellBlock.value)
    }
}
