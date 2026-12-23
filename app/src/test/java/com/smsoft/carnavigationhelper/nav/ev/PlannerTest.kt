package com.smsoft.carnavigationhelper.nav.ev

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden cases on synthetic straight routes. Reference numbers (ID.3 77 kWh, 100 km/h, 20 C, flat): about 14.7 kWh per
 * 100 km mean, 16.6 kWh per 100 km planned (sigma 0.10, z 1.28), so 80 percent to a 15 percent arrival is about 300 km.
 */
class PlannerTest {
    private val planner = Planner(EvConfig())

    private fun plan(
        km: Int,
        chargers: List<Charger>,
        soc: Double = 0.8,
        mode: PlanMode = PlanMode.FASTEST,
        temp: Double = 20.0,
        prefs: OperatorPreferences = OperatorPreferences.NONE,
        vot: Double? = null,
        vehicle: VehicleProfile = VehicleProfile.id3Pro77(),
        maxCharge: Double? = null,
    ): PlanResult = planner.plan(
        EvFixtures.route(km),
        InMemoryChargerSource(chargers),
        PlanOptions(
            startSocFrac = soc, vehicle = vehicle, mode = mode, tempC = temp, prefs = prefs,
            elevationM = EvFixtures.flatElevation(km), valueOfTimeEurPerHour = vot, maxChargeFrac = maxCharge,
        ),
    )

    private fun every50(from: Int = 50, to: Int): List<Charger> =
        (from..to step 50).map { EvFixtures.charger("c$it", it.toDouble()) }

    private fun assertReservesHold(r: PlanResult, stop: Double = 0.10, dest: Double = 0.15) {
        r.legs.forEachIndexed { i, leg ->
            val need = if (i == r.legs.lastIndex) dest else stop
            assertTrue("leg $i arrival ${leg.arrivalSocFrac} < $need", leg.arrivalSocFrac >= need - 1e-6)
        }
    }

    @Test
    fun short_trip_needs_no_stop() {
        val r = plan(100, every50(to = 50))
        assertEquals(PlanStatus.OK, r.status)
        assertTrue(r.stops.isEmpty())
        assertEquals(1, r.legs.size)
        assertEquals(100_000.0, r.totals.distanceM, 10.0)
        assertEquals(0.0, r.totals.cost, 0.0)
        assertEquals(0.0, r.totals.stopMinutes, 0.0)
        assertEquals(0.8 - 0.1662 / 0.77 , r.legs[0].arrivalSocFrac, 0.01)
        assertReservesHold(r)
        assertEquals(100_000.0 / (100.0 / 3.6) / 60.0, r.totals.totalMinutes, 0.5)
    }

    @Test
    fun totalTripCostAddsTheBatteryUsedAtTheDefaultAcPrice() {
        val prefs = OperatorPreferences(defaultTariff = DefaultTariff(acPerKwh = 0.30))
        val r = plan(100, every50(to = 50), prefs = prefs)
        val t = r.totals
        val used = (0.8 - r.legs.last().arrivalSocFrac) * 77.0
        assertEquals(used, t.batteryDeltaKwh, 1e-6)
        assertEquals(0.30, t.energyPriceEurPerKwh, 1e-9)
        assertFalse(t.energyPriceEstimated)
        assertEquals(0.0, t.cost, 0.0)
        assertEquals(used * 0.30, t.totalEur, 1e-6)
        assertEquals(used * 0.30 / 100.0 * 100.0, t.eurPer100Km!!, 0.01)
    }

    @Test
    fun totalTripCostFallsBackToTheBuiltInAcPriceAndSaysSo() {
        val t = plan(100, every50(to = 50)).totals
        assertEquals(EvConfig().fallbackAcEurPerKwh, t.energyPriceEurPerKwh, 1e-9)
        assertTrue(t.energyPriceEstimated)
        assertTrue(t.totalEur > 0.0)
    }

    @Test
    fun totalTripCostIncludesChargingStopsOnALongTrip() {
        val r = plan(450, every50(to = 400))
        assertTrue(r.stops.isNotEmpty())
        val t = r.totals
        assertEquals(t.cost + t.energyValueEur, t.totalEur, 1e-9)
        assertEquals((0.8 - r.legs.last().arrivalSocFrac) * 77.0, t.batteryDeltaKwh, 1e-6)
        assertTrue(t.totalEur > t.cost)
        assertEquals(t.totalEur / (t.distanceM / 1000.0) * 100.0, t.eurPer100Km!!, 1e-9)
    }

