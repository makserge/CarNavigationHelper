package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FreeDriveDetectorTest {
    @Test
    fun standingCarIsNotDrivingAndUnknownSpeedCountsAsStanding() {
        val d = FreeDriveDetector()
        assertFalse(d.update(0f, 0L))
        assertFalse(d.update(null, 1_000L))
        assertFalse(d.update(1.3f, 2_000L))   // just under 5 km/h
    }

    @Test
    fun switchesOnAtOnceAndStaysOnThroughAShortStop() {
        val d = FreeDriveDetector()
        assertTrue(d.update(1.4f, 0L))
        // a red light: below the off speed, but not for 30 s yet
        assertTrue(d.update(0f, 1_000L))
        assertTrue(d.update(0f, 20_000L))
        assertTrue(d.update(0f, 30_999L))
        // moving again resets the stop timer
        assertTrue(d.update(2f, 31_000L))
        assertTrue(d.update(0f, 40_000L))
        assertTrue(d.update(0f, 69_000L))
        assertFalse(d.update(0f, 70_001L))
    }

    @Test
    fun slowCrawlAboveTheOffSpeedKeepsItOn() {
        val d = FreeDriveDetector()
        assertTrue(d.update(10f, 0L))
        for (t in 1..120) assertTrue(d.update(1.5f, t * 1_000L))
    }

    @Test
    fun resetGoesBackToStanding() {
        val d = FreeDriveDetector()
        assertTrue(d.update(15f, 0L))
        d.reset()
        assertFalse(d.driving)
        assertFalse(d.update(1.3f, 1_000L))
    }
}
