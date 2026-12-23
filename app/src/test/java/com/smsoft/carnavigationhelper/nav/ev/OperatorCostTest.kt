package com.smsoft.carnavigationhelper.nav.ev

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OperatorCostTest {
    private val cost = CostFunction(EvConfig())
    private val dcCharger = EvFixtures.charger("dc", 10.0, operator = "Ionity")
    private val acCharger = EvFixtures.charger("ac", 10.0, kw = 11.0, operator = "Ionity", dc = false)

    @Test
    fun operator_tariff_is_used_and_not_flagged_estimated() {
        val prefs = OperatorPreferences(
            settings = mapOf("Ionity" to OperatorSetting(tariff = Tariff(acPerKwh = 0.55, dcPerKwh = 0.79, perMinute = 0.02, sessionFee = 1.0))),
            defaultTariff = DefaultTariff(dcPerKwh = 0.50),
        )
        val c = cost.stopCost(dcCharger, dc = true, gridKwh = 40.0, chargeMinutes = 20.0, prefs = prefs)
        assertEquals(0.79 * 40.0 + 0.02 * 20.0 + 1.0, c.amount, 1e-9)
        assertFalse(c.priceEstimated)
        assertEquals(PriceSource.OPERATOR_TARIFF, c.source)
        val ac = cost.stopCost(acCharger, dc = false, gridKwh = 10.0, chargeMinutes = 60.0, prefs = prefs)
        assertEquals(0.55 * 10.0 + 0.02 * 60.0 + 1.0, ac.amount, 1e-9)
    }

    @Test
    fun operator_names_match_loosely() {
        val prefs = OperatorPreferences(settings = mapOf("  ionity " to OperatorSetting(tariff = Tariff(dcPerKwh = 0.7))))
        val c = cost.stopCost(EvFixtures.charger("x", 1.0, operator = "IONITY"), true, 10.0, 5.0, prefs)
        assertEquals(7.0, c.amount, 1e-9)
        assertFalse(c.priceEstimated)
    }

    @Test
    fun default_tariff_is_used_for_unknown_operators_and_flagged() {
        val prefs = OperatorPreferences(defaultTariff = DefaultTariff(acPerKwh = 0.40, dcPerKwh = 0.60, sessionFee = 0.5))
        val c = cost.stopCost(dcCharger, true, 30.0, 15.0, prefs)
        assertEquals(0.60 * 30.0 + 0.5, c.amount, 1e-9)
        assertTrue(c.priceEstimated)
        assertEquals(PriceSource.DEFAULT_TARIFF, c.source)
        val ac = cost.stopCost(acCharger, false, 10.0, 60.0, prefs)
        assertEquals(0.40 * 10.0 + 0.5, ac.amount, 1e-9)
    }

    @Test
    fun operator_tariff_without_a_dc_price_falls_back_to_default_but_keeps_session_fee() {
        val prefs = OperatorPreferences(
            settings = mapOf("Ionity" to OperatorSetting(tariff = Tariff(acPerKwh = 0.5, sessionFee = 2.0))),
            defaultTariff = DefaultTariff(dcPerKwh = 0.60),
        )
        val c = cost.stopCost(dcCharger, true, 10.0, 5.0, prefs)
        assertEquals(0.60 * 10.0 + 2.0, c.amount, 1e-9)
        assertTrue(c.priceEstimated)
    }

    @Test
    fun builtin_fallback_when_nothing_is_known() {
        val c = cost.stopCost(dcCharger, true, 10.0, 5.0, OperatorPreferences.NONE)
        assertEquals(5.9, c.amount, 1e-9)
        assertTrue(c.priceEstimated)
        assertEquals(PriceSource.BUILTIN_FALLBACK, c.source)
        assertEquals(4.5, cost.stopCost(acCharger, false, 10.0, 5.0, OperatorPreferences.NONE).amount, 1e-9)
    }

    @Test
    fun price_on_the_charger_comes_before_the_default_tariff_but_after_the_user_tariff() {
        val priced = EvFixtures.charger("p", 1.0, operator = "Foo", price = PriceInfo(perKwh = 0.45, perSession = 1.0))
        val prefs = OperatorPreferences(defaultTariff = DefaultTariff(dcPerKwh = 0.9))
        val c = cost.stopCost(priced, true, 10.0, 5.0, prefs)
        assertEquals(5.5, c.amount, 1e-9)
        assertEquals(PriceSource.CHARGER_PRICE, c.source)
        val own = prefs.copy(settings = mapOf("Foo" to OperatorSetting(tariff = Tariff(dcPerKwh = 0.3))))
        assertEquals(3.0, cost.stopCost(priced, true, 10.0, 5.0, own).amount, 1e-9)
    }

    @Test
    fun exclude_mode_is_kept_and_everything_is_usable_by_default() {
        val prefs = OperatorPreferences(
            settings = mapOf(
                "Bad" to OperatorSetting(mode = OperatorMode.EXCLUDE),
                "Meh" to OperatorSetting(mode = OperatorMode.AVOID),
                "Nice" to OperatorSetting(mode = OperatorMode.PREFER),
            ),
        )
        assertEquals(OperatorMode.EXCLUDE, prefs.effectiveMode("bad"))
        assertEquals(OperatorMode.AVOID, prefs.effectiveMode("Meh"))
        assertEquals(OperatorMode.PREFER, prefs.effectiveMode("NICE"))
        assertEquals(OperatorMode.NEUTRAL, prefs.effectiveMode("Unknown Co"))
        assertEquals(OperatorMode.NEUTRAL, prefs.effectiveMode(null))
        assertTrue(prefs.isUsable(null))
    }

    @Test
    fun usable_rule_needs_a_way_to_pay_when_restricted() {
        val prefs = OperatorPreferences(
            settings = mapOf(
                "Roamer" to OperatorSetting(requiredCards = setOf("Plugsurfing", "EnBW")),
                "Priced" to OperatorSetting(tariff = Tariff(dcPerKwh = 0.5)),
                "Banned" to OperatorSetting(mode = OperatorMode.EXCLUDE, tariff = Tariff(dcPerKwh = 0.1)),
                "Closed" to OperatorSetting(requiredCards = setOf("Special")),
            ),
            ownedCards = setOf("enbw", "Ionity"),
            restrictToUsable = true,
        )
        assertTrue(prefs.isUsable("Roamer")) // owns EnBW
        assertTrue(prefs.isUsable("Ionity")) // card named like the operator
        assertTrue(prefs.isUsable("Priced")) // user entered a tariff
        assertFalse(prefs.isUsable("Closed")) // required card not owned
        assertFalse(prefs.isUsable("Stranger")) // no way to pay
        assertFalse(prefs.isUsable(null))
        assertEquals(OperatorMode.EXCLUDE, prefs.effectiveMode("Stranger"))
        assertEquals(OperatorMode.EXCLUDE, prefs.effectiveMode("Closed"))
        assertEquals(OperatorMode.EXCLUDE, prefs.effectiveMode("Banned"))
        assertEquals(OperatorMode.NEUTRAL, prefs.effectiveMode("Roamer"))
    }

    @Test
    fun required_cards_beat_a_tariff() {
        val prefs = OperatorPreferences(
            settings = mapOf("X" to OperatorSetting(tariff = Tariff(dcPerKwh = 0.5), requiredCards = setOf("Card"))),
            restrictToUsable = true,
        )
        assertFalse(prefs.isUsable("X"))
        assertTrue(prefs.copy(ownedCards = setOf("card")).isUsable("X"))
    }

    @Test
    fun charger_price_keeps_the_operators_per_minute_fee_when_the_site_has_no_time_price() {
        val prefs = OperatorPreferences(settings = mapOf("Foo" to OperatorSetting(tariff = Tariff(perMinute = 0.10, sessionFee = 0.5))))
        val priced = EvFixtures.charger("p", 1.0, operator = "Foo", price = PriceInfo(perKwh = 0.45, perSession = 1.0))
        val c = cost.stopCost(priced, true, 10.0, 20.0, prefs)
        assertEquals(0.45 * 10.0 + 0.10 * 20.0 + 1.0 + 0.5, c.amount, 1e-9)
        assertEquals(PriceSource.CHARGER_PRICE, c.source)
        assertFalse(c.priceEstimated)
    }

    @Test
    fun the_site_time_price_wins_over_the_operators_when_both_exist() {
        val prefs = OperatorPreferences(settings = mapOf("Foo" to OperatorSetting(tariff = Tariff(perMinute = 0.10))))
        val priced = EvFixtures.charger("p", 1.0, operator = "Foo", price = PriceInfo(perKwh = 0.40, perMinute = 0.05))
        assertEquals(0.40 * 10.0 + 0.05 * 20.0, cost.stopCost(priced, true, 10.0, 20.0, prefs).amount, 1e-9)
    }

    @Test
    fun a_charger_price_with_only_a_per_minute_rate_is_used_not_ignored() {
        val prefs = OperatorPreferences(defaultTariff = DefaultTariff(acPerKwh = 0.40, dcPerKwh = 0.60))
        val timed = EvFixtures.charger("t", 1.0, kw = 11.0, operator = "Foo", dc = false, price = PriceInfo(perMinute = 0.08, perSession = 0.5))
        val c = cost.stopCost(timed, false, 10.0, 60.0, prefs)
        assertEquals(0.08 * 60.0 + 0.5, c.amount, 1e-9)
        assertEquals(PriceSource.CHARGER_PRICE, c.source)
        assertFalse(c.priceEstimated)
        // an operator tariff without energy price adds its time fee only when the site has none
        val own = prefs.copy(settings = mapOf("Foo" to OperatorSetting(tariff = Tariff(perMinute = 0.02))))
        assertEquals(0.08 * 60.0 + 0.5, cost.stopCost(timed, false, 10.0, 60.0, own).amount, 1e-9)
    }

    @Test
    fun a_price_without_kwh_and_without_a_time_rate_does_not_count_as_a_price() {
        val sessionOnly = EvFixtures.charger("s", 1.0, operator = "Foo", price = PriceInfo(perSession = 2.0))
        val c = cost.stopCost(sessionOnly, true, 10.0, 5.0, OperatorPreferences.NONE)
        assertEquals(PriceSource.BUILTIN_FALLBACK, c.source)
        assertTrue(c.priceEstimated)
        // the built-in 0.59 EUR/kWh default is unchanged
        assertEquals(0.59, EvConfig().fallbackDcEurPerKwh, 0.0)
    }

    @Test
    fun the_operators_time_fee_applies_on_every_fallback_level() {
        val prefs = OperatorPreferences(settings = mapOf("Ionity" to OperatorSetting(tariff = Tariff(perMinute = 0.10))), defaultTariff = DefaultTariff(dcPerKwh = 0.5))
        assertEquals(0.5 * 10.0 + 0.10 * 20.0, cost.stopCost(dcCharger, true, 10.0, 20.0, prefs).amount, 1e-9)
        val builtin = prefs.copy(defaultTariff = null)
        assertEquals(0.59 * 10.0 + 0.10 * 20.0, cost.stopCost(dcCharger, true, 10.0, 20.0, builtin).amount, 1e-9)
    }

    @Test
    fun the_maximum_charge_choices_normalize_to_the_allowed_percent() {
        assertEquals(80, MaxCharge.normalize(null))
        assertEquals(90, MaxCharge.normalize(90))
        assertEquals(100, MaxCharge.normalize(97))
        assertEquals(70, MaxCharge.normalize(10))
        assertEquals(0.8, MaxCharge.fraction(null), 1e-9)
        assertEquals(1.0, MaxCharge.fraction(100), 1e-9)
    }
}