    @Test
    fun emptyTotalsHaveNoPer100KmValue() {
        assertNull(PlanTotals.EMPTY.eurPer100Km)
        assertEquals(0.0, PlanTotals.EMPTY.totalEur, 0.0)
    }

    @Test
    fun trip_of_450km_needs_one_or_two_stops() {
        val r = plan(450, every50(to = 400))
        assertTrue(r.ok)
        assertTrue("stops=${r.stops.size}", r.stops.size in 1..2)
        assertEquals(r.stops.size + 1, r.legs.size)
        assertReservesHold(r)
        r.stops.forEach { assertTrue(it.departureSocFrac <= 0.80 + 1e-9) }
        // chronological order along the route
        assertEquals(r.stops.map { it.alongM }.sorted(), r.stops.map { it.alongM })
        assertEquals(450_000.0, r.totals.distanceM, 50.0)
        assertTrue(r.totals.totalMinutes > r.totals.driveMinutes)
    }

    @Test
    fun cold_weather_adds_a_stop() {
        val warm = plan(450, every50(to = 400), temp = 20.0)
        val cold = plan(450, every50(to = 400), temp = -10.0)
        assertTrue(warm.ok && cold.ok)
        assertEquals(1, warm.stops.size)
        assertTrue("cold ${cold.stops.size} vs warm ${warm.stops.size}", cold.stops.size > warm.stops.size)
        assertReservesHold(cold)
        assertTrue(cold.warnings.any { it.code == WarningCode.PRECONDITION_HINT })
        assertTrue(cold.totals.energyKwh > warm.totals.energyKwh)
    }

    @Test
    fun exclude_operator_is_never_chosen() {
        val chargers = listOf(
            EvFixtures.charger("bad", 150.0, kw = 150.0, operator = "BadCo"),
            EvFixtures.charger("good", 160.0, kw = 50.0, operator = "GoodCo"),
        )
        val free = plan(330, chargers)
        assertEquals(1, free.stops.size)
        assertEquals("BadCo", free.stops[0].charger.operator)

        val prefs = OperatorPreferences(settings = mapOf("BadCo" to OperatorSetting(mode = OperatorMode.EXCLUDE)))
        val excluded = plan(330, chargers, prefs = prefs)
        assertTrue(excluded.ok)
        assertTrue(excluded.stops.none { it.charger.operator == "BadCo" })
        assertEquals("good", excluded.stops.single().charger.id)

        val onlyBad = plan(380, chargers.take(1), prefs = prefs)
        assertFalse(onlyBad.ok)
        assertEquals(PlanStatus.NO_CHARGER_REACHABLE, onlyBad.status)
    }

    @Test
    fun operators_without_a_way_to_pay_are_not_chosen() {
        val chargers = listOf(
            EvFixtures.charger("bad", 150.0, kw = 150.0, operator = "BadCo"),
            EvFixtures.charger("good", 160.0, kw = 50.0, operator = "GoodCo"),
        )
        val prefs = OperatorPreferences(ownedCards = setOf("GoodCo"), restrictToUsable = true)
        val r = plan(330, chargers, prefs = prefs)
        assertEquals("good", r.stops.single().charger.id)
    }

    @Test
    fun avoid_operator_loses_against_a_similar_neutral_one() {
        val chargers = listOf(
            EvFixtures.charger("avoided", 150.0, kw = 150.0, operator = "Meh"),
            EvFixtures.charger("neutral", 155.0, kw = 150.0, operator = "Ok"),
        )
        val prefs = OperatorPreferences(settings = mapOf("Meh" to OperatorSetting(mode = OperatorMode.AVOID)))
        assertEquals("neutral", plan(330, chargers, prefs = prefs).stops.single().charger.id)
        val only = plan(330, chargers.take(1), prefs = prefs)
        assertTrue(only.ok) // still allowed when it is the only way
        assertTrue(only.warnings.any { it.code == WarningCode.AVOIDED_OPERATOR_USED })
    }

