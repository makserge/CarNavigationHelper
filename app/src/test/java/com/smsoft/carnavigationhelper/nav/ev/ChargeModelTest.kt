package com.smsoft.carnavigationhelper.nav.ev

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChargeModelTest {
    private val model = ChargeModel(EvConfig())
    private val car = VehicleProfile.id3Pro77()

    @Test
    fun flat_curve_integrates_to_energy_over_power() {
        val flatCar = car.copy(curve = ChargeCurve.flat(100.0))
        val r = model.charge(flatCar, dc = true, chargerKw = 350.0, fromSoc = 0.1, toSoc = 0.8)
        assertEquals(77.0 * 0.7 / 100.0 * 60.0, r.minutes, 0.01)
        assertEquals(77.0 * 0.7, r.batteryKwh, 1e-9)
        assertEquals(77.0 * 0.7 / 0.95, r.gridKwh, 1e-9)
    }

    @Test
    fun id3_77_curve_10_to_80_matches_hand_sum() {
        val r = model.charge(car, dc = true, chargerKw = 350.0, fromSoc = 0.10, toSoc = 0.80, batteryTempC = 25.0)
        val expected = (15.4 / 130.0 + 15.4 / 115.0 + 7.7 / 95.0 + 7.7 / 80.0 + 7.7 / 65.0) * 60.0
        assertEquals(32.89, expected, 0.01)
        assertEquals(expected, r.minutes, 0.05)
    }

    @Test
    fun charger_limit_caps_the_power() {
        val r = model.charge(car, dc = true, chargerKw = 50.0, fromSoc = 0.10, toSoc = 0.80, batteryTempC = 25.0)
        assertEquals(77.0 * 0.7 / 50.0 * 60.0, r.minutes, 0.05)
    }

    @Test
    fun cold_battery_charges_slower() {
        val warm = model.charge(car, true, 350.0, 0.1, 0.8, 25.0).minutes
        val cold = model.charge(car, true, 350.0, 0.1, 0.8, 5.0).minutes
        val frozen = model.charge(car, true, 350.0, 0.1, 0.8, -10.0).minutes
        assertTrue(cold > warm * 1.5)
        assertTrue(frozen > cold)
    }

    @Test
    fun derate_is_piecewise_linear() {
        assertEquals(1.0, model.dcDerate(30.0), 1e-12)
        assertEquals(0.9, model.dcDerate(20.0), 1e-12)
        assertEquals(0.8, model.dcDerate(15.0), 1e-12)
        assertEquals(0.65, model.dcDerate(10.0), 1e-12)
        assertEquals(0.5, model.dcDerate(5.0), 1e-12)
        assertEquals(0.4, model.dcDerate(2.5), 1e-12)
        assertEquals(0.3, model.dcDerate(0.0), 1e-12)
        assertEquals(0.3, model.dcDerate(-15.0), 1e-12)
    }

    @Test
    fun ac_is_flat_and_limited_by_onboard_charger() {
        val r = model.charge(car, dc = false, chargerKw = 22.0, fromSoc = 0.2, toSoc = 0.8)
        assertEquals(77.0 * 0.6 / (11.0 * 0.9) * 60.0, r.minutes, 0.05)
        assertEquals(77.0 * 0.6 / 0.9, r.gridKwh, 1e-9)
        val slow = model.charge(car, dc = false, chargerKw = 7.4, fromSoc = 0.2, toSoc = 0.8)
        assertEquals(77.0 * 0.6 / (7.4 * 0.9) * 60.0, slow.minutes, 0.05)
    }

    @Test
    fun nothing_to_charge_returns_zero() {
        val r = model.charge(car, true, 150.0, 0.8, 0.8)
        assertEquals(0.0, r.minutes, 0.0)
        assertEquals(0.0, model.charge(car, true, 150.0, 0.8, 0.5).minutes, 0.0)
    }

    @Test
    fun smaller_battery_charges_proportionally_faster_at_same_power() {
        val a = model.charge(car.copy(curve = ChargeCurve.flat(100.0)), true, 350.0, 0.1, 0.8).minutes
        val b = model.charge(car.copy(usableKwh = 58.0, curve = ChargeCurve.flat(100.0)), true, 350.0, 0.1, 0.8).minutes
        assertEquals(58.0 / 77.0, b / a, 1e-6)
    }

    @Test
    fun presets_have_the_design_tables() {
        assertEquals(100.0, ChargeCurve.ID3_77_135.kwAt(0.05), 0.0)
        assertEquals(130.0, ChargeCurve.ID3_77_135.kwAt(0.20), 0.0)
        assertEquals(20.0, ChargeCurve.ID3_77_135.kwAt(0.95), 0.0)
        assertEquals(20.0, ChargeCurve.ID3_77_135.kwAt(1.0), 0.0)
        assertEquals(165.0, ChargeCurve.ID3_77_170.kwAt(0.2), 0.0)
        assertEquals(115.0, ChargeCurve.ID3_58_120.kwAt(0.2), 0.0)
        assertEquals(58.0, VehicleProfile.id3Pure58().usableKwh, 0.0)
    }

    @Test
    fun shared_site_limit_applies_only_to_multi_point_sites() {
        val shared = EvFixtures.charger("a", 10.0, kw = 150.0, points = 4, sharedKw = 100.0)
        val single = EvFixtures.charger("b", 10.0, kw = 150.0, points = 1, sharedKw = 100.0)
        assertEquals(90.0, model.ratedKw(shared, true), 1e-9)
        assertEquals(150.0, model.ratedKw(single, true), 1e-9)
    }

    @Test
    fun battery_warms_up_while_driving_up_to_a_cap() {
        assertEquals(-10.0 + 0.08 * 60.0, model.arrivalBatteryTempC(-10.0, 60.0), 1e-9)
        assertEquals(5.0, model.arrivalBatteryTempC(-10.0, 600.0), 1e-9)
    }
}
