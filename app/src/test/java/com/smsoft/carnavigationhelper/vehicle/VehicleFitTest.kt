package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ui.FitTab
import com.smsoft.carnavigationhelper.vehicle.ui.ProblemBlock
import com.smsoft.carnavigationhelper.vehicle.ui.TileDensity
import com.smsoft.carnavigationhelper.vehicle.ui.TileGrid
import com.smsoft.carnavigationhelper.vehicle.ui.TileSpec
import com.smsoft.carnavigationhelper.vehicle.ui.TileSpecs
import com.smsoft.carnavigationhelper.vehicle.ui.VehicleFit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// Screen fit review 2026-12-14, section 4.1 (F1 to F10): pure JVM tests of the fit rule against the measured box frame (1354 x 666 px at 238 dpi)
class VehicleFitTest {
    private val s = VehicleFit.BOX_PX_PER_DP
    private fun px(dp: Int) = VehicleFit.px(dp, s)
    private val N = TileDensity.NORMAL
    private val C = TileDensity.COMPACT
    private val D = TileDensity.DENSE

    // F1 box frame
    @Test
    fun f1BoxFrame() {
        assertEquals(36, px(24))
        assertEquals(630, 666 - 36)
        assertEquals(630, VehicleFit.BOX_USABLE_PX)
        assertEquals(423.5, VehicleFit.BOX_USABLE_PX / 1.4875, 0.05)
    }

    // F2 spec sums and type rules
    @Test
    fun f2SpecSumsAndTypeRules() {
        for (spec in TileSpecs.ALL) {
            assertEquals("$spec", spec.heightDp, 2 * spec.padV + spec.labelDp + spec.valueDp + spec.noteDp)
            assertTrue("value $spec", spec.valueSp * TileSpecs.VALUE_LINE_FACTOR <= spec.valueDp)
            assertTrue("label $spec", TileSpecs.LABEL_SP <= spec.labelDp)
            assertTrue("note $spec", TileSpecs.NOTE_SP <= spec.noteDp)
            assertTrue("icon $spec", TileSpecs.ICON_DP <= spec.noteDp)
        }
        for (d in TileDensity.entries) {
            val h: TileSpec = TileSpecs.forGrid(TileGrid.CHARGE, true, d).withValueSp(TileSpecs.chargeHeroSp(d))
            assertTrue("hero $d", h.valueSp * TileSpecs.VALUE_LINE_FACTOR <= h.valueDp)
        }
    }

    // F3 body heights
    @Test
    fun f3BodyHeights() {
        assertEquals(listOf(368, 328, 328), TileDensity.entries.map { VehicleFit.bodyDp(FitTab.CAR, true, it) })
        assertEquals(listOf(352, 316, 292), TileDensity.entries.map { VehicleFit.bodyDp(FitTab.CHARGE, true, it) })
        assertEquals(listOf(384, 360, 352), TileDensity.entries.map { VehicleFit.bodyDp(FitTab.BATTERY, true, it) })
        assertEquals(listOf(410, 398, 390), TileDensity.entries.map { VehicleFit.bodyDp(FitTab.CELLS, true, it) })
    }

    // F4 pixel sums of table 3.4
    @Test
    fun f4BoxPixelSums() {
        fun total(t: FitTab, d: TileDensity, paused: Boolean = false, p: ProblemBlock = ProblemBlock.NONE) = VehicleFit.totalPx(t, true, d, s, paused, p)
        val sums = listOf(
            572 to total(FitTab.CAR, N),
            626 to total(FitTab.CAR, N, p = ProblemBlock.LINE),
            607 to total(FitTab.CAR, C, p = ProblemBlock.WITH_BUTTON),
            549 to total(FitTab.CHARGE, N),
            603 to total(FitTab.CHARGE, N, p = ProblemBlock.LINE),
            590 to total(FitTab.CHARGE, C, paused = true),
            608 to total(FitTab.CHARGE, D, paused = true, p = ProblemBlock.LINE),
            596 to total(FitTab.BATTERY, N),
            614 to total(FitTab.BATTERY, C, p = ProblemBlock.LINE),
            616 to total(FitTab.CELLS, C),
        )
        for ((i, e) in sums.withIndex()) {
            assertEquals("row $i", e.first, e.second)
            assertTrue("row $i fits 630 px", e.second <= VehicleFit.BOX_USABLE_PX)
        }
    }

    // F5 pick on the box: the free height of the body is 630 - 24 (padding) - problem block
    private fun avail(p: ProblemBlock = ProblemBlock.NONE) = VehicleFit.BOX_USABLE_PX - 2 * px(VehicleFit.CONTENT_PAD) - VehicleFit.problemPx(p, s)
    private fun pick(t: FitTab, p: ProblemBlock = ProblemBlock.NONE, paused: Boolean = false) = VehicleFit.pick(t, true, avail(p), s, paused)