    @Test
    fun cheapest_and_fastest_choose_different_stops_when_tariffs_differ() {
        val chargers = listOf(
            EvFixtures.charger("fast", 150.0, kw = 150.0, operator = "FastCo"),
            EvFixtures.charger("cheap", 160.0, kw = 50.0, operator = "CheapCo"),
        )
        val prefs = OperatorPreferences(
            settings = mapOf(
                "FastCo" to OperatorSetting(tariff = Tariff(dcPerKwh = 0.89)),
                "CheapCo" to OperatorSetting(tariff = Tariff(dcPerKwh = 0.30)),
            ),
        )
        val fastest = plan(330, chargers, mode = PlanMode.FASTEST, prefs = prefs, vot = 10.0)
        val cheapest = plan(330, chargers, mode = PlanMode.CHEAPEST, prefs = prefs, vot = 10.0)
        assertEquals("fast", fastest.stops.single().charger.id)
        assertEquals("cheap", cheapest.stops.single().charger.id)
        assertTrue(cheapest.totals.cost < fastest.totals.cost)
        assertTrue(cheapest.totals.totalMinutes > fastest.totals.totalMinutes)
        assertFalse(cheapest.totals.costIncomplete)
        assertTrue(cheapest.warnings.none { it.code == WarningCode.PRICE_ESTIMATED })
    }

    @Test
    fun prices_without_tariffs_are_flagged_as_estimated() {
        val r = plan(450, every50(to = 400))
        assertTrue(r.stops.all { it.priceEstimated })
        assertTrue(r.totals.costIncomplete)
        assertEquals(r.stops.size, r.totals.stopsWithEstimatedPrice)
        assertTrue(r.stops.all { it.cost.amount > 0.0 })
        assertTrue(r.warnings.any { it.code == WarningCode.PRICE_ESTIMATED })
        assertEquals(r.stops.sumOf { it.cost.amount }, r.totals.cost, 1e-9)
    }

    @Test
    fun fewest_stops_never_has_more_stops_than_fastest() {
        val chargers = every50(to = 400)
        for (km in listOf(330, 450, 600)) {
            val f = plan(km, chargers.filter { it.location.lat < EvFixtures.pointAt(km.toDouble()).lat })
            val few = plan(km, chargers.filter { it.location.lat < EvFixtures.pointAt(km.toDouble()).lat }, mode = PlanMode.FEWEST_STOPS)
            if (f.ok && few.ok) assertTrue("km $km", few.stops.size <= f.stops.size)
        }
    }

    @Test
    fun unreachable_gap_returns_a_clear_failure() {
        val chargers = listOf(EvFixtures.charger("near", 50.0), EvFixtures.charger("far", 500.0))
        val r = plan(520, chargers)
        assertEquals(PlanStatus.NO_CHARGER_REACHABLE, r.status)
        assertFalse(r.ok)
        assertTrue(r.stops.isEmpty())
        assertNotNull(r.failure)
        val f = r.failure!!
        assertTrue(f.message.isNotBlank())
        assertTrue("farthest ${f.farthestReachableAlongM}", f.farthestReachableAlongM in 470_000.0..500_000.0)
        assertTrue("needed ${f.neededDepartureSocFrac}", f.neededDepartureSocFrac > 1.0)
        assertEquals("far", f.nearestChargers.first().id)
    }

    @Test
    fun no_chargers_at_all_on_a_long_route_fails_with_the_range() {
        val r = plan(500, emptyList())
        assertEquals(PlanStatus.NO_CHARGER_REACHABLE, r.status)
        val f = r.failure!!
        assertTrue(f.farthestReachableAlongM in 330_000.0..360_000.0)
        assertTrue(f.nearestChargers.isEmpty())
    }

    @Test
    fun tight_plan_lowers_the_reserves_and_says_so() {
        val r = plan(380, listOf(EvFixtures.charger("late", 335.0)))
        assertEquals(PlanStatus.TIGHT, r.status)
        assertTrue(r.ok)
        assertTrue(r.warnings.any { it.code == WarningCode.TIGHT_PLAN })
        assertTrue(r.stops.single().arrivalSocFrac >= 0.05 - 1e-6)
        assertTrue(r.stops.single().arrivalSocFrac < 0.10)
        // a normal plan never goes below the hard floor
        r.legs.forEach { assertTrue(it.arrivalSocFrac >= 0.05 - 1e-6) }
    }

