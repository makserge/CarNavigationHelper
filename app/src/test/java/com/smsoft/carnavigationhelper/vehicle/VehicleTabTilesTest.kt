package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ui.DtcGroups
import com.smsoft.carnavigationhelper.vehicle.ui.VehicleTabTiles
import com.smsoft.carnavigationhelper.vehicle.ui.VehicleUiModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// The app tabs follow the adapter's web page contract (tab audit + firmware contract 2026-12-10): same tiles, same order,
// no tile for a signal the real car never answers, action-only tiles always drawn on the tab that has the action
class VehicleTabTilesTest {
    private fun disp(id: Int, v: Double) = SignalDisplay(id, v.toString(), "", Freshness.FRESH, AgeText.Unknown, false, value = v)

    @Test
    fun theCarTabIsTheTwelveTilesOfTheWebPageInOrder() {
        assertEquals(
            listOf(
                SignalIds.SOC_DISPLAY, SignalIds.SOC_BMS, SignalIds.HV_POWER, SignalIds.CHARGE_POWER, SignalIds.HV_TEMP_MIN, SignalIds.HV_TEMP_MAX,
                SignalIds.V12_CAR, SignalIds.V12_SOC_EST, SignalIds.SPEED, SignalIds.OUTSIDE_TEMP, SignalIds.ODOMETER, SignalIds.RANGE_REMAINING,
            ),
            VehicleTabTiles.CAR,
        )
        // the web page lists these 12 first, the app's Car tab reads exactly them
        assertEquals(listOf(0x01, 0x02, 0x05, 0x14, 0x06, 0x07, 0x0D, 0x0E, 0x11, 0x12, 0x10, 0x15), VehicleTabTiles.CAR)
    }

    @Test
    fun noTabReadsASignalTheRealCarNeverAnswers() {
        assertEquals(setOf(0x0B, 0x0C, 0x13, 0x18), VehicleTabTiles.NEVER_READ)
        for (list in listOf(VehicleTabTiles.CAR, VehicleTabTiles.CHARGE, VehicleTabTiles.BATTERY)) {
            for (id in VehicleTabTiles.NEVER_READ) assertFalse("id $id on a tab", id in list)
        }
        // the ids stay in the catalogue (wire, mock source)
        for (id in VehicleTabTiles.NEVER_READ) assertTrue(id in VehicleUiModel.displays(emptyMap(), null, 0L))
    }

    @Test
    fun theChargeTabValuesOfARealCapture() {
        // c2: not charging, charger read at 0.0 A x 444.7 V, cable 1952 mV (plugged), socket 30, limit 14.4 A
        val d = listOf(
            disp(SignalIds.SOC_DISPLAY, 80.0), disp(SignalIds.HV_CURRENT, 0.0), disp(SignalIds.SPEED, 0.0), disp(SignalIds.CHARGE_POWER, 0.0),
            disp(SignalIds.OBC_DC_CURRENT, 0.0), disp(SignalIds.OBC_OUT_VOLTAGE, 444.7), disp(SignalIds.CABLE_PROX, 1952.0),
            disp(SignalIds.CHG_LIMIT_A, 14.4), disp(SignalIds.SOCKET_TEMP, 30.0),
        ).associateBy { it.id }
        val c = VehicleUiModel.charge(d, null, 64.0)
        assertFalse(c.charging)
        assertEquals(0.0, c.powerKw!!, 0.0001) // a read value: the tile shows 0.0 kW and "Not charging"
        assertEquals(0.0, c.chargerKw!!, 0.0001)
        assertEquals(CableState.PLUGGED, c.cable)
        assertEquals(null, c.timeToFullMin)
    }

