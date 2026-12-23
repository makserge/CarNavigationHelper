package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ui.TileGrid
import com.smsoft.carnavigationhelper.vehicle.ui.TileLayout
import com.smsoft.carnavigationhelper.vehicle.ui.TileSpec
import com.smsoft.carnavigationhelper.vehicle.ui.TileSpecs
import com.smsoft.carnavigationhelper.vehicle.ui.TileText
import com.smsoft.carnavigationhelper.vehicle.ui.FitTab
import com.smsoft.carnavigationhelper.vehicle.ui.TileDensity
import com.smsoft.carnavigationhelper.vehicle.ui.VehicleFit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// Card height review 2026-12-14: every tile of a grid has the same fixed height, three fixed lines, nothing wraps
class VehicleTileHeightTest {
    // ---- H1 spec sums

    @Test
    fun everySpecAddsUpToItsHeight() {
        for (s in TileSpecs.ALL) {
            assertEquals("$s", s.heightDp, 2 * s.padV + s.labelDp + s.valueDp + s.noteDp)
            assertEquals(s.heightDp, s.contentDp)
        }
    }

    @Test
    fun theLineBoxesHoldTheirTypeSizes() {
        for (s in TileSpecs.ALL + TileDensity.entries.map { TileSpecs.forGrid(TileGrid.CHARGE, true, it).withValueSp(TileSpecs.chargeHeroSp(it)) }) {
            assertTrue("value $s", s.valueSp * TileSpecs.VALUE_LINE_FACTOR <= s.valueDp)
            assertTrue("label $s", TileSpecs.LABEL_SP <= s.labelDp)
            assertTrue("note $s", TileSpecs.NOTE_SP <= s.noteDp)
            assertTrue("icon $s", TileSpecs.ICON_DP <= s.noteDp)
        }
    }

    @Test
    fun theReviewTableValues() {
        assertEquals(86, TileSpecs.CAR_WIDE.heightDp)
        assertEquals(112, TileSpecs.CHARGE_WIDE.heightDp)
        assertEquals(112, TileSpecs.HERO_WIDE.heightDp)
        assertEquals(96, TileSpecs.PHONE.heightDp)
        assertEquals(76, TileSpecs.CAR_COMPACT.heightDp)
        assertEquals(listOf(100, 92), listOf(TileSpecs.CHARGE_COMPACT, TileSpecs.CHARGE_DENSE).map { it.heightDp })
        assertEquals(listOf(100, 92), listOf(TileSpecs.HERO_COMPACT, TileSpecs.HERO_DENSE).map { it.heightDp })
    }

    // ---- H2 one height per grid

    @Test
    fun oneHeightPerGridOnTheBoxAndOnThePhone() {
        for (wide in listOf(true, false)) {
            for (g in TileGrid.entries) {
                val h = TileSpecs.forGrid(g, wide).heightDp
                assertEquals("$g wide=$wide", h, TileSpecs.forGrid(g, wide).heightDp)
            }
        }
        // Charge: the hero value type of row 1 changes no height
        for (d in TileDensity.entries) {
            val base = TileSpecs.forGrid(TileGrid.CHARGE, true, d)
            assertEquals(base.heightDp, base.withValueSp(TileSpecs.chargeHeroSp(d)).heightDp)
            assertEquals("$d", base.heightDp, TileSpecs.forGrid(TileGrid.BATTERY_HEROES, true, d).heightDp)
        }
        // the phone has one tile height for every tab
        assertEquals(setOf(TileSpecs.PHONE.heightDp), TileGrid.entries.map { TileSpecs.forGrid(it, false).heightDp }.toSet())
        // the box Charge tab and the Battery heroes share the 112 dp height
        assertEquals(TileSpecs.forGrid(TileGrid.CHARGE, true).heightDp, TileSpecs.forGrid(TileGrid.BATTERY_HEROES, true).heightDp)
    }

    // ---- H3 budget

