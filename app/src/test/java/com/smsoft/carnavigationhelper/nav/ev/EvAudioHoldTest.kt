package com.smsoft.carnavigationhelper.nav.ev

import com.smsoft.carnavigationhelper.nav.NavError
import com.smsoft.carnavigationhelper.nav.NavigationState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EvAudioHoldTest {
    private val error = NavigationState.Error(NavError.FAILED, "x")

    @Test
    fun onlyDrivingALegHoldsTheKeepAlive() {
        assertTrue(EvAudioHold.active(EvPhase.NAVIGATING, NavigationState.Routing))
        assertTrue(EvAudioHold.active(EvPhase.NAVIGATING, NavigationState.Idle))
        for (phase in listOf(EvPhase.IDLE, EvPhase.PLANNING, EvPhase.NEEDS_SOC, EvPhase.PREVIEW, EvPhase.DONE)) {
            assertFalse(phase.toString(), EvAudioHold.active(phase, NavigationState.Routing))
        }
    }

    @Test
    fun theChargingStopDoesNotHoldIt() {
        assertFalse(EvAudioHold.active(EvPhase.AT_STOP, NavigationState.Arrived))
        assertFalse(EvAudioHold.active(EvPhase.AT_STOP, NavigationState.Idle))
    }

    @Test
    fun aNavigationErrorEndsTheHold() {
        assertFalse(EvAudioHold.active(EvPhase.NAVIGATING, error))
        // The next leg (or a retry) goes through Routing again and holds again
        assertTrue(EvAudioHold.active(EvPhase.NAVIGATING, NavigationState.Routing))
    }
}
