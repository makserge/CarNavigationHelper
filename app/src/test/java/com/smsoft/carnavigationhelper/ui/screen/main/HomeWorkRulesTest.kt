package com.smsoft.carnavigationhelper.ui.screen.main

import com.smsoft.carnavigationhelper.data.GeoPoint
import com.smsoft.carnavigationhelper.data.LocationType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeWorkRulesTest {
    private val home = GeoPoint(48.0, 11.0)
    private val work = GeoPoint(48.5, 11.5)

    @Test
    fun notSetPlacesNeverMatch() {
        assertEquals(LocationType.UNKNOWN, StartCountdownRules.locationType(0.0, 0.0, null, null))
        assertEquals(LocationType.UNKNOWN, StartCountdownRules.locationType(48.0, 11.0, null, null))
        assertEquals(LocationType.UNKNOWN, StartCountdownRules.locationType(0.0, 0.0, GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.0)))
    }

    @Test
    fun atHomeGoToWorkAndAtWorkGoHome() {
        assertEquals(LocationType.WORK, StartCountdownRules.locationType(48.001, 11.001, home, work))
        assertEquals(LocationType.HOME, StartCountdownRules.locationType(48.5, 11.5, home, work))
        assertEquals(LocationType.UNKNOWN, StartCountdownRules.locationType(50.0, 9.0, home, work))
    }

    @Test
    fun oneUnsetPlaceStillWorksForTheOther() {
        assertEquals(LocationType.HOME, StartCountdownRules.locationType(48.5, 11.5, null, work))
        assertEquals(LocationType.UNKNOWN, StartCountdownRules.locationType(48.0, 11.0, null, work))
    }

    @Test
    fun isSet() {
        assertFalse(StartCountdownRules.isSet(null))
        assertFalse(StartCountdownRules.isSet(GeoPoint(0.0, 0.0)))
        assertFalse(StartCountdownRules.isSet(GeoPoint(91.0, 0.0)))
        assertTrue(StartCountdownRules.isSet(home))
    }

    @Test
    fun startDialogShowsOnlyWhileTheAutomaticStartIsUnderWay() {
        val hidden = StartCountdownRules.Dialog.HIDDEN
        val countdown = StartCountdownRules.Dialog.COUNTDOWN
        // the countdown runs to a known route
        assertEquals(countdown, StartCountdownRules.dialog(true, LocationType.HOME, 10))
        assertEquals(countdown, StartCountdownRules.dialog(true, LocationType.WORK, 3))
        // the position is not known yet: the dialog waits for it
        val waiting = StartCountdownRules.Dialog.WAITING
        assertEquals(waiting, StartCountdownRules.dialog(true, LocationType.UNKNOWN, 10))
        // cancelled (a touch, "Cancel", another screen) or run out: the dialog goes
        assertEquals(hidden, StartCountdownRules.dialog(false, LocationType.HOME, 10))
        // the route is known but the timer has not started yet: still waiting
        assertEquals(waiting, StartCountdownRules.dialog(true, LocationType.HOME, 0))
        // automatic start switched off (0 seconds): no dialog
        assertEquals(hidden, StartCountdownRules.dialog(true, LocationType.UNKNOWN, 0, null, autoStartEnabled = false))
        // a problem is always shown, also after a cancel
        val problem = StartCountdownRules.StartProblem.NO_FIX
        assertEquals(StartCountdownRules.Dialog.PROBLEM, StartCountdownRules.dialog(false, LocationType.UNKNOWN, 0, problem, false))
    }

    @Test
    fun progressBarEmptiesWithTheSecondsThatAreLeft() {
        assertEquals(1f, StartCountdownRules.progress(10, 10), 0.0001f)
        assertEquals(0.7f, StartCountdownRules.progress(7, 10), 0.0001f)
        assertEquals(0f, StartCountdownRules.progress(0, 10), 0.0001f)
        // never outside the bar, and no division by zero without a running timer
        assertEquals(1f, StartCountdownRules.progress(12, 10), 0.0001f)
        assertEquals(0f, StartCountdownRules.progress(-1, 10), 0.0001f)
        assertEquals(0f, StartCountdownRules.progress(5, 0), 0.0001f)
        var last = 1f
        for (left in 9 downTo 0) {
            val p = StartCountdownRules.progress(left, 10)
            assertTrue(p < last)
            last = p
        }
    }
}
