package com.smsoft.carnavigationhelper.nav

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import com.smsoft.carnavigationhelper.nav.events.Avoid
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Prefer numbered roads": road numbers, the stretches without one, and the search for a better route. */
class NumberedRoadsTest {
    private val metersPerDegree = Math.PI * 6_371_000.0 / 180.0

    /** One piece of a test route: [name] null = a road without any name. */
    private data class Piece(val name: String?, val meters: Double, val type: Int = 8)

    /** A route going north from [lon]; one shape point per piece border. */
    private fun route(vararg pieces: Piece, seconds: Double? = null, lon: Double = 12.0): Route {
        val shape = ArrayList<RoutePoint>()
        val maneuvers = ArrayList<Maneuver>()
        var at = 0.0
        shape += RoutePoint(49.0, lon)
        for ((i, p) in pieces.withIndex()) {
            at += p.meters
            shape += RoutePoint(49.0 + at / metersPerDegree, lon)
            maneuvers += Maneuver(
                type = p.type, instruction = "", verbalPre = null, verbalPost = null,
                streetNames = listOfNotNull(p.name), lengthMeters = p.meters, timeSeconds = p.meters / 20.0,
                beginShapeIndex = i, endShapeIndex = i + 1,
            )
        }
        return Route(shape, maneuvers, at, seconds ?: at / 20.0)
    }

    private fun metersAlong(p: RoutePoint): Double = (p.lat - 49.0) * metersPerDegree

    // ---- road numbers ------------------------------------------------------------------------------------------------

    @Test
    fun roadNumbersAreRecognised() {
        for (ref in listOf("A 93", "A93", "B 85", "B85", "St 2165", "Rs 4", "SAD 12", "E 50", "D1", "SP 12", "A-7", "38", "301", "7a", "L 3004", "K 12", "B 16a")) {
            assertTrue(ref, RoadRefs.isRef(ref))
        }
    }

    @Test
    fun streetNamesAreNotRoadNumbers() {
        for (name in listOf("", "Hauptstraße", "Am 3", "Im 7", "Feldweg", "Straße 5", "Weg Nr. 3", "Amberger Straße", "ABCDE 5", "A 123456")) {
            assertFalse(name, RoadRefs.isRef(name))
        }
    }

    @Test
    fun aNameWithSeveralNumbersOrANameAndANumberCounts() {
        assertTrue(RoadRefs.isRef("B 85/E 50"))
        assertTrue(RoadRefs.isRef("B 85; B 20"))
        val both = route(Piece("x", 100.0)).maneuvers[0].copy(streetNames = listOf("Regensburger Straße", "B 15"))
        assertTrue(RoadRefs.isNumbered(both))
        assertFalse(RoadRefs.isNumbered(both.copy(streetNames = listOf("Regensburger Straße"))))
        assertFalse(RoadRefs.isNumbered(both.copy(streetNames = emptyList())))
    }

    // ---- stretches without a number ----------------------------------------------------------------------------------

    @Test
    fun aStretchInTheMiddleIsFound() {
        val r = route(Piece("B 85", 3000.0), Piece("Feldweg", 1200.0), Piece(null, 800.0), Piece("B 20", 5000.0))
        val profile = MinorRoads.analyze(r)
        assertEquals(1, profile.stretches.size)
        assertEquals(3000.0, profile.stretches[0].fromMeters, 1e-6)
        assertEquals(5000.0, profile.stretches[0].toMeters, 1e-6)
        assertEquals(2000.0, profile.minorMeters, 1e-6)
    }

    @Test
    fun theFirstAndTheLastPartAreNeverCounted() {
        // start and destination on small roads: 1.5 km at each end are free
        val r = route(Piece("Dorfstraße", 1400.0), Piece("B 85", 8000.0), Piece("Am Anger", 1500.0))
        assertTrue(MinorRoads.analyze(r).stretches.isEmpty())
        // a longer last part is cut at the end zone
        val long = route(Piece("B 85", 8000.0), Piece("Waldweg", 4000.0))
        val s = MinorRoads.analyze(long).stretches.single()
        assertEquals(8000.0, s.fromMeters, 1e-6)
        assertEquals(12000.0 - MinorRoads.END_ZONE_METERS, s.toMeters, 1e-6)
    }

