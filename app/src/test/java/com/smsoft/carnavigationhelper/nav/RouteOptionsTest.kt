package com.smsoft.carnavigationhelper.nav

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteOptionsTest {
    private val a = RoutePoint(49.0, 12.0)
    private val b = RoutePoint(49.4, 11.8)

    private fun auto(options: RouteOptions, knownGoodOnly: Boolean = false): JsonObject =
        Json.parseToJsonElement(ValhallaRouteParser.requestJson(a, b, NavLanguage.GERMAN, null, options, knownGoodOnly))
            .jsonObject["costing_options"]!!.jsonObject["auto"]!!.jsonObject

    private fun keys(options: RouteOptions) = auto(options).keys

    private fun str(o: JsonObject, k: String) = o[k]!!.jsonPrimitive.content

    // ---- requestJson ------------------------------------------------------------------------------------------------

    @Test
    fun defaultIsBalancedWithUseDistanceAndNoShortest() {
        val o = auto(RouteOptions.DEFAULT)
        assertEquals(0.3, str(o, "use_distance").toDouble(), 1e-9)
        assertFalse("shortest" in o)
        // defaults: field roads avoided, tolls and ferries and motorways allowed
        assertEquals("true", str(o, "exclude_unpaved"))
        assertEquals(0.0, str(o, "use_tracks").toDouble(), 1e-9)
        assertEquals("30", str(o, "service_penalty"))
        assertFalse("use_tolls" in o)
        assertFalse("use_ferry" in o)
        assertFalse("use_highways" in o)
    }

    @Test
    fun fastestSendsUseDistanceZero() {
        val o = auto(RouteOptions(type = RouteType.FASTEST))
        assertEquals(0.0, str(o, "use_distance").toDouble(), 1e-9)
        assertFalse("shortest" in o)
    }

    @Test
    fun shortestKeepsShortestTrueAndNoUseDistance() {
        val o = auto(RouteOptions(type = RouteType.SHORTEST))
        assertEquals("true", str(o, "shortest"))
        assertFalse("use_distance" in o)
    }

    @Test
    fun eachOptionProducesExactlyItsKeys() {
        val base = RouteOptions(avoidUnpaved = false)
        val baseKeys = setOf("use_distance", "use_tracks", "service_penalty")
        assertEquals(baseKeys, keys(base))
        assertEquals(0.5, str(auto(base), "use_tracks").toDouble(), 1e-9)
        assertEquals(baseKeys + setOf("use_tolls", "exclude_cash_only_tolls"), keys(base.copy(avoidTolls = true)))
        assertEquals(0.0, str(auto(base.copy(avoidTolls = true)), "use_tolls").toDouble(), 1e-9)
        assertEquals("true", str(auto(base.copy(avoidTolls = true)), "exclude_cash_only_tolls"))
        assertEquals(baseKeys + "use_ferry", keys(base.copy(avoidFerries = true)))
        assertEquals(0.0, str(auto(base.copy(avoidFerries = true)), "use_ferry").toDouble(), 1e-9)
        assertEquals(baseKeys + "use_highways", keys(base.copy(avoidMotorways = true)))
        assertEquals(0.0, str(auto(base.copy(avoidMotorways = true)), "use_highways").toDouble(), 1e-9)
        assertEquals(setOf("use_distance", "exclude_unpaved", "use_tracks", "service_penalty"), keys(RouteOptions.DEFAULT))
    }

    @Test
    fun knownGoodRetryHasOnlyTheOldRouteTypeOption() {
        val all = RouteOptions(avoidTolls = true, avoidFerries = true, avoidMotorways = true)
        assertTrue(auto(all, knownGoodOnly = true).isEmpty())
        assertEquals(setOf("shortest"), auto(all.copy(type = RouteType.SHORTEST), knownGoodOnly = true).keys)
    }

    // ---- preferences: defaults and migration -------------------------------------------------------------------------

    @Test
    fun nothingStoredGivesTheDefaults() {
        assertEquals(RouteOptions.DEFAULT, UserPreferencesRepository.routeOptionsOf(emptyPreferences()))
        assertEquals(RouteType.BALANCED, RouteOptions.DEFAULT.type)
        assertFalse(RouteOptions.DEFAULT.avoidTolls)
        assertTrue(RouteOptions.DEFAULT.avoidUnpaved)
        assertFalse(RouteOptions.DEFAULT.avoidFerries)
        assertFalse(RouteOptions.DEFAULT.avoidMotorways)
    }

    @Test
    fun oldBooleanMapsToShortestOrFastest() {
        assertEquals(RouteType.SHORTEST, RouteType.migrate(null, true))
        assertEquals(RouteType.FASTEST, RouteType.migrate(null, false))
        assertEquals(RouteType.BALANCED, RouteType.migrate(null, null))
        val fromPrefs = UserPreferencesRepository.routeOptionsOf(preferencesOf(UserPreferencesRepository.ROUTE_SHORTEST to true))
        assertEquals(RouteType.SHORTEST, fromPrefs.type)
    }

    @Test
    fun newKeyWinsOverTheOldBooleanAndGarbageFallsBack() {
        assertEquals(RouteType.BALANCED, RouteType.migrate("balanced", true))
        assertEquals(RouteType.FASTEST, RouteType.migrate("fastest", true))
        assertEquals(RouteType.SHORTEST, RouteType.migrate("nonsense", true))
        assertNull(RouteType.fromStored(null))
    }

    @Test
    fun storedSwitchesAreRead() {
        val o = UserPreferencesRepository.routeOptionsOf(preferencesOf(
            UserPreferencesRepository.ROUTE_TYPE to "fastest",
            UserPreferencesRepository.ROUTE_AVOID_TOLLS to true,
            UserPreferencesRepository.ROUTE_AVOID_UNPAVED to false,
            UserPreferencesRepository.ROUTE_AVOID_FERRIES to true,
            UserPreferencesRepository.ROUTE_AVOID_MOTORWAYS to true,
        ))
        assertEquals(RouteOptions(RouteType.FASTEST, avoidTolls = true, avoidUnpaved = false, avoidFerries = true, avoidMotorways = true), o)
    }

    // ---- parser summary, log and notice ------------------------------------------------------------------------------

    private fun fixtureText() =
        javaClass.getResourceAsStream("/valhalla/route-regensburg-amberg-en.json")!!.readBytes().toString(Charsets.UTF_8)

    @Test
    fun summaryFlagsAreRead() {
        val plain = (ValhallaRouteParser.parse(fixtureText()) as RouteResult.Ok).route
        assertFalse(plain.hasToll)
        assertTrue(plain.hasHighway)
        assertFalse(plain.hasFerry)
        val text = fixtureText()
        assertTrue(text.contains("\"has_toll\": false"))
        val toll = (ValhallaRouteParser.parse(text.replace("\"has_toll\": false", "\"has_toll\": true")) as RouteResult.Ok).route
        assertTrue(toll.hasToll)
    }

    @Test
    fun tollNoticeOnlyWhenAvoidIsSetAndTheRouteHasTolls() {
        val withToll = Route(emptyList(), emptyList(), 1.0, 1.0, hasToll = true)
        val without = Route(emptyList(), emptyList(), 1.0, 1.0)
        assertTrue(RouteRequestLog.tollNotice(true, withToll))
        assertFalse(RouteRequestLog.tollNotice(false, withToll))
        assertFalse(RouteRequestLog.tollNotice(true, without))
    }

    @Test
    fun logLineHasOptionsAndSummary() {
        val line = RouteRequestLog.line(RouteOptions.DEFAULT, Route(emptyList(), emptyList(), 1234.0, 99.0, hasToll = true, hasHighway = true))
        assertTrue(line, "use_distance" in line && "distance_m=1234" in line && "time_s=99" in line)
        assertTrue(line, "has_toll=true" in line && "has_highway=true" in line && "has_ferry=false" in line)
    }
}
