package com.smsoft.carnavigationhelper.service

import com.smsoft.carnavigationhelper.nav.NavError
import com.smsoft.carnavigationhelper.nav.NavigationState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CollapseRulesTest {
    @Test
    fun collapsesOnlyWithPermission() {
        assertEquals(CollapseRules.Decision.COLLAPSE, CollapseRules.decide(true))
        assertEquals(CollapseRules.Decision.ASK_PERMISSION, CollapseRules.decide(false))
    }

    @Test
    fun collapsesAfterPermissionScreenOnlyWhenPendingAndGranted() {
        assertTrue(CollapseRules.collapseAfterPermissionScreen(true, true))
        assertFalse(CollapseRules.collapseAfterPermissionScreen(true, false))
        assertFalse(CollapseRules.collapseAfterPermissionScreen(false, true))
        assertFalse(CollapseRules.collapseAfterPermissionScreen(false, false))
    }

    @Test
    fun buttonShowsOnStopOnlyWithPermissionAndNotWhileFinishing() {
        assertTrue(CollapseRules.showOnStop(true, false))
        assertFalse(CollapseRules.showOnStop(false, false))
        assertFalse(CollapseRules.showOnStop(true, true))
    }

    @Test
    fun buttonOfClosedAppGoesWhenNavigationEnds() {
        val error = NavigationState.Error(NavError.FAILED)
        assertTrue(CollapseRules.navigationActive(NavigationState.Routing))
        assertFalse(CollapseRules.navigationActive(NavigationState.Idle))
        assertFalse(CollapseRules.removeWhenNavigationEnded(true, NavigationState.Routing))
        assertTrue(CollapseRules.removeWhenNavigationEnded(true, NavigationState.Idle))
        assertTrue(CollapseRules.removeWhenNavigationEnded(true, NavigationState.Arrived))
        assertTrue(CollapseRules.removeWhenNavigationEnded(true, error))
        assertFalse(CollapseRules.removeWhenNavigationEnded(false, NavigationState.Idle))
    }
}
