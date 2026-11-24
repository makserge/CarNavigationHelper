package com.smsoft.carnavigationhelper.nav.ev

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BatterySettingTest {
    @Test
    fun defaultIs58WithTheIdPure58Curve() {
        val s = BatterySetting()
        assertEquals(58.0, s.usableKwh, 0.0)
        assertSame(ChargeCurve.ID3_58_120, s.profile().curve)
        assertEquals(58.0, BatteryCapacity.DEFAULT_KWH, 0.0)
    }

    @Test
    fun preset77UsesThe77Profile() {
        val s = BatterySetting(EvVehicleChoice.ID3_77)
        assertEquals(77.0, s.usableKwh, 0.0)
        assertSame(ChargeCurve.ID3_77_135, s.profile().curve)
    }

    @Test
    fun customCapacityScalesTheProfileAndKeepsTheCurve() {
        val s = BatterySetting(EvVehicleChoice.ID3_77, customKwh = 72.5)
        assertEquals(72.5, s.usableKwh, 0.0)
        assertEquals(72.5, s.profile().usableKwh, 0.0)
        assertSame(ChargeCurve.ID3_77_135, s.profile().curve)
        assertEquals(VehicleProfile.id3Pro77().kerbKg, s.profile().kerbKg, 0.0)
    }

    @Test
    fun invalidCustomCapacityFallsBackToThePreset() {
        assertEquals(58.0, BatterySetting(EvVehicleChoice.ID3_58, customKwh = 0.0).usableKwh, 0.0)
        assertEquals(77.0, BatterySetting(EvVehicleChoice.ID3_77, customKwh = Double.NaN).usableKwh, 0.0)
    }

    @Test
    fun validationRangeIs1To999WholeDigitsOnly() {
        assertTrue(BatteryCapacity.isValid(1.0))
        assertTrue(BatteryCapacity.isValid(999.0))
        assertFalse(BatteryCapacity.isValid(0.9))
        assertFalse(BatteryCapacity.isValid(1000.0))
        assertFalse(BatteryCapacity.isValid(null))
        assertFalse(BatteryCapacity.isValid(Double.POSITIVE_INFINITY))
        assertEquals(58.0, BatteryCapacity.parse("58")!!, 0.0)
        assertEquals(1.0, BatteryCapacity.parse(" 1 ")!!, 0.0)
        assertEquals(999.0, BatteryCapacity.parse("999")!!, 0.0)
        assertNull(BatteryCapacity.parse("0"))
        assertNull(BatteryCapacity.parse("000"))
        assertNull(BatteryCapacity.parse("1000"))
        assertNull(BatteryCapacity.parse("62,5"))
        assertNull(BatteryCapacity.parse("6.5"))
        assertNull(BatteryCapacity.parse("-5"))
        assertNull(BatteryCapacity.parse("abc"))
        assertNull(BatteryCapacity.parse(""))
    }

    @Test
    fun typedTextIsReducedToThreeDigits() {
        assertEquals("123", BatteryCapacity.filterDigits("1a2-3.4"))
        assertEquals("", BatteryCapacity.filterDigits("kWh"))
        assertEquals("999", BatteryCapacity.filterDigits("99999"))
    }

    @Test
    fun displayRoundsOldDecimalValues() {
        assertEquals("73", BatteryCapacity.displayText(72.5))
        assertEquals("58", BatteryCapacity.displayText(58.0))
        assertEquals("", BatteryCapacity.displayText(null))
        assertEquals("", BatteryCapacity.displayText(5000.0))
    }

    @Test
    fun presetsAreNetAndGrossOfTheId3() {
        assertEquals(listOf(45 to 48, 58 to 62, 77 to 82), BatteryPresets.ALL.map { it.netKwh to it.grossKwh })
        for (p in BatteryPresets.ALL) assertEquals(p.netKwh.toDouble(), BatterySetting(p.choice).usableKwh, 0.0)
        assertEquals(58, BatteryPresets.of(EvVehicleChoice.ID3_58).netKwh)
    }

    @Test
    fun oldIdPro58SelectionStaysThe58Preset() {
        // "id3_58" was the stored value of the removed "ID.3 Pro" row: it is now the 58 (62) preset
        assertEquals(EvVehicleChoice.ID3_58, EvVehicleChoice.fromStored("id3_58"))
        assertEquals(58.0, BatterySetting(EvVehicleChoice.fromStored("id3_58")).usableKwh, 0.0)
        // unknown values fall back to 58 (62)
        assertEquals(EvVehicleChoice.ID3_58, EvVehicleChoice.fromStored("something"))
        assertEquals(EvVehicleChoice.ID3_45, EvVehicleChoice.fromStored("id3_45"))
    }

    @Test
    fun customIsActiveOnlyWithAValidValue() {
        assertFalse(BatterySetting().isCustom)
        assertTrue(BatterySetting(customKwh = 64.0).isCustom)
        assertFalse(BatterySetting(customKwh = 0.0).isCustom)
        assertEquals(64.0, BatterySetting(EvVehicleChoice.ID3_45, 64.0).usableKwh, 0.0)
    }

    @Test
    fun tripsAndPlannerReadTheSameValue() {
        for (s in listOf(BatterySetting(), BatterySetting(EvVehicleChoice.ID3_77), BatterySetting(EvVehicleChoice.ID3_58, 64.0))) {
            // the planner's profile and the trip recorder's capacity come from the one setting
            assertEquals(s.usableKwh, s.profile().usableKwh, 0.0)
        }
        // and the planner's own default vehicle is the same 58 kWh
        assertEquals(58.0, PlanOptions(startSocFrac = 0.5).vehicle.usableKwh, 0.0)
    }
}