    @Test
    fun theEndZoneOfAShortRouteIsAShareOfIt() {
        assertEquals(400.0, MinorRoads.endZone(2000.0), 1e-6)
        assertEquals(MinorRoads.END_ZONE_METERS, MinorRoads.endZone(100_000.0), 1e-6)
        // 1 km in a village, all without a number: 600 m in the middle are a stretch, the search finds nothing better and keeps it
        val village = route(Piece("Dorfstraße", 1000.0))
        assertEquals(600.0, MinorRoads.analyze(village).minorMeters, 1e-6)
    }

    @Test
    fun shortLinksAndRampsAreNotCounted() {
        val r = route(
            Piece("B 85", 3000.0), Piece("Querweg", 300.0), Piece("B 20", 3000.0),
            Piece(null, 900.0, type = 19), Piece("A 93", 9000.0), Piece(null, 600.0, type = 26), Piece("St 2165", 3000.0),
        )
        assertTrue(MinorRoads.analyze(r).stretches.isEmpty())
    }

    @Test
    fun aNumberedRoadBetweenTwoStretchesSplitsThem() {
        val r = route(Piece("B 85", 2000.0), Piece("Weg 1", 1000.0), Piece("B 20", 500.0), Piece("Weg 2", 700.0), Piece("B 16", 4000.0))
        val st = MinorRoads.analyze(r).stretches
        assertEquals(listOf(1000.0, 700.0), st.map { Math.round(it.lengthMeters).toDouble() })
    }

    // ---- points to exclude -------------------------------------------------------------------------------------------

    @Test
    fun excludedPointsLieInsideTheStretchLongestFirst() {
        val r = route(Piece("B 85", 3000.0), Piece("Feldweg", 600.0), Piece("B 20", 2000.0), Piece("Waldweg", 3000.0), Piece("B 16", 4000.0))
        val st = MinorRoads.analyze(r).stretches
        val points = NumberedRoadRefiner.excludePoints(r, st)
        // 3000 m -> 4 points (the most per stretch), 600 m -> 2 points
        assertEquals(6, points.size)
        val along = points.map { metersAlong(it) }
        assertTrue(along.take(4).all { it > 5600.0 + 100.0 && it < 8600.0 - 100.0 })
        assertTrue(along.drop(4).all { it > 3000.0 + 100.0 && it < 3600.0 - 100.0 })
        assertEquals(3, NumberedRoadRefiner.excludePoints(r, st, limit = 3).size)
        assertTrue(NumberedRoadRefiner.excludePoints(r, st, limit = 0).isEmpty())
    }

    // ---- the search --------------------------------------------------------------------------------------------------

    private val first = route(Piece("B 85", 3000.0), Piece(null, 2000.0), Piece("B 20", 5000.0), seconds = 600.0)
    private val numbered = route(Piece("B 85", 6000.0), Piece("B 20", 5000.0), seconds = 660.0, lon = 12.1)

    @Test
    fun aRouteOnNumberedRoadsNeedsNoMoreRequests() {
        var asked = 0
        val out = NumberedRoadRefiner.refine(numbered, null) { asked++; RouteResult.NoRoute }
        assertEquals(0, asked)
        assertSame(numbered, out.route)
        assertFalse(out.changed)
    }

    @Test
    fun aBetterRouteReplacesTheFirst() {
        val asked = ArrayList<Avoid>()
        val out = NumberedRoadRefiner.refine(first, null) { asked += it; RouteResult.Ok(numbered) }
        // the new route has no stretch left, so one request is enough
        assertEquals(1, asked.size)
        assertSame(numbered, out.route)
        assertTrue(out.changed)
        assertEquals(2000.0, out.firstMinorMeters, 1e-6)
        assertEquals(0.0, out.minorMeters, 1e-6)
        // the excluded points are on the stretch without a number
        assertEquals(4, asked[0].locations.size)
        assertTrue(asked[0].locations.all { metersAlong(it) in 3100.0..4900.0 })
    }

