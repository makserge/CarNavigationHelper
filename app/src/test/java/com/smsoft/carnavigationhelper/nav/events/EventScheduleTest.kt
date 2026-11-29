package com.smsoft.carnavigationhelper.nav.events

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Time windows, limits and kinds read from the German description text; fixtures of 2026-11-26. */
class EventScheduleTest {
    private fun at(iso: String) = RoadDataFixtures.berlin("$iso[Europe/Berlin]")

    private val now = at("2026-11-26T09:45:00+01:00")
    private val works = RoadDataFixtures.events("autobahn/short_term_windows_roadworks.json", RoadEventType.ROADWORKS)

    private fun withText(part: String) = works.first { e -> e.description.any { it.contains(part) } }

    @Test
    fun aWindowLaterTodayIsInactiveNowAndActiveInsideIt() {
        val e = withText("26.11.26 von 12:00 bis 16:00 Uhr")
        assertFalse(e.future)
        assertEquals(80, e.maxSpeedKmh)
        assertFalse(EventSchedule.activeAt(e, now))
        assertTrue(EventSchedule.activeAt(e, at("2026-11-26T12:30:00+01:00")))
        // 15 minutes of lead
        assertTrue(EventSchedule.activeAt(e, at("2026-11-26T11:50:00+01:00")))
        assertFalse(EventSchedule.activeAt(e, at("2026-11-26T16:01:00+01:00")))
    }

    @Test
    fun aNightWindowOverMidnightIsInactiveNowAndActiveInTheNight() {
        val e = withText("26.11.26 21:00 bis zum 27.11.26 05:00 Uhr")
        assertFalse(EventSchedule.activeAt(e, now))
        assertTrue(EventSchedule.activeAt(e, at("2026-11-26T23:00:00+01:00")))
        assertTrue(EventSchedule.activeAt(e, at("2026-11-27T04:30:00+01:00")))
        assertFalse(EventSchedule.activeAt(e, at("2026-11-27T05:30:00+01:00")))
        // five nights in one text, with their own limit
        val five = withText("27.11.26 21:00 bis zum 28.11.26 05:00")
        assertEquals(5, five.windows.size)
        assertEquals(60, five.maxSpeedKmh)
    }

    @Test
    fun tomorrowsWindowIsInactiveToday() {
        val tomorrow = works.filter { !it.future && it.description.any { l -> l.contains("27.11.26 von 07:00 bis 13:00 Uhr") } }
        assertTrue(tomorrow.isNotEmpty())
        assertTrue(tomorrow.none { EventSchedule.activeAt(it, now) })
        assertTrue(tomorrow.all { EventSchedule.activeAt(it, at("2026-11-27T08:00:00+01:00")) })
    }

    @Test
    fun theLongInspectionDriveIsActiveNowWithItsLimitAndLength() {
        val e = withText("Inspektionsfahrt")
        assertTrue(EventSchedule.activeAt(e, now))
        assertEquals(80, e.maxSpeedKmh)
        assertEquals(12_600.0, EventSchedule.lengthMeters(e.description)!!, 1.0)
        assertTrue(e.moving)
    }

    @Test
    fun aPhaseWithBeginAndEndIsOneWindowAndFutureWorksNeverCount() {
        val phase = works.first { it.displayType == "ROADWORKS" && it.description.any { l -> l.startsWith("Beginn: 11.11.26") } }
        assertEquals(1, phase.windows.size)
        assertTrue(EventSchedule.activeAt(phase, now))
        assertFalse(EventSchedule.activeAt(phase, at("2027-01-13T10:00:00+01:00")))
        assertFalse(EventSchedule.activeAt(works.first { it.future }, now))
    }

    @Test
    fun weeklyWindowsAndMidnightEnd() {
        val lines = listOf(
            "Jeden Montag, Dienstag zwischen dem 23.11.26 und dem 04.12.26 von 07:00 bis 16:00 Uhr.",
            "05.12.26 von 18:00 bis 24:00 Uhr",
        )
        val w = EventSchedule.windows(lines)
        // Monday and Tuesday of two weeks = 4 days, plus the 5th
        assertEquals(5, w.size)
        assertEquals(at("2026-12-06T00:00:00+01:00"), w.last().endMs)
        assertTrue(EventSchedule.windows(listOf("nothing here")).isEmpty())
    }

    @Test
    fun rampsAreRecognisedByTypeSubtitleAndShortLengthWithoutDirection() {
        assertTrue(EventSchedule.isRamp("CLOSURE_ENTRY_EXIT", " Passau -> Nuernberg", 4000.0))
        assertTrue(EventSchedule.isRamp("ROADWORKS", " AS Aicha vorm Wald (aus Richtung Stierwaid) nach A3", 500.0))
        assertTrue(EventSchedule.isRamp("ROADWORKS", " AS Pforzheim-Nord (aus Richtung Am Waisenrain)", 58.0))
        assertTrue(EventSchedule.isRamp("ROADWORKS", " Ausfahrt Mitte", 300.0))
        assertFalse(EventSchedule.isRamp("ROADWORKS", " Passau -> Nuernberg", 300.0))
        assertFalse(EventSchedule.isRamp("ROADWORKS", " Passau -> Nuernberg", 4000.0))
        assertFalse(EventSchedule.isRamp("WARNING", "", 0.0))
    }

    @Test
    fun movingCrewsAreRecognisedByLengthOfShortTermWorksAndByWords() {
        assertTrue(EventSchedule.isMoving("SHORT_TERM_ROADWORKS", 5000.0, emptyList()))
        assertFalse(EventSchedule.isMoving("ROADWORKS", 5000.0, emptyList()))
        assertTrue(EventSchedule.isMoving("ROADWORKS", 100.0, listOf("A1 - Wanderbaustelle")))
        assertTrue(EventSchedule.isMoving("ROADWORKS", 100.0, listOf("Grünpflege")))
        assertFalse(EventSchedule.isMoving("SHORT_TERM_ROADWORKS", 300.0, listOf("Bauwerksarbeiten")))
        assertNull(EventSchedule.maxSpeedKmh(listOf("Länge: 1 km")))
    }
}
