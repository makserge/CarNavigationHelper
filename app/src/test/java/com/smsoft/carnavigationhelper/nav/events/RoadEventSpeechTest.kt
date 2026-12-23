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
    fun theWarningOfAnEventThatComesIntoRangeSoonIsKnownAheadWordForWord() {
        val a = RoadEventAnnouncer()
        val events = listOf(routeEvent("e1", 10_000.0), routeEvent("e2", 30_000.0, RoadEventType.CLOSURE))
        // 9 km ahead: too far to render yet
        assertEquals(emptyList<String>(), a.upcomingTexts(events, 1_000.0, NavLanguage.ENGLISH))
        // 7 km ahead (2 km outside the 5 km range): the text it will be announced with
        val ahead = a.upcomingTexts(events, 3_000.0, NavLanguage.ENGLISH)
        assertEquals(listOf("Roadworks in 5 kilometers"), ahead)
        assertEquals(listOf("Baustelle in 5 Kilometern"), a.upcomingTexts(events, 3_000.0, NavLanguage.GERMAN))
        // A second later it is in range: what is spoken is the prefetched text (the distance is rounded)
        assertEquals(ahead.single(), a.next(events, 5_020.0, NavLanguage.ENGLISH))
        // In range or spoken: nothing more to render ahead for it
        assertEquals(emptyList<String>(), a.upcomingTexts(events, 5_020.0, NavLanguage.ENGLISH))
        assertEquals(listOf("Road closure in 5 kilometers"), a.upcomingTexts(events, 23_000.0, NavLanguage.ENGLISH))
    }

    @Test
    fun twoEventsOfTheSameKindAheadGiveOneTextToRender() {
        val a = RoadEventAnnouncer()
        val events = listOf(routeEvent("e1", 6_000.0), routeEvent("e2", 7_000.0), routeEvent("e3", 7_500.0, RoadEventType.WARNING))
        assertEquals(listOf("Roadworks in 5 kilometers", "Traffic warning in 5 kilometers"), a.upcomingTexts(events, 0.0, NavLanguage.ENGLISH))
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
