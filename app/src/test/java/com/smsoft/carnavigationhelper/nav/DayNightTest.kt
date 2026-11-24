package com.smsoft.carnavigationhelper.nav

import java.time.ZoneOffset
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DayNightTest {
    private val regensburg = RoutePoint(49.02, 12.10)

    private fun utc(y: Int, mo: Int, d: Int, h: Int, mi: Int = 0): Long =
        ZonedDateTime.of(y, mo, d, h, mi, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()

    private fun elevation(ms: Long, p: RoutePoint = regensburg) = DayNight.sunElevationDeg(ms, p.lat, p.lon)

    @Test
    fun sunElevationMatchesTheAlmanac() {
        // equinox, noon on the equator at Greenwich: the sun is almost overhead
        assertTrue(elevation(utc(2026, 3, 20, 12, 7), RoutePoint(0.0, 0.0)) > 88.0)
        // Regensburg on 18 November 2026: sunrise about 06:24 UTC, sunset about 15:25 UTC (sun 0.8 degrees below
        // the horizon then), about 22 degrees at noon
        assertEquals(-0.8, elevation(utc(2026, 11, 18, 6, 24)), 1.0)
        assertEquals(-0.8, elevation(utc(2026, 11, 18, 15, 25)), 1.0)
        assertEquals(21.7, elevation(utc(2026, 11, 18, 10, 57)), 1.0)
        // midsummer: sunrise about 03:06 UTC, sunset about 19:18 UTC, about 64 degrees at noon
        assertEquals(-0.8, elevation(utc(2026, 6, 21, 3, 6)), 1.0)
        assertEquals(-0.8, elevation(utc(2026, 6, 21, 19, 18)), 1.0)
        assertEquals(64.4, elevation(utc(2026, 6, 21, 11, 13)), 1.0)
        // midnight is deep night in November, and only just night in June
        assertTrue(elevation(utc(2026, 11, 18, 23)) < -50.0)
        assertTrue(elevation(utc(2026, 6, 21, 23)) in -19.0..-15.0)
        // the same moment further east is later in the day
        assertTrue(elevation(utc(2026, 11, 18, 14), RoutePoint(49.0, 30.0)) < elevation(utc(2026, 11, 18, 14)))
    }

    @Test
    fun automaticSwitchesAboutTwentyMinutesAfterSunsetAndBeforeSunrise() {
        fun night(h: Int, mi: Int) = DayNight.sunNight(utc(2026, 11, 18, h, mi), regensburg.lat, regensburg.lon)
        assertFalse(night(12, 0))
        assertFalse(night(15, 25)) // sunset: still day colours
        assertFalse(night(15, 35))
        assertTrue(night(15, 55)) // half an hour later: night
        assertTrue(night(20, 0))
        assertTrue(night(3, 0))
        assertTrue(night(5, 55)) // half an hour before sunrise: still night
        assertFalse(night(6, 15))
        assertFalse(night(6, 24))
        // the switch itself is 10 to 30 minutes after sunset
        var switched = -1
        for (minute in 0..60) {
            if (switched < 0 && DayNight.sunNight(utc(2026, 11, 18, 15, 25) + minute * 60_000L, regensburg.lat, regensburg.lon)) switched = minute
        }
        assertTrue("switched $switched min after sunset", switched in 10..30)
        // midsummer in the far north: the sun never goes below the threshold, it stays day
        assertFalse(DayNight.sunNight(utc(2026, 6, 21, 23), 78.2, 15.6))
        // and midwinter there: night at noon
        assertTrue(DayNight.sunNight(utc(2026, 12, 21, 11), 78.2, 15.6))
    }

    @Test
    fun noFlickerAroundTheThreshold() {
        // minute by minute through the evening and the morning, with the last result fed back: one switch each
        for ((start, expectNight) in listOf(utc(2026, 11, 18, 14, 0) to true, utc(2026, 11, 18, 5, 0) to false)) {
            var previous: Boolean? = null
            var changes = 0
            for (minute in 0..180) {
                val now = DayNight.sunNight(start + minute * 60_000L, regensburg.lat, regensburg.lon, previous)
                if (previous != null && now != previous) changes++
                previous = now
            }
            assertEquals(1, changes)
            assertEquals(expectNight, previous)
        }
        // right at the threshold the last result is kept, whichever it was
        var at = utc(2026, 11, 18, 15, 25)
        while (DayNight.sunElevationDeg(at, regensburg.lat, regensburg.lon) > DayNight.NIGHT_ELEVATION_DEG) at += 10_000L
        assertTrue(DayNight.sunNight(at, regensburg.lat, regensburg.lon, previous = true))
        assertFalse(DayNight.sunNight(at, regensburg.lat, regensburg.lon, previous = false))
        assertTrue(DayNight.sunNight(at, regensburg.lat, regensburg.lon, previous = null))
        // a position that jumps a few kilometres (GPS, driving) at that moment does not flip it back either
        assertFalse(DayNight.sunNight(at, regensburg.lat + 0.05, regensburg.lon - 0.05, previous = false))
        assertTrue(DayNight.sunNight(at, regensburg.lat - 0.05, regensburg.lon + 0.05, previous = true))
        // the hysteresis is a few minutes, not more
        assertTrue(DayNight.sunNight(at + 10 * 60_000L, regensburg.lat, regensburg.lon, previous = false))
    }

    @Test
    fun theSettingDecides() {
        val noon = utc(2026, 11, 18, 11)
        val midnight = utc(2026, 11, 18, 23)
        // Day and Night are fixed, with or without a position
        assertEquals(false, DayNight.night(ColourMode.DAY, regensburg, midnight))
        assertEquals(false, DayNight.night(ColourMode.DAY, null, midnight))
        assertEquals(true, DayNight.night(ColourMode.NIGHT, regensburg, noon))
        assertEquals(true, DayNight.night(ColourMode.NIGHT, null, noon))
        // Automatic: by the sun at the position
        assertEquals(false, DayNight.night(ColourMode.AUTO, regensburg, noon))
        assertEquals(true, DayNight.night(ColourMode.AUTO, regensburg, midnight))
        // no position at all: undecided, the caller takes the system theme
        assertNull(DayNight.night(ColourMode.AUTO, null, noon))
        // the other side of the world at the same moment
        assertEquals(true, DayNight.night(ColourMode.AUTO, RoutePoint(-36.85, 174.76), noon))
        // tags of the setting
        assertEquals(ColourMode.AUTO, ColourMode.fromTag(null))
        assertEquals(ColourMode.AUTO, ColourMode.fromTag("x"))
        assertEquals(ColourMode.DAY, ColourMode.fromTag("day"))
        assertEquals(ColourMode.NIGHT, ColourMode.fromTag("night"))
        assertEquals(listOf("auto", "day", "night"), ColourMode.entries.map { it.tag })
    }
}