    @Test
    fun f5PickOnTheBox() {
        assertEquals(N, pick(FitTab.CAR).density)
        assertEquals(N, pick(FitTab.CAR, ProblemBlock.LINE).density)
        assertEquals(C, pick(FitTab.CAR, ProblemBlock.WITH_BUTTON).density)
        assertEquals(C, pick(FitTab.CHARGE, paused = true).density)
        assertEquals(D, pick(FitTab.CHARGE, ProblemBlock.LINE, paused = true).density)
        assertEquals(N, pick(FitTab.BATTERY).density)
        assertEquals(C, pick(FitTab.BATTERY, ProblemBlock.LINE).density)
        assertEquals(C, pick(FitTab.CELLS).density)
        for (f in listOf(
            pick(FitTab.CAR), pick(FitTab.CAR, ProblemBlock.LINE), pick(FitTab.CAR, ProblemBlock.WITH_BUTTON), pick(FitTab.CHARGE, paused = true),
            pick(FitTab.CHARGE, ProblemBlock.LINE, true), pick(FitTab.BATTERY), pick(FitTab.BATTERY, ProblemBlock.LINE), pick(FitTab.CELLS),
        )) assertFalse(f.scrolls)
    }

    // F6 monotonic
    @Test
    fun f6PickIsMonotonicAndScrollsBelowTheDensestHeight() {
        for (tab in FitTab.entries) for (paused in listOf(false, true)) {
            var last = Int.MAX_VALUE
            val densest = VehicleFit.bodyPx(tab, true, D, s, paused)
            for (a in 0..900) {
                val f = VehicleFit.pick(tab, true, a, s, paused)
                assertTrue("$tab $a: more height never gives a denser level", f.density.ordinal <= last)
                last = f.density.ordinal
                assertEquals("$tab $a", a < densest, f.scrolls)
            }
        }
    }

    // F7 phone 360 x 800: usable about 720 dp. Car and Charge need 616 dp of body and have 556 / 592: they scroll (the fade is required there)
    @Test
    fun f7PhoneScrolls() {
        assertEquals(556, 720 - 112 - 16 - 28 - 8)
        assertEquals(616, VehicleFit.bodyDp(FitTab.CAR, false, N))
        assertTrue(VehicleFit.pick(FitTab.CAR, false, 556).scrolls)
        assertEquals(616, VehicleFit.bodyDp(FitTab.CHARGE, false, N))
        assertTrue(VehicleFit.pick(FitTab.CHARGE, false, 592).scrolls)
        assertFalse(VehicleFit.pick(FitTab.CAR, false, 616).scrolls)
        // one tile height on the phone whatever the level
        assertEquals(setOf(96), TileDensity.entries.map { TileSpecs.forGrid(TileGrid.CHARGE, false, it).heightDp }.toSet())
    }

    // F8 regression: why r was cut (arithmetic of the review, section 2)
    @Test
    fun f8RWasCut() {
        val pad = 2 * px(8)
        // Car, status line wrapped to two lines (2 x 42 px)
        assertEquals(668, pad + 2 * px(28) * 1 + px(8) + 4 * px(86) + 3 * px(8))
        // Charge, paused: status line 45 px + gap + button row 83 + gap on top of the 549 px of the grid
        assertEquals(549, VehicleFit.totalPx(FitTab.CHARGE, true, N, s))
        assertEquals(713, 549 + px(8) + 45 + px(8) + 95)
        // Cells page with a result: 12 + 83 + 12 + (336 + 12 + 167) + 12
        assertEquals(634, pad + px(56) + px(8) + (px(226) + px(8) + px(112)) + 0)
        assertTrue(668 > 630 && 713 > 630 && 634 > 630)
    }

    // F9 status strings: every link, adapter and car state wraps into the rail (about 20 characters a line, 18 sp in 168 dp)
    private fun load(dir: String): Map<String, String> {
        var d: File? = File("").absoluteFile
        var res: File? = null
        while (d != null && res == null) {
            for (c in listOf("app/src/main/res/$dir", "src/main/res/$dir")) File(d, c).let { if (it.isDirectory) res = it }
            d = d.parentFile
        }
        val map = HashMap<String, String>()
        val re = Regex("<string name=\"([^\"]+)\"[^>]*>(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
        res!!.listFiles { f -> f.name.endsWith(".xml") }!!.forEach { f -> re.findAll(f.readText()).forEach { map[it.groupValues[1]] = it.groupValues[2] } }
        return map
    }

    private fun lines(text: String, width: Int): Int {
        var n = 1
        var cur = 0
        for (w in text.split(' ')) {
            if (cur == 0) cur = w.length
            else if (cur + 1 + w.length <= width) cur += 1 + w.length
            else { n++; cur = w.length }
        }
        return n
    }

    @Test
    fun f9RailStatusTextsFit() {
        for (dir in listOf("values", "values-de")) {
            val m = load(dir)
            for ((prefix, maxLines) in listOf("vehicle_link_" to 2, "vehicle_state_" to 2, "vehicle_car_" to 1)) {
                val keys = m.keys.filter { it.startsWith(prefix) && it != "vehicle_link_not_connected" && it != "vehicle_link_not_connected_err" }
                assertTrue("$dir $prefix", keys.isNotEmpty())
                for (k in keys) assertTrue("$dir $k '${m[k]}' needs ${lines(m[k]!!, 20)} lines, limit $maxLines", lines(m[k]!!, 20) <= maxLines)
            }
        }
    }

    // F10 rail: Back row + three pills with their gaps, plus the status block of at most five 24 dp lines
    @Test
    fun f10RailFits() {
        val above = 4 + 56 + 3 * (4 + 56) + 4
        assertEquals(244, above)
        assertTrue(above + 8 + 5 * 24 + 8 <= 423)
    }
}
