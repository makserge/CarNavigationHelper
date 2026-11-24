package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.NavLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RoadEventSpeechTest {

    @Test
    fun englishTexts() {
        assertEquals("Roadworks in 5 kilometers", RoadEventPhrases.text(RoadEventType.ROADWORKS, 5000.0, NavLanguage.ENGLISH))
        assertEquals("Traffic warning in 500 meters", RoadEventPhrases.text(RoadEventType.WARNING, 500.0, NavLanguage.ENGLISH))
        assertEquals("Road closure in 2 kilometers", RoadEventPhrases.text(RoadEventType.CLOSURE, 2000.0, NavLanguage.ENGLISH))
        assertEquals("Road closure ahead", RoadEventPhrases.text(RoadEventType.CLOSURE, 40.0, NavLanguage.ENGLISH))
    }

    @Test
    fun germanTexts() {
        assertEquals("Baustelle in 5 Kilometern", RoadEventPhrases.text(RoadEventType.ROADWORKS, 5000.0, NavLanguage.GERMAN))
        assertEquals("Verkehrswarnung in 500 Metern", RoadEventPhrases.text(RoadEventType.WARNING, 500.0, NavLanguage.GERMAN))
        assertEquals("Sperrung in 2 Kilometern", RoadEventPhrases.text(RoadEventType.CLOSURE, 2000.0, NavLanguage.GERMAN))
        assertEquals("Sperrung voraus", RoadEventPhrases.text(RoadEventType.CLOSURE, 40.0, NavLanguage.GERMAN))
    }

    private fun routeEvent(id: String, along: Double, type: RoadEventType = RoadEventType.ROADWORKS) =
        RouteEvent(RoadEvent(id, type, id, "", emptyList(), 0.0, 0.0, false, false), along, 0.0)

    @Test
    fun announcesEachEventOnceWhenWithin5Km() {
        val a = RoadEventAnnouncer()
        val events = listOf(routeEvent("e1", 10_000.0), routeEvent("e2", 14_000.0, RoadEventType.CLOSURE))
        assertNull(a.next(events, 4_000.0, NavLanguage.ENGLISH)) // 6 km ahead
        assertEquals("Roadworks in 5 kilometers", a.next(events, 5_000.0, NavLanguage.ENGLISH))
        assertNull(a.next(events, 5_100.0, NavLanguage.ENGLISH)) // spoken already, e2 is 8.9 km ahead
        assertEquals("Road closure in 5 kilometers", a.next(events, 9_000.0, NavLanguage.ENGLISH))
        assertNull(a.next(events, 9_500.0, NavLanguage.ENGLISH))
    }

    @Test
    fun oneTextPerCallNearestFirstAndNothingBehind() {
        val a = RoadEventAnnouncer()
        val events = listOf(routeEvent("e1", 500.0), routeEvent("e2", 2_000.0, RoadEventType.WARNING))
        assertEquals("Roadworks in 500 meters", a.next(events, 0.0, NavLanguage.ENGLISH))
        assertEquals("Traffic warning in 2 kilometers", a.next(events, 0.0, NavLanguage.ENGLISH))
        assertNull(a.next(events, 0.0, NavLanguage.ENGLISH))
        a.reset()
        assertNull(a.next(events, 3_000.0, NavLanguage.ENGLISH)) // both behind
    }
}
