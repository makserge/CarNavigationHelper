package com.smsoft.carnavigationhelper.data.maps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeeklyUpdateCheckTest {
    private val week = WeeklyUpdateCheck.INTERVAL_MS
    private val t0 = 1_700_000_000_000L

    @Test fun neverCheckedIsDue() {
        assertTrue(WeeklyUpdateCheck.due(t0, null))
        assertTrue(WeeklyUpdateCheck.due(t0, 0L))
    }

    @Test fun notDueWithinAWeek() {
        assertFalse(WeeklyUpdateCheck.due(t0 + week - 1, t0))
        assertFalse(WeeklyUpdateCheck.due(t0, t0))
    }

    @Test fun dueAfterAWeek() {
        assertTrue(WeeklyUpdateCheck.due(t0 + week, t0))
        assertTrue(WeeklyUpdateCheck.due(t0 + 30 * 24 * 3_600_000L, t0))
    }

    @Test fun clockGoingBackIsDue() {
        assertTrue(WeeklyUpdateCheck.due(t0 - 1, t0))
        assertTrue(WeeklyUpdateCheck.due(t0 - 10 * week, t0))
    }

    @Test fun noNetworkNeverRuns() {
        assertFalse(WeeklyUpdateCheck.shouldRun(t0, null, networkEligible = false))
        assertTrue(WeeklyUpdateCheck.shouldRun(t0, null, networkEligible = true))
        assertFalse(WeeklyUpdateCheck.shouldRun(t0 + 1, t0, networkEligible = true))
    }

    @Test fun timeIsStoredOnlyWhenTheAddOnAnswered() {
        assertEquals(t0, WeeklyUpdateCheck.timeToStore(t0, reachable = true))
        assertNull(WeeklyUpdateCheck.timeToStore(t0, reachable = false))
    }
}