    @Test
    fun replan_from_low_soc_at_a_position() {
        val chargers = listOf(
            EvFixtures.charger("c120", 120.0), EvFixtures.charger("c200", 200.0), EvFixtures.charger("c250", 250.0),
        )
        val route = EvFixtures.route(330)
        val opts = PlanOptions(startSocFrac = 0.8, tempC = 20.0, elevationM = EvFixtures.flatElevation(330))
        val source = InMemoryChargerSource(chargers)
        val r = planner.replan(route, source, opts, EvFixtures.pointAt(100.0), currentSocFrac = 0.20)
        assertTrue(r.ok)
        assertEquals("c120", r.stops.first().charger.id)
        assertEquals(100_000.0, r.legs.first().fromAlongM, 50.0)
        assertEquals(0.20, r.legs.first().startSocFrac, 1e-9)
        assertEquals(230_000.0, r.totals.distanceM, 50.0)
        assertReservesHold(r)
        // chargers behind the car are never used
        assertTrue(r.stops.all { it.alongM > 100_000.0 })
    }

    @Test
    fun replan_with_too_little_soc_for_any_charger_fails() {
        val route = EvFixtures.route(330)
        val src = InMemoryChargerSource(listOf(EvFixtures.charger("c200", 200.0)))
        val opts = PlanOptions(startSocFrac = 0.8, tempC = 20.0, elevationM = EvFixtures.flatElevation(330))
        val r = planner.replan(route, src, opts, EvFixtures.pointAt(100.0), currentSocFrac = 0.12)
        assertEquals(PlanStatus.NO_CHARGER_REACHABLE, r.status)
        assertTrue(r.failure!!.farthestReachableAlongM in 100_000.0..140_000.0)
    }

    @Test
    fun more_start_soc_never_gives_more_stops_and_reserves_always_hold() {
        val chargers = every50(to = 400)
        var last = Int.MAX_VALUE
        for (soc in listOf(0.4, 0.5, 0.6, 0.7, 0.8, 0.9, 1.0)) {
            val r = plan(450, chargers, soc = soc, mode = PlanMode.FEWEST_STOPS)
            assertTrue("soc $soc", r.ok)
            assertTrue("soc $soc stops ${r.stops.size} > $last", r.stops.size <= last)
            last = r.stops.size
            assertReservesHold(r, stop = if (r.status == PlanStatus.TIGHT) 0.05 else 0.10, dest = if (r.status == PlanStatus.TIGHT) 0.05 else 0.15)
        }
    }

    @Test
    fun smaller_battery_needs_more_stops() {
        val chargers = every50(to = 500)
        val big = plan(550, chargers)
        val small = plan(550, chargers, vehicle = VehicleProfile.id3Pure58())
        assertEquals(1, big.stops.size)
        assertTrue(small.ok)
        assertTrue(small.stops.size > big.stops.size)
    }

    @Test
    fun ac_chargers_only_with_the_option_and_flagged() {
        val acOnly = listOf(EvFixtures.charger("ac", 150.0, kw = 22.0, dc = false))
        val without = plan(360, acOnly)
        // not allowed in the first attempts; the fallback attempt allows AC and marks the plan tight
        assertTrue(without.ok)
        assertEquals(PlanStatus.TIGHT, without.status)
        assertTrue(without.warnings.any { it.code == WarningCode.AC_STOP })
        val route = EvFixtures.route(360)
        val withAc = planner.plan(
            route, InMemoryChargerSource(acOnly),
            PlanOptions(startSocFrac = 0.8, tempC = 20.0, includeAc = true, elevationM = EvFixtures.flatElevation(360)),
        )
        assertEquals(PlanStatus.OK, withAc.status)
        assertFalse(withAc.stops.single().dc)
    }

    @Test
    fun out_of_order_and_restricted_chargers_are_skipped() {
        val chargers = listOf(
            EvFixtures.charger("broken", 150.0, status = ChargerStatus.OUT_OF_ORDER),
            EvFixtures.charger("ok", 165.0),
        )
        assertEquals("ok", plan(330, chargers).stops.single().charger.id)
    }