    @Test
    fun theOutcomeSaysWhyTheLastCandidateWasRejected() {
        val slow = numbered.copy(durationSeconds = 600.0 + NumberedRoadRefiner.EXTRA_TIME_MIN_SECONDS + 1.0)
        val t = NumberedRoadRefiner.refine(first, null) { RouteResult.Ok(slow) }
        assertEquals("time", t.rejectReason)
        assertEquals(1, t.stretches)
        assertEquals(4, t.excludedPoints)
        val far = numbered.copy(distanceMeters = first.distanceMeters + NumberedRoadRefiner.EXTRA_DISTANCE_MIN_METERS + 1.0)
        assertEquals("distance", NumberedRoadRefiner.refine(first, null) { RouteResult.Ok(far) }.rejectReason)
        assertEquals("gain", NumberedRoadRefiner.refine(first, null) { RouteResult.Ok(first) }.rejectReason)
        assertEquals("no_route", NumberedRoadRefiner.refine(first, null) { RouteResult.NoRoute }.rejectReason)
        assertEquals("", NumberedRoadRefiner.refine(first, null) { RouteResult.Ok(numbered) }.rejectReason)
    }

    @Test
    fun aMuchSlowerOrMuchLongerRouteIsNotTaken() {
        val slow = numbered.copy(durationSeconds = 600.0 + NumberedRoadRefiner.EXTRA_TIME_MIN_SECONDS + 1.0)
        assertSame(first, NumberedRoadRefiner.refine(first, null) { RouteResult.Ok(slow) }.route)
        val far = numbered.copy(distanceMeters = first.distanceMeters + NumberedRoadRefiner.EXTRA_DISTANCE_MIN_METERS + 1.0)
        assertSame(first, NumberedRoadRefiner.refine(first, null) { RouteResult.Ok(far) }.route)
        // at the limit of both it is taken
        val edge = numbered.copy(durationSeconds = 600.0 + NumberedRoadRefiner.EXTRA_TIME_MIN_SECONDS, distanceMeters = first.distanceMeters + NumberedRoadRefiner.EXTRA_DISTANCE_MIN_METERS)
        assertSame(edge, NumberedRoadRefiner.refine(first, null) { RouteResult.Ok(edge) }.route)
    }

    @Test
    fun theDetourMustBeWorthIt() {
        // 2 km without a number are worth 300 s: a route that is 150 s slower wins, one that only moves the stretch does not
        assertTrue(NumberedRoadRefiner.accepts(first, first, numbered.copy(durationSeconds = 750.0)))
        val sameMinor = route(Piece("B 85", 3500.0), Piece("Anderer Weg", 1800.0), Piece("B 20", 5000.0), seconds = 590.0, lon = 12.1)
        assertFalse(NumberedRoadRefiner.accepts(first, first, sameMinor))
    }

    @Test
    fun noRouteOrAFailureKeepsTheFirstRoute() {
        for (answer in listOf(RouteResult.NoRoute, RouteResult.Failed("x"), RouteResult.NoTiles)) {
            var asked = 0
            val out = NumberedRoadRefiner.refine(first, null) { asked++; answer }
            assertEquals(1, asked)
            assertSame(first, out.route)
            assertFalse(out.changed)
        }
    }

    @Test
    fun onlyMinorRoadsToTheDestinationStillGivesARoute() {
        // the destination lies 6 km down a road without a number and there is no other way: the engine answers the same route
        val only = route(Piece("B 85", 5000.0), Piece("Waldstraße", 6000.0))
        var asked = 0
        val out = NumberedRoadRefiner.refine(only, null) { asked++; RouteResult.Ok(only.copy()) }
        assertEquals(1, asked)
        assertSame(only, out.route)
    }

    @Test
    fun atMostTwoMoreRequestsAndTheExcludedPointsAddUp() {
        val start = route(Piece("B 85", 2000.0), Piece(null, 4000.0), Piece("B 20", 6000.0), seconds = 700.0)
        val second = route(Piece("B 85", 5000.0), Piece(null, 2000.0), Piece("B 20", 5000.0), seconds = 700.0, lon = 12.1)
        val third = route(Piece("B 85", 6000.0), Piece(null, 1000.0), Piece("B 20", 5000.0), seconds = 700.0, lon = 12.2)
        val answers = ArrayDeque(listOf(second, third, numbered))
        val asked = ArrayList<Avoid>()
        val out = NumberedRoadRefiner.refine(start, null) { asked += it; RouteResult.Ok(answers.removeFirst()) }
        assertEquals(NumberedRoadRefiner.MAX_EXTRA_REQUESTS, asked.size)
        assertSame(third, out.route)
        assertEquals(2, out.extraRequests)
        assertTrue(asked[1].locations.containsAll(asked[0].locations))
        assertTrue(asked[1].locations.size > asked[0].locations.size)
        assertTrue(asked[1].locations.size <= NumberedRoadRefiner.MAX_POINTS)
    }