    @Test
    fun faultCodesAreGroupedActiveFirstAndFlagTheWarningLamp() {
        val stored = DtcRecord("AAAAAA", 0x20)
        val active = DtcRecord("BBBBBB", 0x2F)
        val lamp = DtcRecord("CCCCCC", 0x88)
        val (a, s) = DtcGroups.split(listOf(stored, active, lamp))
        assertEquals(listOf(active), a)
        assertEquals(listOf(stored, lamp), s)
        assertTrue(active.pending && active.confirmed && active.sinceClear)
        assertTrue(lamp.warning)
        assertFalse(stored.warning)
        assertNotNull(a)
    }

    @Test
    fun everyListedSignalHasAUnit() {
        // guards the lists against an id that is not in the catalogue
        val shown = VehicleUiModel.displays(emptyMap(), null, 0L)
        for (id in VehicleTabTiles.CAR + VehicleTabTiles.CHARGE + VehicleTabTiles.BATTERY) assertTrue("id $id", id in shown)
    }

    @Test
    fun theVehicleStringsAreCompleteInBothLanguagesWithoutTheRemovedKeys() {
        fun load(dir: String): Map<String, String> {
            var d: File? = File("").absoluteFile
            while (d != null) {
                val f = File(d, "app/src/main/res/$dir/strings_vehicle.xml").takeIf { it.isFile } ?: File(d, "src/main/res/$dir/strings_vehicle.xml").takeIf { it.isFile }
                if (f != null) {
                    return Regex("<string name=\"([^\"]+)\"[^>]*>(.*?)</string>", RegexOption.DOT_MATCHES_ALL).findAll(f.readText())
                        .associate { it.groupValues[1] to it.groupValues[2].replace("&amp;", "&") }
                }
                d = d.parentFile
            }
            error("strings_vehicle.xml not found")
        }
        val en = load("values")
        val de = load("values-de")
        assertEquals("keys only in en: ${en.keys - de.keys}, only in de: ${de.keys - en.keys}", en.keys, de.keys)
        val removed = listOf(
            "vehicle_tile_charge_state", "vehicle_charge_unplugged", "vehicle_charge_plugged_idle", "vehicle_charge_ac", "vehicle_charge_dc",
            "vehicle_charge_complete", "vehicle_charge_fault", "vehicle_charge_unknown",
        )
        for (k in removed) { assertFalse("en $k", k in en); assertFalse("de $k", k in de) }
        val added = listOf("vehicle_cable_unclear", "vehicle_check_hint", "vehicle_dtc_hint", "vehicle_dtc_active", "vehicle_dtc_stored", "vehicle_dtc_warning")
        for (k in added) { assertTrue("en $k", !en[k].isNullOrBlank()); assertTrue("de $k", !de[k].isNullOrBlank()) }
        val fmt = Regex("%\\d\\$[0-9]*[sd]")
        for (k in en.keys) assertEquals(k, fmt.findAll(en[k]!!).map { it.value }.sorted().toList(), fmt.findAll(de[k]!!).map { it.value }.sorted().toList())
        // labels of the contract (3.3), German tile labels short enough for the 910 dp tiles
        assertEquals("Charge", en["vehicle_soc"]); assertEquals("Ladestand", de["vehicle_soc"])
        assertEquals("Battery limit", en["vehicle_limit"]); assertEquals("Batterielimit", de["vehicle_limit"])
        assertEquals("Battery temp.", en["vehicle_battery"]); assertEquals("Batterietemp.", de["vehicle_battery"])
        assertEquals("Charge (real)", en["vehicle_real_soc"])
        assertEquals("Cell charge", en["vehicle_cell_soc"]); assertEquals("Zellladung", de["vehicle_cell_soc"])
        assertEquals("Not checked yet. Press Check.", en["vehicle_check_hint"])
        assertEquals("Choose a control unit", en["vehicle_dtc_hint"])
        for (k in listOf("vehicle_soc", "vehicle_limit", "vehicle_battery", "vehicle_real_soc", "vehicle_cell_soc", "vehicle_charger", "vehicle_socket")) {
            assertTrue("de $k: ${de[k]}", de[k]!!.length <= 14)
        }
    }
}