    @Test
    fun missing_elevation_and_unknown_temperature_widen_the_margin_and_warn() {
        val r = planner.plan(
            EvFixtures.route(100), InMemoryChargerSource(emptyList()),
            PlanOptions(startSocFrac = 0.8, socIsManual = true),
        )
        assertTrue(r.ok)
        val codes = r.warnings.map { it.code }
        assertTrue(WarningCode.ELEVATION_MISSING in codes)
        assertTrue(WarningCode.TEMPERATURE_GUESSED in codes)
        assertTrue(WarningCode.SOC_MANUAL in codes)
        val known = plan(100, emptyList(), temp = 10.0)
        assertTrue(r.legs[0].plannedKwh > known.legs[0].plannedKwh)
    }

    @Test
    fun invalid_inputs_are_reported_not_thrown() {
        val bad = planner.plan(EvFixtures.route(100), InMemoryChargerSource(emptyList()), PlanOptions(startSocFrac = 0.0))
        assertEquals(PlanStatus.INVALID_INPUT, bad.status)
        val noShape = planner.plan(EvFixtures.route(0), InMemoryChargerSource(emptyList()), PlanOptions(startSocFrac = 0.5))
        assertEquals(PlanStatus.INVALID_INPUT, noShape.status)
        assertNull(PlanResult(PlanStatus.OK, emptyList(), emptyList(), PlanTotals.EMPTY, emptyList()).failure)
    }

    @Test
    fun plan_time_for_600km_with_150_candidates_is_small() {
        val chargers = (1..150).map { EvFixtures.charger("c$it", it * 4.0, kw = 50.0 + (it % 4) * 40.0) }
        val t0 = System.nanoTime()
        val r = plan(600, chargers, soc = 0.5)
        val ms = (System.nanoTime() - t0) / 1e6
        assertTrue(r.ok)
        assertTrue("took $ms ms", ms < 5000.0)
    }

    // ------------------------------------------------------------ maximum charge target, plan types, operator weight

    private fun maxDeparture(r: PlanResult) = r.stops.maxOfOrNull { it.departureSocFrac } ?: 0.0

    @Test
    fun the_maximum_charge_target_caps_every_stop() {
        val chargers = every50(to = 400)
        for (cap in listOf(0.7, 0.8, 0.9, 1.0)) {
            val r = plan(450, chargers, mode = PlanMode.FASTEST, maxCharge = cap)
            assertTrue("cap $cap", r.ok)
            assertTrue("cap $cap max ${maxDeparture(r)}", maxDeparture(r) <= cap + 1e-9)
            assertTrue(r.warnings.none { it.code == WarningCode.HIGH_CHARGE_TARGET })
        }
    }

    @Test
    fun a_plan_that_needs_more_than_the_cap_falls_back_to_a_full_battery_and_says_so() {
        // One charger at 300 km, the destination at 680 km: the second leg needs about 95 percent
        val chargers = listOf(EvFixtures.charger("c300", 300.0))
        val r = plan(680, chargers, mode = PlanMode.FASTEST, maxCharge = 0.8)
        assertTrue("status ${r.status}", r.ok)
        assertEquals(1, r.stops.size)
        assertTrue(maxDeparture(r) > 0.8 + 1e-6)
        assertTrue(maxDeparture(r) <= 1.0 + 1e-9)
        assertTrue(r.warnings.any { it.code == WarningCode.HIGH_CHARGE_TARGET })
        assertReservesHold(r)
        // a plan that fits under the cap never uses the fallback
        assertTrue(maxDeparture(plan(450, every50(to = 400), maxCharge = 0.8)) <= 0.8 + 1e-9)
    }

    @Test
    fun the_fallback_is_graduated_and_stops_at_the_lowest_cap_that_works() {
        val chargers = listOf(EvFixtures.charger("c300", 300.0))
        // find a destination where the second leg needs more than 80 but at most 90 percent
        val r = (600..700 step 5).map { plan(it, chargers, mode = PlanMode.FASTEST, maxCharge = 0.8) }
            .firstOrNull { it.ok && maxDeparture(it) > 0.8 + 1e-6 && maxDeparture(it) <= 0.9 + 1e-9 }
        assertTrue("no distance needed a cap between 80 and 90 percent", r != null)
        assertTrue(r!!.warnings.any { it.code == WarningCode.HIGH_CHARGE_TARGET })
        val said = Regex("up to ([0-9]+) percent").find(r.warnings.first { it.code == WarningCode.HIGH_CHARGE_TARGET }.message)!!.groupValues[1].toInt()
        assertTrue("says $said", said in 81..90)
        assertReservesHold(r)
        // the 95 percent trip still reaches 100
        val full = plan(680, chargers, mode = PlanMode.FASTEST, maxCharge = 0.8)
        assertTrue(maxDeparture(full) > 0.9 + 1e-6)
    }