    @Test
    fun aRerouteAsksAtMostOnceMore() {
        val start = route(Piece("B 85", 2000.0), Piece(null, 4000.0), Piece("B 20", 6000.0), seconds = 700.0)
        val second = route(Piece("B 85", 5000.0), Piece(null, 2000.0), Piece("B 20", 5000.0), seconds = 700.0, lon = 12.1)
        val third = route(Piece("B 85", 6000.0), Piece(null, 1000.0), Piece("B 20", 5000.0), seconds = 700.0, lon = 12.2)
        val answers = ArrayDeque(listOf(second, third))
        var asked = 0
        val out = NumberedRoadRefiner.refine(start, null, maxExtraRequests = NumberedRoadRefiner.MAX_REROUTE_EXTRA_REQUESTS) {
            asked++; RouteResult.Ok(answers.removeFirst())
        }
        assertEquals(1, asked)
        assertEquals(1, out.extraRequests)
        assertSame(second, out.route)
    }

    @Test
    fun whatTheCallerExcludesAnywayIsKept() {
        val ring = listOf(RoutePoint(49.0, 11.0), RoutePoint(49.1, 11.0), RoutePoint(49.1, 11.1))
        val closed = RoutePoint(49.5, 11.5)
        val asked = ArrayList<Avoid>()
        NumberedRoadRefiner.refine(first, Avoid(listOf(ring), listOf(closed))) { asked += it; RouteResult.NoRoute }
        assertEquals(listOf(ring), asked[0].polygons)
        assertEquals(closed, asked[0].locations.first())
        assertEquals(5, asked[0].locations.size)
    }

    @Test
    fun theEngineLimitOfExcludedPointsIsKept() {
        val many = List(NumberedRoadRefiner.ENGINE_MAX_EXCLUDE_LOCATIONS - 1) { RoutePoint(48.0 + it * 0.001, 11.0) }
        val asked = ArrayList<Avoid>()
        NumberedRoadRefiner.refine(first, Avoid(emptyList(), many)) { asked += it; RouteResult.NoRoute }
        assertEquals(NumberedRoadRefiner.ENGINE_MAX_EXCLUDE_LOCATIONS, asked.single().locations.size)
        // no room at all: no request
        val full = many + RoutePoint(47.0, 11.0)
        var count = 0
        val out = NumberedRoadRefiner.refine(first, Avoid(emptyList(), full)) { count++; RouteResult.NoRoute }
        assertEquals(0, count)
        assertSame(first, out.route)
    }

    // ---- the setting -------------------------------------------------------------------------------------------------

    @Test
    fun onByDefaultAndNotForTheShortestRoute() {
        assertTrue(RouteOptions.DEFAULT.preferNumbered)
        assertTrue(RouteOptions.DEFAULT.refinesNumbered)
        assertTrue(RouteOptions(RouteType.FASTEST).refinesNumbered)
        assertFalse(RouteOptions(RouteType.SHORTEST).refinesNumbered)
        assertFalse(RouteOptions(preferNumbered = false).refinesNumbered)
    }

    @Test
    fun theSettingIsReadFromThePreferencesAndIsNotAnEngineOption() {
        assertTrue(UserPreferencesRepository.routeOptionsOf(emptyPreferences()).preferNumbered)
        val off = UserPreferencesRepository.routeOptionsOf(preferencesOf(UserPreferencesRepository.ROUTE_PREFER_NUMBERED to false))
        assertFalse(off.preferNumbered)
        assertEquals(RouteOptions.DEFAULT.autoCosting(), off.autoCosting())
    }

    @Test
    fun theRequestCarriesTheExcludedPoints() {
        val avoid = Avoid(emptyList(), listOf(RoutePoint(49.25, 12.5)))
        val json = ValhallaRouteParser.requestJson(RoutePoint(49.0, 12.0), RoutePoint(49.5, 12.0), NavLanguage.GERMAN, avoid)
        assertTrue(json, json.contains("\"exclude_locations\":[{\"lat\":49.25,\"lon\":12.5}]"))
    }

