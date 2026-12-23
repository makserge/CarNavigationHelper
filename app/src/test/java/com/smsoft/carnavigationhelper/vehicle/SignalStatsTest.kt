package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ui.SignalPlotMath
import com.smsoft.carnavigationhelper.vehicle.ui.SignalStatsMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SignalStatsTest {
    private fun p(t: Long, v: Double) = HistoryPoint(t, v)

    @Test
    fun windowStatsCoverOnlyThePointsInsideTheWindow() {
        val now = 3_600_000L
        val pts = listOf(p(now - 3_500_000, 100.0), p(now - 590_000, 10.0), p(now - 300_000, 20.0), p(now - 1_000, 30.0))
        val short = SignalStatsMath.window(pts, now, SignalStatsMath.WINDOW_SHORT_MS)!!
        assertEquals(3, short.count)
        assertEquals(10.0, short.min, 1e-9)
        assertEquals(30.0, short.max, 1e-9)
        assertEquals(20.0, short.avg, 1e-9)
        val long = SignalStatsMath.window(pts, now, SignalStatsMath.WINDOW_LONG_MS)!!
        assertEquals(4, long.count)
        assertEquals(100.0, long.max, 1e-9)
        assertEquals(40.0, long.avg, 1e-9)
        assertNull(SignalStatsMath.window(pts, now + 10_000_000L, SignalStatsMath.WINDOW_SHORT_MS))
        assertNull(SignalStatsMath.window(emptyList(), now, SignalStatsMath.WINDOW_SHORT_MS))
    }

    @Test
    fun aPointOnTheEdgeCountsAndOneAfterNowDoesNot() {
        val pts = listOf(p(0, 1.0), p(600_000, 2.0), p(600_001, 9.0))
        val w = SignalStatsMath.window(pts, 600_000, SignalStatsMath.WINDOW_SHORT_MS)!!
        assertEquals(2, w.count)
        assertEquals(2.0, w.max, 1e-9)
    }

    @Test
    fun historyKeepsOnePointPerSpacingAndIsBounded() {
        val h = SignalHistory(capacity = 10, minSpacingMs = 5_000)
        assertTrue(h.record(1, 0, 1.0))
        assertFalse(h.record(1, 4_999, 2.0))
        assertTrue(h.record(1, 5_000, 3.0))
        for (i in 2..100) h.record(1, i * 5_000L, i.toDouble())
        val pts = h.points(1)
        assertEquals(10, pts.size)
        assertEquals(100.0, pts.last().value, 1e-9)
        assertEquals(91.0, pts.first().value, 1e-9)
        assertTrue(pts.zipWithNext().all { (a, b) -> a.tMs < b.tMs })
        // the session aggregate is exact although the ring forgot the start: 0 -> 1.0, 5 s -> 3.0, then 2..100
        val s = h.session(1)!!
        assertEquals(101, s.count)
        assertEquals(1.0, s.min, 1e-9)
        assertEquals(100.0, s.max, 1e-9)
        assertEquals((1.0 + 3.0 + (2..100).sum()) / 101.0, s.avg, 1e-9)
        assertTrue(h.totalPoints() <= 10)
    }

    @Test
    fun memoryIsBoundedOverAllSignals() {
        val h = SignalHistory()
        for (id in 1..40) for (i in 0 until 3000) h.record(id, i * 5_000L, i.toDouble())
        assertEquals(40 * SignalHistory.DEFAULT_CAPACITY, h.totalPoints())
        // 1000 points at 5 s cover the last hour
        val pts = h.points(1)
        assertTrue(pts.last().tMs - pts.first().tMs >= SignalStatsMath.WINDOW_LONG_MS)
    }

    private fun state(id: Int, v: Double, recv: Long, st: QualityState = QualityState.VALID, mock: Boolean = false, lost: Boolean = false) =
        SignalState(id, st, if (mock) QualitySource.MOCK else QualitySource.UDS, 0, v, 0L, recv, linkLost = lost)

    @Test
    fun onlyNewValidRealValuesAreRecordedFromTheLink() {
        val h = SignalHistory(minSpacingMs = 1)
        val id = SignalIds.SOC_DISPLAY
        h.onSignals(mapOf(id to state(id, 50.0, 1000)))
        h.onSignals(mapOf(id to state(id, 50.0, 1000))) // same record again
        h.onSignals(mapOf(id to state(id, 51.0, 2000)))
        h.onSignals(mapOf(id to state(id, 52.0, 3000, st = QualityState.INVALID)))
        h.onSignals(mapOf(id to state(id, 53.0, 4000, mock = true)))
        h.onSignals(mapOf(id to state(id, 54.0, 5000, lost = true)))
        h.onSignals(mapOf(SignalIds.CHARGE_STATE to state(SignalIds.CHARGE_STATE, 2.0, 6000))) // an enum has no stats
        assertEquals(listOf(50.0, 51.0), h.points(id).map { it.value })
        assertTrue(h.points(SignalIds.CHARGE_STATE).isEmpty())
    }

    @Test
    fun theSheetModelHasCurrentWindowsSessionCountAndAge() {
        val h = SignalHistory(minSpacingMs = 1)
        val id = SignalIds.HV_POWER
        for (i in 0..9) h.record(id, i * 60_000L, i.toDouble()) // one point a minute, values 0..9
        val now = 10 * 60_000L
        val live = state(id, 9.0, 9 * 60_000L)
        val ui = SignalStatsMath.build(id, live, h, now)
        assertEquals("kW", ui.unit)
        assertEquals(9.0, ui.current!!, 1e-9)
        assertEquals(10L, ui.count)
        assertEquals(60_000L, ui.lastUpdateAgeMs)
        assertEquals(10, ui.last1h!!.count)
        assertEquals(4.5, ui.last1h!!.avg, 1e-9)
        // the 10 min window reaches back to the point exactly 10 min old
        assertEquals(10, ui.last10Min!!.count)
        assertEquals(10, ui.session!!.count)
        assertEquals(0.0, ui.session!!.min, 1e-9)
        assertEquals(10, ui.plot.size)
        assertEquals(now - 0L, ui.plot.first().tMs) // "ms before now" of the oldest point
    }

    @Test
    fun aSignalWithoutHistoryHasEmptyStatsAndNoCurrent() {
        val ui = SignalStatsMath.build(SignalIds.SPEED, null, SignalHistory(), 1000)
        assertNull(ui.current)
        assertNull(ui.last10Min)
        assertNull(ui.session)
        assertNull(ui.lastUpdateAgeMs)
        assertEquals(0L, ui.count)
        assertTrue(ui.plot.isEmpty())
    }

    @Test
    fun theStaleCurrentValueFallsBackToTheLastPointAndTheAgeKeepsGrowing() {
        val h = SignalHistory(minSpacingMs = 1)
        val id = SignalIds.OUTSIDE_TEMP
        h.record(id, 1_000, 3.5)
        val ui = SignalStatsMath.build(id, null, h, 31_000)
        assertEquals(3.5, ui.current!!, 1e-9)
        assertEquals(30_000L, ui.lastUpdateAgeMs)
    }

    @Test
    fun thePlotIsThinnedKeepingFirstAndLastAndTimeIsAgeBeforeNow() {
        val pts = (0 until 1000).map { p(it * 3_600L, it.toDouble()) } // 1 hour
        val now = 999 * 3_600L
        val plot = SignalStatsMath.plot(pts, now, SignalStatsMath.WINDOW_LONG_MS, 100)
        assertEquals(100, plot.size)
        assertEquals(0.0, plot.first().value, 1e-9)
        assertEquals(999.0, plot.last().value, 1e-9)
        assertEquals(0L, plot.last().tMs)
        assertEquals(now, plot.first().tMs)
        assertTrue(plot.zipWithNext().all { (a, b) -> a.tMs > b.tMs })
    }

    @Test
    fun plotGeometryPutsNowAtTheRightAndTheHighValueAtTheTop() {
        val plot = listOf(p(3_600_000, 10.0), p(1_800_000, 20.0), p(0, 30.0))
        val xy = SignalPlotMath.screenPoints(plot, 3_600_000, 200f, 100f)
        assertEquals(0f, xy[0].first, 1e-3f)
        assertEquals(100f, xy[1].first, 1e-3f)
        assertEquals(200f, xy[2].first, 1e-3f)
        assertTrue(xy[2].second < xy[1].second && xy[1].second < xy[0].second)
        assertTrue(xy.all { it.second in 0f..100f })
        // a flat line is drawn in the middle, no division by zero
        val flat = SignalPlotMath.screenPoints(listOf(p(10, 5.0), p(0, 5.0)), 3_600_000, 200f, 100f)
        assertEquals(50f, flat[0].second, 1e-3f)
        assertTrue(SignalPlotMath.screenPoints(emptyList(), 1, 10f, 10f).isEmpty())
    }

    @Test
    fun decimalsFollowTheCatalogueScaleButStayShort() {
        assertEquals(1, SignalStatsMath.decimals(SignalCatalogue.byId(SignalIds.HV_POWER)!!)) // 0.01 scale -> 1
        assertEquals(1, SignalStatsMath.decimals(SignalCatalogue.byId(SignalIds.SPEED)!!))
        assertEquals(2, SignalStatsMath.decimals(SignalCatalogue.byId(SignalIds.V12_CAR)!!))
        assertEquals(0, SignalStatsMath.decimals(SignalCatalogue.byId(SignalIds.RANGE_REMAINING)!!))
        assertEquals(1, SignalStatsMath.decimals(SignalCatalogue.byId(SignalIds.SOC_DISPLAY)!!))
        assertNotNull(SignalCatalogue.byId(SignalIds.SPEED))
    }
}