    @Test
    fun failure_report_counts_a_full_battery() {
        val chargers = listOf(EvFixtures.charger("near", 50.0), EvFixtures.charger("far", 600.0))
        val r = plan(620, chargers, maxCharge = 0.7)
        assertEquals(PlanStatus.NO_CHARGER_REACHABLE, r.status)
        // 100 percent from the charger at 50 km reaches about 490 km; with the 70 percent cap alone it would be about 350
        assertTrue("farthest ${r.failure!!.farthestReachableAlongM}", r.failure!!.farthestReachableAlongM > 450_000.0)
    }

    @Test
    fun fewest_stops_and_fastest_differ_on_a_long_trip_and_neither_is_worse_than_necessary() {
        val chargers = every50(to = 650)
        val fast = plan(680, chargers, mode = PlanMode.FASTEST)
        val few = plan(680, chargers, mode = PlanMode.FEWEST_STOPS)
        assertTrue(fast.ok && few.ok)
        // fastest keeps the 80 percent cap and needs two stops; fewest stops charges higher to need one
        assertTrue("fastest ${fast.stops.size} fewest ${few.stops.size}", few.stops.size < fast.stops.size)
        assertTrue(maxDeparture(fast) <= 0.8 + 1e-9)
        assertTrue(maxDeparture(few) > 0.8 + 1e-6)
        assertTrue(few.warnings.any { it.code == WarningCode.HIGH_CHARGE_TARGET })
        assertReservesHold(fast)
        assertReservesHold(few)
        assertNotEquals(fast.stops.map { it.charger.id }, few.stops.map { it.charger.id })
        // with the cap lifted for both, fastest is never slower than fewest and never has fewer stops
        val fastFull = plan(680, chargers, mode = PlanMode.FASTEST, maxCharge = 1.0)
        assertTrue("full ${fastFull.totals.totalMinutes} few ${few.totals.totalMinutes}", fastFull.totals.totalMinutes <= few.totals.totalMinutes + 1e-6)
        assertTrue(fastFull.totals.totalMinutes <= fast.totals.totalMinutes + 1e-6)
        assertTrue(few.stops.size <= fastFull.stops.size)
    }

    @Test
    fun fewest_stops_charges_above_the_limit_only_at_the_last_stop() {
        val chargers = every50(to = 900)
        // 950 km: at the 80 percent limit three stops are needed; a full last charge saves one
        val fast = plan(950, chargers, mode = PlanMode.FASTEST)
        val few = plan(950, chargers, mode = PlanMode.FEWEST_STOPS)
        assertEquals(PlanStatus.OK, fast.status)
        assertEquals(PlanStatus.OK, few.status)
        assertTrue("fastest ${fast.stops.size} fewest ${few.stops.size}", few.stops.size < fast.stops.size)
        assertTrue(few.stops.size >= 2)
        // never above the limit mid-trip, in either plan type
        for (r in listOf(fast, few)) {
            r.stops.dropLast(1).forEach { assertTrue("mid-trip ${it.departureSocFrac}", it.departureSocFrac <= 0.8 + 1e-9) }
        }
        assertTrue(maxDeparture(fast) <= 0.8 + 1e-9)
        val last = few.stops.last()
        assertTrue(last.lastStop && last.aboveLimit)
        assertTrue(few.stops.dropLast(1).none { it.lastStop || it.aboveLimit })
        assertTrue(last.departureSocFrac > 0.8 + 1e-6 && last.departureSocFrac <= 1.0 + 1e-9)
        assertEquals(0.8, last.userLimitFrac, 1e-9)
        assertTrue(few.warnings.any { it.code == WarningCode.HIGH_CHARGE_TARGET })
        assertReservesHold(fast)
        assertReservesHold(few)
    }

