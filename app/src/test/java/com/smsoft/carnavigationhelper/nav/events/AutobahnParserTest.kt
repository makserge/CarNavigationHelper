package com.smsoft.carnavigationhelper.nav.events

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutobahnParserTest {

    private val roadworks = RoadEventType.ROADWORKS

    @Test
    fun parsesNumbersAndStringsAlike() {
        val body = """
            {"roadworks":[
              {"identifier":"a1","title":"A93 AS Test","subtitle":"Baustelle","description":["Zeile 1","Zeile 2"],
               "coordinate":{"lat":"49.123","long":"12.5"},"isBlocked":"false","future":false},
              {"identifier":"a2","title":"B","subtitle":"","description":[],
               "coordinate":{"lat":48.5,"long":11.25},"isBlocked":true,"future":"true"}
            ]}
        """
        val events = AutobahnParser.parse(body, roadworks)!!
        assertEquals(2, events.size)
        assertEquals("a1", events[0].identifier)
        assertEquals(49.123, events[0].lat, 1e-9)
        assertEquals(12.5, events[0].lon, 1e-9)
        assertEquals(listOf("Zeile 1", "Zeile 2"), events[0].description)
        assertEquals(RoadEventType.ROADWORKS, events[0].type)
        assertEquals(48.5, events[1].lat, 1e-9)
        assertEquals(11.25, events[1].lon, 1e-9)
    }

    @Test
    fun blockedAndFutureFlagsAcceptBooleansAndStrings() {
        val body = """
            {"closure":[
              {"identifier":"1","coordinate":{"lat":"1","long":"1"},"isBlocked":"true","future":"false"},
              {"identifier":"2","coordinate":{"lat":"1","long":"1"},"isBlocked":false,"future":true},
              {"identifier":"3","coordinate":{"lat":"1","long":"1"}},
              {"identifier":"4","coordinate":{"lat":"1","long":"1"},"isBlocked":null,"future":"maybe"}
            ]}
        """
        val e = AutobahnParser.parse(body, RoadEventType.CLOSURE)!!
        assertEquals(listOf(true, false, false, false), e.map { it.blocked })
        assertEquals(listOf(false, true, false, false), e.map { it.future })
    }

    @Test
    fun itemsWithoutUsableCoordinateAreSkipped() {
        val body = """
            {"warning":[
              {"identifier":"no-coordinate"},
              {"identifier":"empty","coordinate":{}},
              {"identifier":"half","coordinate":{"lat":"49.0"}},
              {"identifier":"text","coordinate":{"lat":"abc","long":"def"}},
              {"identifier":"null","coordinate":{"lat":null,"long":null}},
              {"identifier":"range","coordinate":{"lat":"95","long":"11"}},
              {"identifier":"coordinate-not-object","coordinate":"49,11"},
              {"identifier":"ok","coordinate":{"lat":"49.5","long":"11.5"}}
            ]}
        """
        val e = AutobahnParser.parse(body, RoadEventType.WARNING)!!
        assertEquals(listOf("ok"), e.map { it.identifier })
    }

    @Test
    fun missingFieldsDoNotCrash() {
        val body = """{"roadworks":[{"coordinate":{"lat":49.0,"long":11.0}}, 5, "x", null, [], {"title":7}]}"""
        val e = AutobahnParser.parse(body, roadworks)!!
        assertEquals(1, e.size)
        assertEquals("", e[0].title)
        assertEquals(emptyList<String>(), e[0].description)
        // An item without identifier still gets a stable one
        assertTrue(e[0].identifier.isNotEmpty())
        assertEquals(e[0].identifier, AutobahnParser.parse(body, roadworks)!![0].identifier)
    }

    @Test
    fun descriptionMayBeASingleText() {
        val body = """{"roadworks":[{"identifier":"d","description":"only","coordinate":{"lat":1,"long":2}}]}"""
        assertEquals(listOf("only"), AutobahnParser.parse(body, roadworks)!![0].description)
    }

    @Test
    fun emptyArraysAndMissingKeysGiveEmptyLists() {
        assertEquals(emptyList<RoadEvent>(), AutobahnParser.parse("""{"roadworks":[]}""", roadworks))
        assertEquals(emptyList<RoadEvent>(), AutobahnParser.parse("{}", roadworks))
        assertEquals(emptyList<RoadEvent>(), AutobahnParser.parse("""{"warning":[]}""", roadworks))
        assertEquals(emptyList<RoadEvent>(), AutobahnParser.parse("""{"roadworks":null}""", roadworks))
        assertEquals(emptyList<RoadEvent>(), AutobahnParser.parse("""{"roadworks":"none"}""", roadworks))
    }

    @Test
    fun garbageGivesNull() {
        assertNull(AutobahnParser.parse("", roadworks))
        assertNull(AutobahnParser.parse("not json at all", roadworks))
        assertNull(AutobahnParser.parse("<html>502</html>", roadworks))
        assertNull(AutobahnParser.parse("[]", roadworks))
        assertNull(AutobahnParser.parse("42", roadworks))
        assertNull(AutobahnParser.parse("{\"roadworks\":[", roadworks))
    }

    @Test
    fun requestUrlHasRoadAndService() {
        assertEquals(
            "https://verkehr.autobahn.de/o/autobahn/A93/services/roadworks",
            AutobahnParser.requestUrl("A93", RoadEventType.ROADWORKS)
        )
        assertEquals(
            "https://example.org/A6/services/closure",
            AutobahnParser.requestUrl("A6", RoadEventType.CLOSURE, "https://example.org/")
        )
        assertEquals(setOf("roadworks", "warning", "closure"), RoadEventType.entries.map { it.path }.toSet())
    }

    @Test
    fun parsedEventIsNotNullForTypicalItem() {
        val body = """{"roadworks":[{"identifier":"x","coordinate":{"lat":"49.0","long":"11.0"},"display_type":"ROADWORKS"}]}"""
        val e = AutobahnParser.parse(body, roadworks)!!.single()
        assertNotNull(e)
        assertFalse(e.blocked)
        assertFalse(e.future)
    }
}
