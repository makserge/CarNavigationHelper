package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ui.CarTabLayout
import com.smsoft.carnavigationhelper.vehicle.ui.TileLayout
import com.smsoft.carnavigationhelper.vehicle.ui.FitTab
import com.smsoft.carnavigationhelper.vehicle.ui.TileDensity
import com.smsoft.carnavigationhelper.vehicle.ui.VehicleFit
import com.smsoft.carnavigationhelper.vehicle.ui.VehicleFormat
import com.smsoft.carnavigationhelper.vehicle.ui.VehicleUiModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// Screenshot review 2026-12-10, section 3: string length limits (T1), layout arithmetic (T2), one formatter (T4), the store keeps the
// last good value (T5)
class VehicleTileRulesTest {
    private fun res(dir: String): File {
        var d: File? = File("").absoluteFile
        while (d != null) {
            for (c in listOf("app/src/main/res/$dir", "src/main/res/$dir")) File(d, c).let { if (it.isDirectory) return it }
            d = d.parentFile
        }
        error("res/$dir not found")
    }

    private fun load(dir: String): Map<String, String> {
        val map = HashMap<String, String>()
        val re = Regex("<string name=\"([^\"]+)\"[^>]*>(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
        res(dir).listFiles { f -> f.name.endsWith(".xml") }!!.forEach { f ->
            re.findAll(f.readText()).forEach { map[it.groupValues[1]] = it.groupValues[2].replace("&amp;", "&") }
        }
        return map
    }

    private val langs = mapOf("en" to load("values"), "de" to load("values-de"))

    private fun check(keys: List<String>, max: Int) {
        for ((lang, m) in langs) for (k in keys) {
            val t = m[k] ?: error("$lang: $k missing")
            assertTrue("$lang $k '$t' is ${t.length} characters, limit $max", t.length <= max)
        }
    }

    @Test
    fun narrowTileLabelsAreAtMost13Characters() =
        check(listOf("vehicle_limit", "vehicle_charger", "vehicle_socket", "vehicle_energy", "vehicle_real_soc", "vehicle_voltage"), 13)

    @Test
    fun carTabLabelsAreAtMost22Characters() =
        check(
            listOf(
                "soc_display", "soc_real", "hv_power", "charge_power", "battery_temp", "v12", "v12_soc", "speed", "outside_temp", "odometer", "range",
            ).map { "vehicle_tile_$it" },
            22,
        )

    @Test
    fun reasonTextsAreAtMost12CharactersAndRowLabelsAtMost16() {
        check(listOf("vehicle_no_reading", "vehicle_not_charging", "vehicle_cable_unclear"), 12)
        check(
            listOf(
                "vehicle_cell_soc", "vehicle_capacity_est", "vehicle_max_energy", "vehicle_charged", "vehicle_discharged",
                "vehicle_voltage", "vehicle_current", "vehicle_temperature", "vehicle_charge_pct",
            ),
            16,
        )
    }

    @Test
    fun narrowChargeTileHasAtLeast110dpInside() {
        val content = TileLayout.contentDp(910).toDouble()
        assertEquals(694.0, content, 0.0)
        val inner = TileLayout.tileInnerDp(content, listOf(1f, 1f, 1f, 2f), 0)
        assertEquals(110.0, inner, 0.01)
        // the label stands alone on its line (18 sp medium, about 8.3 dp a character): the longest label fits without ellipsis
        val longest = langs.values.flatMap { m -> listOf("vehicle_limit", "vehicle_charger", "vehicle_socket", "vehicle_energy", "vehicle_real_soc", "vehicle_voltage").map { m[it]!!.length } }.max()
        assertTrue(longest * 8.3 <= inner)
        // the reason that replaces a dash (18 sp) fits one line, too
        for (m in langs.values) assertTrue(m["vehicle_no_reading"]!!.length * 8.3 <= inner)
    }

    @Test
    fun threeColumnCarTileHasRoomForTheWidestValue() {
        val inner = TileLayout.tileInnerDp(TileLayout.contentDp(910).toDouble(), listOf(1f, 1f, 1f), 0)
        assertEquals(202.0, inner, 0.01)
        // "8.4-9.5" in 30 sp bold (about 15.5 dp a digit) plus " C" in 18 sp
        assertTrue(7 * 15.5 + 3 * 10.0 <= inner)
    }

    @Test
    fun wideCarTabHasFourRowsThatFitTheRealBoxHeightWithoutScrolling() {
        assertEquals(3, CarTabLayout.columns(true))
        assertEquals(4, CarTabLayout.rows(true))
        assertEquals(6, CarTabLayout.rows(false))
        // 1354 x 666 px at 1.4875 px per dp minus the 36 px status bar = 630 px; tile grid 4 x 86 + 3 x 8 = 368 dp
        assertEquals(368.0, CarTabLayout.wideHeightDp(), 0.0)
        assertEquals(368, VehicleFit.bodyDp(FitTab.CAR, true, TileDensity.NORMAL))
        assertTrue(VehicleFit.totalPx(FitTab.CAR, true, TileDensity.NORMAL, VehicleFit.BOX_PX_PER_DP) <= VehicleFit.BOX_USABLE_PX)
    }

    @Test
    fun formatterRoundsFromTheDecimalTextAndFloorsCounters() {
        assertEquals("15.07", VehicleFormat.round(15065 / 1000.0, 2))
        assertEquals("-5.7", VehicleFormat.round(-5.68, 1))
        assertEquals("0.0", VehicleFormat.round(-0.04, 1))
        assertEquals("0", VehicleFormat.round(5 / 100.0, 0))
        assertEquals("64321", VehicleFormat.floor(643219 / 10.0, 0))
        assertEquals("14597", VehicleFormat.floor(14597999 / 1000.0))
        assertNull(VehicleFormat.round(null, 1))
        assertNull(VehicleFormat.round(Double.NaN, 1))
    }

    // ---- T5

    private val clock = FakeClock()
    private val store = VehicleDataStore(clock)
    private var seq = 0

    private fun feed(r: SignalRecord) {
        store.onVehicleData(VehicleFrameCodec.build(VehicleFrame(FrameHeader(1, 0, seq++, 1000), listOf(r))))
    }

    private fun good(v: Double) = SignalRecord.of(SignalCatalogue.byId(SignalIds.OBC_DC_CURRENT)!!, v, QualityState.VALID, QualitySource.UDS, 0)

    private fun bad(state: QualityState) = SignalRecord(SignalIds.OBC_DC_CURRENT, Quality(state, QualitySource.UDS), 0, 0)

    private fun shown() = VehicleUiModel.displays(store.signals.value, null, clock.now).getValue(SignalIds.OBC_DC_CURRENT)

    @Test
    fun notAvailableAfterValidKeepsTheValueAsStaleWithGrowingAge() {
        feed(good(12.5))
        clock.now = 5_000
        feed(bad(QualityState.NOT_AVAILABLE))
        clock.now = 65_000
        val d = shown()
        assertEquals(Freshness.STALE, d.freshness)
        assertEquals(12.5, d.value!!, 1e-9)
        assertTrue(d.age is AgeText.Minutes)
    }

    @Test
    fun invalidThenNotAvailableThenValidRecovers() {
        feed(good(3.0))
        feed(bad(QualityState.INVALID))
        feed(bad(QualityState.NOT_AVAILABLE))
        assertEquals(3.0, shown().value!!, 1e-9)
        assertEquals(Freshness.STALE, shown().freshness)
        feed(good(4.0))
        assertEquals(Freshness.FRESH, shown().freshness)
        assertEquals(4.0, shown().value!!, 1e-9)
    }
}