    @Test
    fun fewest_stops_respects_a_lower_user_limit_for_every_stop_but_the_last() {
        val chargers = every50(to = 900)
        val few = plan(950, chargers, mode = PlanMode.FEWEST_STOPS, maxCharge = 0.7)
        assertTrue(few.ok)
        few.stops.dropLast(1).forEach { assertTrue("mid-trip ${it.departureSocFrac}", it.departureSocFrac <= 0.7 + 1e-9) }
        // the other plan types keep the limit at every stop, the last one too
        for (mode in listOf(PlanMode.FASTEST, PlanMode.CHEAPEST)) {
            val r = plan(950, chargers, mode = mode, maxCharge = 0.7)
            assertTrue("$mode", r.ok)
            assertTrue("$mode max ${maxDeparture(r)}", maxDeparture(r) <= 0.7 + 1e-9)
            assertTrue(r.stops.none { it.aboveLimit })
        }
    }

    @Test
    fun the_final_charge_above_the_limit_counts_the_slow_end_of_the_charge_curve() {
        val chargers = every50(to = 650)
        val few = plan(680, chargers, mode = PlanMode.FEWEST_STOPS)
        val last = few.stops.last()
        assertTrue(last.aboveLimit)
        assertTrue(last.minutesAboveLimit > 0.0 && last.minutesAboveLimit < last.chargeMinutes)
        // The minutes above 80 percent follow the car curve (ID.3 77: 40 kW to 90, 20 kW to 100), never a faster rate
        val cm = ChargeModel(EvConfig())
        val v = VehicleProfile.id3Pro77()
        val slow = cm.charge(v, true, last.ratedKw, 0.8, last.departureSocFrac, last.batteryTempOnArrivalC).minutes
        assertEquals(slow, last.minutesAboveLimit, 0.5)
        val perPctAbove = last.minutesAboveLimit / ((last.departureSocFrac - 0.8) * 100.0)
        val perPctBelow = (last.chargeMinutes - last.minutesAboveLimit) / ((0.8 - last.arrivalSocFrac) * 100.0)
        assertTrue("above $perPctAbove below $perPctBelow", perPctAbove > 1.5 * perPctBelow)
        // the stop cost uses these minutes and this energy
        assertEquals(last.dc, true)
        assertTrue(last.cost.amount > 0.0)
    }

    @Test
    fun home_price_prices_the_battery_used_and_wins_over_the_default_tariff() {
        val prefs = OperatorPreferences(defaultTariff = DefaultTariff(acPerKwh = 0.40))
        val r = planner.plan(
            EvFixtures.route(100), InMemoryChargerSource(every50(to = 50)),
            PlanOptions(startSocFrac = 0.8, vehicle = VehicleProfile.id3Pro77(), tempC = 20.0, prefs = prefs, elevationM = EvFixtures.flatElevation(100), homePriceEurPerKwh = 0.25),
        )
        val t = r.totals
        assertEquals(0.25, t.energyPriceEurPerKwh, 1e-9)
        assertEquals(EnergyPriceSource.HOME, t.energyPriceSource)
        assertFalse(t.energyPriceEstimated)
        assertEquals(t.batteryDeltaKwh * 0.25, t.totalEur, 1e-9)
        // empty home price: the default tariff AC price, then the built-in price
        val def = plan(100, every50(to = 50), prefs = prefs).totals
        assertEquals(0.40, def.energyPriceEurPerKwh, 1e-9)
        assertEquals(EnergyPriceSource.DEFAULT_TARIFF, def.energyPriceSource)
        val builtin = plan(100, every50(to = 50)).totals
        assertEquals(EnergyPriceSource.BUILTIN, builtin.energyPriceSource)
        assertTrue(builtin.energyPriceEstimated)
    }

    @Test
    fun home_price_validation() {
        assertNull(HomePrice.normalize(null))
        assertNull(HomePrice.normalize(-0.1))
        assertNull(HomePrice.normalize(Double.NaN))
        assertNull(HomePrice.normalize(11.0))
        assertEquals(0.0, HomePrice.normalize(0.0)!!, 0.0)
        assertEquals(0.32, HomePrice.normalize(0.32)!!, 0.0)
        assertEquals(OperatorPrefsEdit.Parsed.Value(null), HomePrice.parse("  "))
        assertEquals(OperatorPrefsEdit.Parsed.Value(0.29), HomePrice.parse("0,29"))
        assertEquals(OperatorPrefsEdit.Parsed.Invalid, HomePrice.parse("abc"))
        assertEquals(OperatorPrefsEdit.Parsed.Invalid, HomePrice.parse("25"))
    }

