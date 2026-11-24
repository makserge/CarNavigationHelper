package com.smsoft.carnavigationhelper.service

import com.smsoft.carnavigationhelper.nav.NavError
import com.smsoft.carnavigationhelper.nav.NavigationState
import com.smsoft.carnavigationhelper.nav.ev.EvPhase
import com.smsoft.carnavigationhelper.ui.screen.main.StartCountdownRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationServiceRulesTest {
    private val error = NavigationState.Error(NavError.FAILED)

    @Test
    fun serviceRunsWhileRoutingOrNavigatingOrAnEvLegDrives() {
        assertTrue(NavigationServiceRules.serviceWanted(NavigationState.Routing, EvPhase.IDLE))
        assertTrue(NavigationServiceRules.serviceWanted(NavigationState.Idle, EvPhase.NAVIGATING))
        assertFalse(NavigationServiceRules.serviceWanted(NavigationState.Idle, EvPhase.IDLE))
        assertFalse(NavigationServiceRules.serviceWanted(NavigationState.Arrived, EvPhase.AT_STOP))
        assertFalse(NavigationServiceRules.serviceWanted(error, EvPhase.IDLE))
    }

    @Test
    fun screenStaysOnOnlyWhileActiveAndAllowed() {
        assertTrue(NavigationServiceRules.keepScreenOn(NavigationState.Routing, true))
        assertFalse(NavigationServiceRules.keepScreenOn(NavigationState.Routing, false))
        assertFalse(NavigationServiceRules.keepScreenOn(NavigationState.Idle, true))
        assertFalse(NavigationServiceRules.keepScreenOn(NavigationState.Arrived, true))
        assertFalse(NavigationServiceRules.keepScreenOn(error, true))
    }

    @Test
    fun longPressNeedsConfirmationOnlyOverARunningRoute() {
        assertTrue(NavigationServiceRules.routeNeedsConfirmToReplace(NavigationState.Routing, EvPhase.IDLE))
        assertTrue(NavigationServiceRules.routeNeedsConfirmToReplace(NavigationState.Arrived, EvPhase.AT_STOP))
        assertFalse(NavigationServiceRules.routeNeedsConfirmToReplace(NavigationState.Idle, EvPhase.PREVIEW))
        assertFalse(NavigationServiceRules.routeNeedsConfirmToReplace(error, EvPhase.IDLE))
    }

    @Test
    fun foregroundTypeFollowsPermissionsAndApi() {
        assertEquals(0, NavigationServiceRules.foregroundType(28, false, false))
        assertEquals(8 or 16, NavigationServiceRules.foregroundType(34, true, true))
        assertEquals(8, NavigationServiceRules.foregroundType(34, true, false))
        // Android 14+ throws without the location permission: do not start
        assertNull(NavigationServiceRules.foregroundType(34, false, true))
        assertEquals(8, NavigationServiceRules.foregroundType(30, true, false))
    }

    @Test
    fun hiddenCountdownMayNotRunOverANavigation() {
        assertTrue(StartCountdownRules.allowed(NavigationState.Idle, false))
        assertFalse(StartCountdownRules.allowed(NavigationState.Idle, true))
        assertFalse(StartCountdownRules.allowed(NavigationState.Routing, false))
        assertFalse(StartCountdownRules.allowed(NavigationState.Arrived, false))
        assertFalse(StartCountdownRules.allowed(error, false))
    }
}