    // ---- city streets are not field roads ----------------------------------------------------------------------------

    private fun edge(len: Double, cls: String, density: Int) = """{"length":${len / 1000.0},"road_class":"$cls","density":$density}"""
    private fun trace(vararg edges: String) = """{"units":"kilometers","edges":[${edges.joinToString(",")}]}"""

    @Test
    fun onlyRuralMinorClassesCanBeMinor() {
        assertFalse(BuiltUpRoads.isBuiltUp("residential", 3))
        assertFalse(BuiltUpRoads.isBuiltUp("unclassified", null))
        assertFalse(BuiltUpRoads.isBuiltUp("service_other", 7))
        assertTrue(BuiltUpRoads.isBuiltUp("residential", BuiltUpRoads.BUILT_UP_DENSITY))
        assertTrue(BuiltUpRoads.isBuiltUp("tertiary", 0))
        assertTrue(BuiltUpRoads.isBuiltUp("secondary", 0))
        assertFalse(BuiltUpRoads.isBuiltUp(null, 15))
    }

    @Test
    fun traceAnswerGivesBuiltUpPartsScaledToTheRoute() {
        // edges 0-3000 rural, 3000-10000 tertiary (a city main street), 10000-12000 rural; the route is 10 % longer
        val json = trace(edge(3000.0, "unclassified", 2), edge(4000.0, "tertiary", 9), edge(3000.0, "tertiary", 9), edge(2000.0, "residential", 1))
        val parts = BuiltUpRoads.parse(json, 13_200.0)
        assertEquals(1, parts.size)
        assertEquals(3300.0, parts[0].fromMeters, 1e-6)
        assertEquals(11_000.0, parts[0].toMeters, 1e-6)
        assertTrue(BuiltUpRoads.parse("nonsense", 1000.0).isEmpty())
    }

    @Test
    fun aCityStreetWithoutANumberIsNotAStretch() {
        // 'Bucher Straße' type case: 7 km without a ref, all of it a built-up main street
        val r = route(Piece("B 85", 1600.0), Piece("Bucher Straße", 7000.0), Piece("B 20", 5000.0))
        assertEquals(1, MinorRoads.analyze(r).stretches.size)
        val city = listOf(MinorStretch(1600.0, 8600.0))
        assertTrue(MinorRoads.analyze(r, city).stretches.isEmpty())
        // a rural part left over is kept, a short rest is dropped
        val half = MinorRoads.analyze(r, listOf(MinorStretch(1600.0, 4000.0))).stretches.single()
        assertEquals(4000.0, half.fromMeters, 1e-6)
        assertEquals(8600.0, half.toMeters, 1e-6)
        assertTrue(MinorRoads.analyze(r, listOf(MinorStretch(1600.0, 8400.0))).stretches.isEmpty())
    }

    @Test
    fun refineAsksNoMoreWhenTheStretchIsACityStreet() {
        val r = route(Piece("B 85", 1600.0), Piece("Bucher Straße", 7000.0), Piece("B 20", 5000.0))
        var asked = 0
        val out = NumberedRoadRefiner.refine(r, null, builtUp = { listOf(MinorStretch(1600.0, 8600.0)) }) { asked++; RouteResult.Ok(r) }
        assertEquals(0, asked)
        assertSame(r, out.route)
        assertEquals(0.0, out.firstMinorMeters, 1e-6)
    }

    @Test
    fun aFailedRoadClassCheckKeepsTodaysRule() {
        val r = route(Piece("B 85", 1600.0), Piece("Feldweg", 2000.0), Piece("B 20", 5000.0))
        var asked = 0
        val out = NumberedRoadRefiner.refine(r, null, builtUp = { throw IllegalStateException("no trace") }) { asked++; RouteResult.Ok(r) }
        assertEquals(1, asked)
        assertEquals(2000.0, out.firstMinorMeters, 1e-6)
    }

    @Test
    fun theSingleRequestMarkerIsFoundInTheCoroutineContext() {
        val found = kotlinx.coroutines.runBlocking(SingleRequestRoute) { kotlin.coroutines.coroutineContext[SingleRequestRoute.Key] != null }
        assertTrue(found)
        assertFalse(kotlinx.coroutines.runBlocking { kotlin.coroutines.coroutineContext[SingleRequestRoute.Key] != null })
    }
}
