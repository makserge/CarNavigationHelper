package com.smsoft.carnavigationhelper.nav.ev

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnergyModelTest {
    private val config = EvConfig()
    private val car = VehicleProfile.id3Pro77()
    private val model = EnergyModel(car, config)

    private fun kwhPer100(speedKmh: Double, tempC: Double, m: EnergyModel = model): Double =
        m.segmentWh(100_000.0, speedKmh / 3.6, 0.0, tempC) / 1000.0

    @Test
    fun knownValue_100km_at_100kmh_20C_flat() {
        val mass = 1900.0 + 80.0
        val rolling = mass * 9.81 * 0.009 * 100_000.0
        val rho = 353.0 / (20.0 + 273.15)
        val v = 100.0 / 3.6
        val aero = 0.5 * rho * 0.63 * v * v * 100_000.0
        val aux = 0.3 * 1000.0 * 3600.0
        val expectedKwh = ((rolling + aero) / 0.90 + aux) / 3.6e6
        assertEquals(14.73, expectedKwh, 0.05) // sanity of the hand calculation itself
        assertEquals(expectedKwh, kwhPer100(100.0, 20.0), expectedKwh * 0.01)

        val route = EvFixtures.route(100, speedKmh = 100.0)
        val profile = model.buildProfile(route, 20.0, elevationM = EvFixtures.flatElevation(100))
        assertEquals(expectedKwh, profile.meanKwh(0.0, profile.totalM), expectedKwh * 0.01)
        assertEquals(3600.0, profile.seconds(0.0, profile.totalM), 5.0)
    }

    @Test
    fun consumption_rises_with_speed() {
        var last = 0.0
        for (v in listOf(60.0, 80.0, 100.0, 120.0, 140.0)) {
            val e = kwhPer100(v, 20.0)
            assertTrue("speed $v", e > last)
            last = e
        }
    }

    @Test
    fun consumption_rises_when_it_gets_colder() {
        var last = 0.0
        for (t in listOf(20.0, 10.0, 0.0, -10.0, -20.0)) {
            val e = kwhPer100(100.0, t)
            assertTrue("temp $t", e > last)
            last = e
        }
    }

    @Test
    fun hot_weather_cooling_costs_energy() {
        assertTrue(kwhPer100(100.0, 35.0) > kwhPer100(100.0, 22.0))
    }

    @Test
    fun heat_pump_uses_less_than_resistive_heating() {
        val hp = EnergyModel(car.copy(heatPump = true), config)
        assertTrue(hp.hvacKw(0.0) < model.hvacKw(0.0))
        assertEquals(1.8, model.hvacKw(0.0) / hp.hvacKw(0.0), 1e-9)
        assertEquals(0.0, model.hvacKw(20.0), 1e-9)
    }

    @Test
    fun heavier_car_uses_more() {
        val heavy = EnergyModel(car.copy(payloadKg = 300.0), config)
        assertTrue(kwhPer100(100.0, 20.0, heavy) > kwhPer100(100.0, 20.0))
    }

    @Test
    fun climbing_costs_and_descending_gives_back_but_not_all() {
        val flat = model.segmentWh(10_000.0, 25.0, 0.0, 20.0)
        val up = model.segmentWh(10_000.0, 25.0, 200.0, 20.0)
        val down = model.segmentWh(10_000.0, 25.0, -200.0, 20.0)
        assertTrue(up > flat)
        assertTrue(down < flat)
        assertTrue(down >= 0.0)
        // net height zero over up and down costs more than flat (efficiency losses)
        assertTrue(up + down > 2 * flat)
    }

    @Test
    fun calibration_factor_scales_and_is_clamped() {
        val table = CalibrationTable(mapOf((SpeedBand.MEDIUM to TempBand.WARM) to 1.2, (SpeedBand.FAST to TempBand.WARM) to 3.0))
        val cal = EnergyModel(car, config, table)
        assertEquals(kwhPer100(80.0, 20.0) * 1.2, kwhPer100(80.0, 20.0, cal), 1e-6)
        assertEquals(1.40, table.factor(130.0, 20.0), 1e-9)
        assertEquals(1.0, table.factor(30.0, 20.0), 1e-9)
    }

    @Test
    fun speed_cap_lowers_energy_and_raises_time() {
        val route = EvFixtures.route(100, speedKmh = 160.0)
        val capped = model.buildProfile(route, 20.0, maxCruiseKmh = 130.0, elevationM = EvFixtures.flatElevation(100))
        val free = model.buildProfile(route, 20.0, maxCruiseKmh = 200.0, elevationM = EvFixtures.flatElevation(100))
        assertTrue(capped.meanKwh(0.0, capped.totalM) < free.meanKwh(0.0, free.totalM))
        assertTrue(capped.seconds(0.0, capped.totalM) > free.seconds(0.0, free.totalM))
        assertEquals(100_000.0 / (130.0 / 3.6), capped.seconds(0.0, capped.totalM), 5.0)
    }

    @Test
    fun prefix_sums_are_additive() {
        val route = EvFixtures.route(200, speedKmh = 110.0)
        val p = model.buildProfile(route, 5.0, elevationM = EvFixtures.flatElevation(200))
        val a = p.meanKwh(0.0, 70_300.0)
        val b = p.meanKwh(70_300.0, 150_000.0)
        assertEquals(p.meanKwh(0.0, 150_000.0), a + b, 1e-9)
    }

    @Test
    fun elevation_changes_the_profile() {
        val route = EvFixtures.route(100)
        val hill = List(101) { 300.0 + it * 5.0 } // 500 m climb in total
        val flatP = model.buildProfile(route, 20.0, elevationM = EvFixtures.flatElevation(100))
        val hillP = model.buildProfile(route, 20.0, elevationM = hill)
        val extra = hillP.meanKwh(0.0, hillP.totalM) - flatP.meanKwh(0.0, flatP.totalM)
        val expected = 1980.0 * 9.81 * 500.0 / 0.9 / 3.6e6 // climb energy only, about 3.0 kWh
        assertEquals(expected, extra, expected * 0.05)
    }

    @Test
    fun planned_energy_has_margins() {
        val route = EvFixtures.route(100)
        val withElev = model.buildProfile(route, 20.0, elevationM = EvFixtures.flatElevation(100))
        val noElev = model.buildProfile(route, 20.0)
        val mean = withElev.meanKwh(0.0, withElev.totalM)
        assertTrue(withElev.elevationKnown)
        assertFalse(noElev.elevationKnown)
        assertEquals(mean * (1.0 + 1.28 * 0.10), withElev.plannedKwh(0.0, withElev.totalM), 1e-9)
        // missing elevation: 1.5 kWh per 100 km plus 0.8 kWh sigma term (100 km >= 50 km)
        assertEquals(mean * 1.128 + 1.5 + 0.8, noElev.plannedKwh(0.0, noElev.totalM), 1e-6)
    }

    @Test
    fun sigma_rules() {
        assertEquals(0.10, model.sigmaRel(false, false), 1e-12)
        assertEquals(0.15, model.sigmaRel(true, false), 1e-12)
        assertEquals(0.13, model.sigmaRel(false, true), 1e-12)
        assertEquals(0.18, model.sigmaRel(true, true), 1e-12)
        val sure = EnergyModel(car, config, CalibrationTable(sigma = 0.01))
        assertEquals(0.05, sure.sigmaRel(false, false), 1e-12) // never below the minimum
    }

    @Test
    fun cold_battery_factor_is_piecewise_linear() {
        assertEquals(1.0, model.coldBatteryFactor(20.0), 1e-12)
        assertEquals(1.05, model.coldBatteryFactor(5.0), 1e-12)
        assertEquals(1.025, model.coldBatteryFactor(10.0), 1e-12)
        assertEquals(1.10, model.coldBatteryFactor(-5.0), 1e-12)
        assertEquals(1.10, model.coldBatteryFactor(-20.0), 1e-12)
    }

    @Test
    fun empty_route_gives_empty_profile() {
        val route = EvFixtures.route(0)
        val p = model.buildProfile(route, 20.0)
        assertEquals(0.0, p.totalM, 1e-9)
        assertEquals(0.0, p.meanKwh(0.0, 100.0), 1e-9)
    }
}
