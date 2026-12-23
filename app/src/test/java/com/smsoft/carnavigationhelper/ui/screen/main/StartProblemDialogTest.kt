package com.smsoft.carnavigationhelper.ui.screen.main

import com.smsoft.carnavigationhelper.ui.screen.main.StartCountdownRules.StartProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartProblemDialogTest {
    @Test
    fun goHomeIsOfferedWhenTheCarIsElsewhereOrHasNoPositionAndHomeIsSet() {
        assertTrue(StartCountdownRules.goHomeOffered(StartProblem.ELSEWHERE, true))
        assertTrue(StartCountdownRules.goHomeOffered(StartProblem.NO_FIX, true))
        assertTrue(StartCountdownRules.goHomeOffered(StartProblem.LOCATION_FAILED, true))
    }

    @Test
    fun goHomeIsNotOfferedWithoutHomeOrWhenTheCarIsAlreadyAtHomeOrWork() {
        for (p in StartProblem.values()) assertFalse(p.name, StartCountdownRules.goHomeOffered(p, false))
        assertFalse(StartCountdownRules.goHomeOffered(StartProblem.NOT_SET, true))
        assertFalse(StartCountdownRules.goHomeOffered(StartProblem.TARGET_WORK_MISSING, true))   // at home
        assertFalse(StartCountdownRules.goHomeOffered(StartProblem.TARGET_HOME_MISSING, true))
        assertFalse(StartCountdownRules.goHomeOffered(null, true))
    }

    @Test
    fun theProblemDialogClosesAfterOneMinute() {
        assertEquals(60_000L, StartCountdownRules.PROBLEM_TIMEOUT_MS)
    }
}