    @Test
    fun on_a_trip_that_needs_no_high_charge_the_two_plan_types_agree_in_time_or_stops() {
        val chargers = every50(to = 400)
        val fast = plan(450, chargers, mode = PlanMode.FASTEST)
        val few = plan(450, chargers, mode = PlanMode.FEWEST_STOPS)
        assertTrue(few.stops.size <= fast.stops.size)
        if (maxDeparture(few) <= 0.8 + 1e-9) assertTrue(fast.totals.totalMinutes <= few.totals.totalMinutes + 1e-6)
    }

    @Test
    fun a_preferred_operator_wins_unless_it_costs_more_than_the_bonus_minutes() {
        val prefs = OperatorPreferences(settings = mapOf("Mine" to OperatorSetting(mode = OperatorMode.PREFER)))
        // slightly slower preferred charger (120 kW against 150 kW): the extra minutes are below the bonus
        val near = listOf(
            EvFixtures.charger("fast", 280.0, kw = 150.0, operator = "Other"),
            EvFixtures.charger("mine", 280.0, kw = 120.0, operator = "Mine"),
        )
        val neutral = plan(580, near)
        assertEquals("fast", neutral.stops.single().charger.id)
        val preferred = plan(580, near, prefs = prefs)
        assertEquals("mine", preferred.stops.single().charger.id)
        assertTrue("pref ${preferred.totals.totalMinutes - neutral.totals.totalMinutes}", preferred.totals.totalMinutes - neutral.totals.totalMinutes < EvConfig.PREFER_WORTH_MINUTES)
        // a much slower preferred charger (50 kW) costs far more than N minutes extra: the neutral one wins
        val slow = listOf(
            EvFixtures.charger("fast", 280.0, kw = 150.0, operator = "Other"),
            EvFixtures.charger("mine", 280.0, kw = 50.0, operator = "Mine"),
        )
        val loses = plan(580, slow, prefs = prefs)
        assertEquals("fast", loses.stops.single().charger.id)
        val extra = plan(580, slow.drop(1)).totals.totalMinutes - neutral.totals.totalMinutes
        assertTrue("extra $extra", extra > EvConfig.PREFER_WORTH_MINUTES)
    }

    @Test
    fun a_preferred_operator_never_adds_a_stop_alone() {
        val prefs = OperatorPreferences(settings = mapOf("Mine" to OperatorSetting(mode = OperatorMode.PREFER)))
        val chargers = (50..400 step 50).mapIndexed { i, km -> EvFixtures.charger("c$km", km.toDouble(), operator = if (i % 2 == 0) "Mine" else null) }
        for (mode in PlanMode.entries) {
            val without = plan(450, chargers, mode = mode)
            val with = plan(450, chargers, mode = mode, prefs = prefs)
            assertTrue("$mode ${with.stops.size} > ${without.stops.size}", with.stops.size <= without.stops.size)
        }
    }

    @Test
    fun a_preferred_operator_wins_in_every_plan_type_and_an_avoided_one_loses() {
        val prefs = OperatorPreferences(
            settings = mapOf("Mine" to OperatorSetting(mode = OperatorMode.PREFER), "Meh" to OperatorSetting(mode = OperatorMode.AVOID)),
        )
        val chargers = listOf(
            EvFixtures.charger("neutral", 150.0, kw = 150.0, operator = "Other"),
            EvFixtures.charger("mine", 152.0, kw = 150.0, operator = "Mine"),
            EvFixtures.charger("meh", 148.0, kw = 150.0, operator = "Meh"),
        )
        for (mode in PlanMode.entries) {
            assertEquals("$mode", "mine", plan(330, chargers, mode = mode, prefs = prefs).stops.single().charger.id)
        }
        val noPrefer = prefs.copy(settings = mapOf("Meh" to OperatorSetting(mode = OperatorMode.AVOID)))
        for (mode in PlanMode.entries) {
            assertNotEquals("$mode", "meh", plan(330, chargers, mode = mode, prefs = noPrefer).stops.single().charger.id)
        }
    }
}
