package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MapZoomRulesTest {
    @Test
    fun zoomStepIsOneLevelAndStaysInRange() {
        assertEquals(15.0, NavUiLogic.steppedZoom(14.0, 1), 0.0)
        assertEquals(13.0, NavUiLogic.steppedZoom(14.0, -1), 0.0)
        assertEquals(NavUiLogic.MAP_ZOOM_MAX, NavUiLogic.steppedZoom(19.0, 1), 0.0)
        assertEquals(NavUiLogic.MAP_ZOOM_MIN, NavUiLogic.steppedZoom(2.5, -1), 0.0)
    }

    @Test
    fun zoomButtonDismissalIsNotAUserPan() {
        val until = 10_000L + NavUiLogic.PROGRAMMATIC_WINDOW_MS
        // Right after a zoom button press: no return logic
        assertFalse(NavUiLogic.dismissIsUserPan(true, 10_500L, until))
        // A real pan later while navigating: the 8 second return starts
        assertTrue(NavUiLogic.dismissIsUserPan(true, until + 1, until))
        // Not navigating: nothing to return to
        assertFalse(NavUiLogic.dismissIsUserPan(false, until + 1, until))
        // No zoom press at all
        assertTrue(NavUiLogic.dismissIsUserPan(true, 5L, 0L))
    }
}