    @Test
    fun boxTabsFitTheMeasuredUsableHeightOf630px() {
        // 666 px screen minus the 36 px status bar = 630 px = 423.5 dp (the old 424 dp was 0.5 dp too high); best case of every tab at the normal level
        assertEquals(630, VehicleFit.BOX_USABLE_PX)
        for (t in listOf(FitTab.CAR, FitTab.CHARGE, FitTab.BATTERY)) {
            assertTrue("$t", VehicleFit.totalPx(t, true, TileDensity.NORMAL, VehicleFit.BOX_PX_PER_DP) <= VehicleFit.BOX_USABLE_PX)
        }
    }

    @Test
    fun narrowestTilesStillHaveInnerRoom() {
        assertEquals(110.0, TileLayout.tileInnerDp(TileLayout.contentDp(910).toDouble(), listOf(1f, 1f, 1f, 2f), 0), 0.01)
    }

    // ---- H4 noteLine

    @Test
    fun noteLineMatrix() {
        val n = TileText::noteLine
        // no value: the reason, whatever the note and age
        assertEquals("No reading", n(false, "No reading", "12.6 A", "5 min"))
        assertEquals("", n(false, null, null, null))
        // value, fresh
        assertEquals("", n(true, null, null, null))
        assertEquals("Cell 34", n(true, null, "Cell 34", null))
        assertEquals("", n(true, "reason", null, null))
        // value, stale: age first
        assertEquals("22 min", n(true, null, null, "22 min"))
        assertEquals("22 min · Cell 34", n(true, null, "Cell 34", "22 min"))
        assertEquals("> 109 min · 12.6 A", n(true, "x", "12.6 A", "> 109 min"))
        // blank note counts as none
        assertEquals("22 min", n(true, null, "  ", "22 min"))
    }

    @Test
    fun noteLineNeverHasALineBreakAndAgeComesFirst() {
        val s = TileText.noteLine(true, null, "a\nb\r\nc", "5 min")
        assertFalse(s.contains('\n') || s.contains('\r'))
        assertTrue(s.startsWith("5 min"))
        assertFalse(TileText.noteLine(false, "No\nreading", null, null).contains('\n'))
    }

