package com.smsoft.carnavigationhelper.nav

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ValhallaRouteParserTest {
    private fun fixture(name: String): String =
        javaClass.getResourceAsStream("/valhalla/$name.json")!!.readBytes().toString(Charsets.UTF_8)

    private fun ok(name: String): Route =
        (ValhallaRouteParser.parse(fixture(name)) as RouteResult.Ok).route

    private val regensburg = RoutePoint(49.0134, 12.1016)
    private val amberg = RoutePoint(49.4425, 11.8628)

    @Test
    fun realRouteRegensburgToAmbergHasTheExpectedTotals() {
        val route = ok("route-regensburg-amberg-de")
        assertEquals(69_221.0, route.distanceMeters, 5.0)
        assertEquals(2_681.9, route.durationSeconds, 0.5)
        assertEquals(11, route.maneuvers.size)
    }

    @Test
    fun routeLineStartsNearTheStartAndEndsNearTheDestination() {
        val route = ok("route-regensburg-amberg-de")
        assertTrue(route.shape.first().distanceTo(regensburg) < 500)
        assertTrue(route.shape.last().distanceTo(amberg) < 500)
        assertTrue(route.shape.size > 500)
    }

    @Test
    fun maneuverIndexesPointIntoTheShapeAndNeverGoBackwards() {
        val route = ok("route-regensburg-amberg-en")
        var last = -1
        for (m in route.maneuvers) {
            assertTrue(m.beginShapeIndex in route.shape.indices)
            assertTrue(m.endShapeIndex in route.shape.indices)
            assertTrue(m.beginShapeIndex >= last)
            assertTrue(m.endShapeIndex >= m.beginShapeIndex)
            last = m.beginShapeIndex
        }
        assertEquals(route.shape.lastIndex, route.maneuvers.last().beginShapeIndex)
    }

    @Test
    fun maneuverLengthsAddUpToTheTotal() {
        val route = ok("route-regensburg-amberg-de")
        assertEquals(route.distanceMeters, route.maneuvers.sumOf { it.lengthMeters }, 0.001)
        assertEquals(route.durationSeconds, route.maneuvers.sumOf { it.timeSeconds }, 0.001)
    }

    @Test
    fun germanAndEnglishAnswersCarryTheirOwnTexts() {
        val de = ok("route-regensburg-amberg-de").maneuvers
        val en = ok("route-regensburg-amberg-en").maneuvers
        assertTrue(de[1].instruction.contains("abbiegen"))
        assertTrue(en[1].instruction.contains("Turn"))
        assertTrue(de.first().verbalPost!!.contains("weiter der Route folgen"))
        assertTrue(en.first().verbalPost!!.contains("Continue"))
    }

    @Test
    fun theLastManeuverIsTheArrival() {
        val last = ok("route-regensburg-amberg-en").maneuvers.last()
        assertTrue(last.type in 4..6) // destination, destination right, destination left
        assertEquals(0.0, last.lengthMeters, 0.0)
    }

    @Test
    fun streetNamesAreTaken() {
        val m = ok("route-regensburg-amberg-de").maneuvers[1]
        assertTrue(m.streetNames.isNotEmpty())
    }

    @Test
    fun roundaboutExitCountAndTowardTextsAreTaken() {
        val ms = ok("route-regensburg-amberg-en").maneuvers
        assertEquals(2, ms.first { it.type == 26 }.roundaboutExitCount)
        assertEquals(0, ms.first { it.type == 1 }.roundaboutExitCount)
        assertTrue(ms.any { it.towardNames.contains("Schwandorf-Frohnberg") })
    }

    private val signRoute = """
        {"trip":{"units":"kilometers","legs":[{"shape":"_p~iF~ps|U_ulLnnqC_mqNvxq`@","maneuvers":[
          {"type":1,"instruction":"Drive.","street_names":["Hauptstrasse"],"length":1.0,"time":60,"begin_shape_index":0,"end_shape_index":1},
          {"type":20,"instruction":"Take exit 32 on the right onto A 93 toward Schwandorf.","street_names":["A 93"],
           "length":2.0,"time":90,"begin_shape_index":1,"end_shape_index":2,
           "sign":{"exit_number_elements":[{"text":"32"}],"exit_branch_elements":[{"text":"A 93"}],
                   "exit_toward_elements":[{"text":"Schwandorf"},{"text":"Weiden"}],"exit_name_elements":[{"text":"Regensburg-Ost"}]}},
          {"type":4,"instruction":"Arrive.","length":0.0,"time":0,"begin_shape_index":2,"end_shape_index":2}
        ]}]}}
    """.trimIndent()

    @Test
    fun exitSignElementsAreParsed() {
        val ms = (ValhallaRouteParser.parse(signRoute) as RouteResult.Ok).route.maneuvers
        val exit = ms[1]
        assertEquals("32", exit.exitNumber)
        assertEquals("A 93", exit.exitBranch)
        assertEquals("Regensburg-Ost", exit.exitName)
        assertEquals(listOf("Schwandorf", "Weiden"), exit.towardNames)
        assertEquals(ExitBadge("32", "Schwandorf"), ExitSigns.badgeOf(exit))
    }

    @Test
    fun maneuversWithoutSignHaveNoExitData() {
        val ms = (ValhallaRouteParser.parse(signRoute) as RouteResult.Ok).route.maneuvers
        assertEquals(null, ms[0].exitNumber)
        assertEquals(null, ms[0].exitBranch)
        assertEquals(null, ms[0].exitName)
        assertEquals(null, ExitSigns.badgeOf(ms[0]))
    }

    @Test
    fun realFixtureRampKeepsItsBranchWhenTheSignHasOne() {
        val ms = ok("route-regensburg-amberg-de").maneuvers
        assertEquals("A 93", ms.first { it.exitBranch != null }.exitBranch)
    }

    @Test
    fun errorAnswerFromValhallaMeansNoRoute() {
        val json = """{"error_code":171,"error":"No suitable edges near location","status_code":400,"status":"Bad Request"}"""
        assertEquals(RouteResult.NoRoute, ValhallaRouteParser.parse(json))
    }

    @Test
    fun errorEnvelopeOfTheNativeWrapperIsRead() {
        assertEquals(RouteResult.NoRoute, ValhallaRouteParser.parse("""{"code":442,"message":"No path could be found for input"}"""))
        val failed = ValhallaRouteParser.parse("""{"code":999,"message":"Something broke"}""")
        assertEquals(RouteResult.Failed("Something broke"), failed)
    }

    @Test
    fun codeIsReadFromTheExceptionMessage() {
        assertEquals(171, ValhallaRouteParser.codeFromMessage("ValhallaError(code=171, No suitable edges near location)"))
        assertEquals(null, ValhallaRouteParser.codeFromMessage("something else"))
        assertEquals(null, ValhallaRouteParser.codeFromMessage(null))
    }

    @Test
    fun garbageIsAFailureNotACrash() {
        assertTrue(ValhallaRouteParser.parse("not json") is RouteResult.Failed)
        assertTrue(ValhallaRouteParser.parse("{}") is RouteResult.Failed)
        assertTrue(ValhallaRouteParser.parse("""{"trip":{"legs":[]}}""") == RouteResult.NoRoute)
    }

    @Test
    fun theShortSpokenFormsAreParsedAndARouteWithoutThemStillParses() {
        val shape = Polyline.encode(listOf(RoutePoint(49.0, 12.0), RoutePoint(49.1, 12.0)))
        val json = """{"trip":{"units":"kilometers","legs":[{"shape":"$shape","maneuvers":[
          {"type":15,"instruction":"Turn left onto A Street.","verbal_transition_alert_instruction":"Turn left.",
           "verbal_succinct_transition_instruction":"Turn left.","verbal_pre_transition_instruction":"Turn left onto A Street, then turn right.",
           "verbal_multi_cue":true,"length":1.0,"time":10.0,"begin_shape_index":0,"end_shape_index":1},
          {"type":4,"instruction":"Arrive.","length":0.0,"time":0.0,"begin_shape_index":1,"end_shape_index":1}]}]}}"""
        val m = (ValhallaRouteParser.parse(json) as RouteResult.Ok).route.maneuvers
        assertEquals("Turn left.", m[0].verbalAlert)
        assertEquals("Turn left.", m[0].verbalSuccinct)
        assertTrue(m[0].verbalMultiCue)
        assertEquals(null, m[1].verbalAlert)
        assertEquals(null, m[1].verbalSuccinct)
        assertTrue(!m[1].verbalMultiCue)
    }

    @Test
    fun twoLegsAreJoinedWithoutDuplicatingTheSharedPoint() {
        val leg1 = Polyline.encode(listOf(RoutePoint(49.0, 12.0), RoutePoint(49.1, 12.0), RoutePoint(49.2, 12.0)))
        val leg2 = Polyline.encode(listOf(RoutePoint(49.2, 12.0), RoutePoint(49.3, 12.0)))
        val json = """{"trip":{"units":"kilometers","legs":[
          {"shape":"$leg1","maneuvers":[{"type":1,"instruction":"a","length":1.0,"time":10.0,"begin_shape_index":0,"end_shape_index":2}]},
          {"shape":"$leg2","maneuvers":[{"type":1,"instruction":"b","length":1.0,"time":10.0,"begin_shape_index":0,"end_shape_index":1},
                                        {"type":4,"instruction":"c","length":0.0,"time":0.0,"begin_shape_index":1,"end_shape_index":1}]}]}}"""
        val route = (ValhallaRouteParser.parse(json) as RouteResult.Ok).route
        assertEquals(4, route.shape.size)
        assertEquals(listOf(0, 2, 3), route.maneuvers.map { it.beginShapeIndex })
        assertEquals(2000.0, route.distanceMeters, 0.001)
    }

    @Test
    fun milesAreConvertedToMeters() {
        val shape = Polyline.encode(listOf(RoutePoint(49.0, 12.0), RoutePoint(49.1, 12.0)))
        val json = """{"trip":{"units":"miles","legs":[{"shape":"$shape","maneuvers":[
          {"type":1,"instruction":"a","length":1.0,"time":10.0,"begin_shape_index":0,"end_shape_index":1}]}]}}"""
        val route = (ValhallaRouteParser.parse(json) as RouteResult.Ok).route
        assertEquals(1609.344, route.distanceMeters, 0.001)
    }

    @Test
    fun requestAsksForTheLanguageAndAutoCosting() {
        val req = Json.parseToJsonElement(ValhallaRouteParser.requestJson(regensburg, amberg, NavLanguage.GERMAN)).jsonObject
        assertEquals("auto", req["costing"]!!.jsonPrimitive.content)
        assertEquals("de-DE", req["directions_options"]!!.jsonObject["language"]!!.jsonPrimitive.content)
        assertEquals("kilometers", req["directions_options"]!!.jsonObject["units"]!!.jsonPrimitive.content)
        val locations = req["locations"]!!.jsonArray
        assertEquals(2, locations.size)
        assertEquals(49.0134, locations[0].jsonObject["lat"]!!.jsonPrimitive.content.toDouble(), 1e-9)
        assertEquals(11.8628, locations[1].jsonObject["lon"]!!.jsonPrimitive.content.toDouble(), 1e-9)
    }

    @Test
    fun routePreferenceBalancedByDefaultShorterOnRequest() {
        val a = RoutePoint(49.0, 12.0)
        val b = RoutePoint(49.4, 11.8)
        val balanced = Json.parseToJsonElement(ValhallaRouteParser.requestJson(a, b, NavLanguage.GERMAN)).jsonObject
        assertEquals("0.3", balanced["costing_options"]!!.jsonObject["auto"]!!.jsonObject["use_distance"]!!.jsonPrimitive.content)
        val shorter = Json.parseToJsonElement(ValhallaRouteParser.requestJson(a, b, NavLanguage.GERMAN, null, RouteOptions(type = RouteType.SHORTEST))).jsonObject
        assertEquals("true", shorter["costing_options"]!!.jsonObject["auto"]!!.jsonObject["shortest"]!!.jsonPrimitive.content)
    }

    @Test
    fun headingIsOnTheStartLocationOnly() {
        val req = Json.parseToJsonElement(ValhallaRouteParser.requestJson(regensburg, amberg, NavLanguage.GERMAN, fromHeading = 271.6f)).jsonObject
        val locations = req["locations"]!!.jsonArray
        assertEquals("272", locations[0].jsonObject["heading"]!!.jsonPrimitive.content)
        assertEquals("45", locations[0].jsonObject["heading_tolerance"]!!.jsonPrimitive.content)
        assertTrue(locations[1].jsonObject["heading"] == null)
        assertTrue(locations[1].jsonObject["heading_tolerance"] == null)
        val wrapped = Json.parseToJsonElement(ValhallaRouteParser.requestJson(regensburg, amberg, NavLanguage.GERMAN, fromHeading = -10f)).jsonObject
        assertEquals("350", wrapped["locations"]!!.jsonArray[0].jsonObject["heading"]!!.jsonPrimitive.content)
    }

    @Test
    fun noHeadingWithoutOne() {
        val req = Json.parseToJsonElement(ValhallaRouteParser.requestJson(regensburg, amberg, NavLanguage.GERMAN)).jsonObject
        for (loc in req["locations"]!!.jsonArray) {
            assertTrue(loc.jsonObject["heading"] == null)
            assertTrue(loc.jsonObject["heading_tolerance"] == null)
        }
    }
}