    private fun load(dir: String): Map<String, String> {
        var d: File? = File("").absoluteFile
        var res: File? = null
        while (d != null && res == null) {
            for (c in listOf("app/src/main/res/$dir", "src/main/res/$dir")) File(d, c).let { if (it.isDirectory) res = it }
            d = d.parentFile
        }
        val map = HashMap<String, String>()
        val re = Regex("<string name=\"([^\"]+)\"[^>]*>(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
        res!!.listFiles { f -> f.name.endsWith(".xml") }!!.forEach { f ->
            re.findAll(f.readText()).forEach { map[it.groupValues[1]] = it.groupValues[2].replace("&amp;", "&").replace("&gt;", ">") }
        }
        return map
    }

    @Test
    fun ageAndReasonTextsFitTheNarrowestNoteLine() {
        // 110 dp inside, minus a 16 dp icon and its gap, at 15 sp (about 7.5 dp a character, estimate)
        val room = 110.0 - 20.0
        for (dir in listOf("values", "values-de")) {
            val m = load(dir)
            val unknown = m["vehicle_age_unknown"]!!
            assertTrue("$dir '$unknown'", unknown.length * 7.5 <= room)
            for (k in listOf("vehicle_no_reading", "vehicle_not_charging", "vehicle_cable_unclear")) {
                val t = m[k]!!
                assertTrue("$dir $k '$t'", t.length * 7.5 <= room)
            }
        }
    }

    // ---- H5 valueStep

    private fun step(text: String, unit: String, inner: Double, base: Int) = TileText.valueStep(text, unit, inner, base)

    @Test
    fun valueStepFitsTheWorstCaseValuesOfEveryGrid() {
        val box3 = TileLayout.tileInnerDp(TileLayout.contentDp(910).toDouble(), listOf(1f, 1f, 1f), 0) // 202
        val narrow = TileLayout.tileInnerDp(TileLayout.contentDp(910).toDouble(), listOf(1f, 1f, 1f, 2f), 0) // 110
        val phone = 136.0
        val cases = listOf(
            Triple("100.0", "%", 28), Triple("-10.5–-9.5", "°C", 28), Triple("164321", "km", 28), Triple("15.08", "V", 28),
        )
        for ((t, u, sp) in cases) assertFalse("$t on the box Car tile", step(t, u, box3, sp).ellipsis)
        assertFalse(step("49.1", "kWh", narrow, 30).ellipsis)
        assertFalse(step("Not plugged", "", 244.0, 30).ellipsis)
        assertFalse(step("Eingesteckt", "", 244.0, 30).ellipsis)
        assertFalse(step("~10:55", "h", phone, 30).ellipsis)
        assertFalse(step("Not plugged", "", phone, 30).ellipsis)
        assertFalse(step("-10.5–-9.5", "°C", phone, 30).ellipsis)
    }

    @Test
    fun valueStepIsDecreasingAndDependsOnlyOnTextUnitWidthAndBase() {
        assertEquals(100, step("1", "V", 200.0, 30).percent)
        var last = 100
        for (w in listOf(200.0, 120.0, 100.0, 80.0)) {
            val p = step("-10.5–-9.5", "°C", w, 30).percent
            assertTrue(p <= last)
            last = p
        }
        val tiny = step("164321", "km", 20.0, 30)
        assertEquals(70, tiny.percent)
        assertTrue(tiny.ellipsis)
        // a value that fits only at 85 %
        val w85 = TileText.widthDp("49.1", "kWh", 30 * 0.85)
        val s = step("49.1", "kWh", w85 + 0.01, 30)
        assertEquals(85, s.percent)
    }

    // ---- H6 source guard

    private fun src(name: String): String {
        var d: File? = File("").absoluteFile
        while (d != null) {
            for (c in listOf("app/src/main/java/com/smsoft/carnavigationhelper/vehicle/ui/$name", "src/main/java/com/smsoft/carnavigationhelper/vehicle/ui/$name")) {
                File(d, c).let { if (it.isFile) return it.readText().replace("\r\n", "\n") }
            }
            d = d.parentFile
        }
        error("$name not found")
    }

    // The body of "private fun <name>(" / "internal fun <name>(" up to the next top-level declaration
    private fun body(text: String, name: String): String {
        val m = Regex("(?m)^(private |internal )?fun $name\\(").find(text) ?: error("fun $name not found")
        val rest = text.substring(m.range.first)
        val end = rest.indexOf("\n}\n")
        return if (end >= 0) rest.substring(0, end + 2) else rest
    }

    @Test
    fun tileCodeHasNoMinimumHeightIntrinsicSizeOrTwoLineText() {
        val tabs = src("VehicleTabs.kt")
        val screen = src("VehicleScreen.kt")
        val parts = mapOf(
            "StatTile" to body(tabs, "StatTile"),
            "ValueRow" to body(tabs, "ValueRow"),
            "TileRow" to body(tabs, "TileRow"),
            "ChargeTab" to body(tabs, "ChargeTab"),
            "SummaryHeroes" to body(tabs, "SummaryHeroes"),
            "PackCard" to body(tabs, "PackCard"),
            "V12Card" to body(tabs, "V12Card"),
            "CarTab" to body(screen, "CarTab"),
        )
        for ((n, b) in parts) {
            assertTrue("$n body too short: ${b.length}", b.length > 100)
            assertFalse("$n has heightIn(", b.contains("heightIn("))
            assertFalse("$n has IntrinsicSize", b.contains("IntrinsicSize"))
            assertFalse("$n has maxLines = 2", Regex("maxLines\\s*=\\s*2").containsMatchIn(b))
        }
        assertFalse(tabs.contains("import androidx.compose.foundation.layout.IntrinsicSize"))
        assertFalse(screen.contains("import androidx.compose.foundation.layout.IntrinsicSize"))
        // Battery cards always draw all their rows
        for (n in listOf("PackCard", "V12Card")) assertFalse("$n has a received condition", parts.getValue(n).contains(".received)"))
        // a tile has a fixed height, never a minimum
        assertTrue(parts.getValue("StatTile").contains("height(spec.heightDp.dp + LocalTileExtra.current)"))
    }
}
