package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SongInformerWidthTest {
    @Test
    fun noTripIsHalfTheScreen() {
        assertEquals(455f, SongInformerWidth.compute(false, 910f), 0.001f)
        assertEquals(205.5f, SongInformerWidth.compute(false, 411f), 0.001f)
    }

    @Test
    fun noTripIsLimitedByTheRoom() {
        assertEquals(300f, SongInformerWidth.compute(false, 910f, availableIdleDp = 300f), 0.001f)
    }

    @Test
    fun tripTakesAllTheRoomTheTripElementsLeave() {
        assertEquals(620f, SongInformerWidth.compute(true, 910f, availableTripDp = 620f), 0.001f)
        // wider than half: that is the point of the rule
        assertTrue(SongInformerWidth.compute(true, 910f, availableTripDp = 620f) > SongInformerWidth.compute(false, 910f))
        // the idle room does not limit a trip
        assertEquals(620f, SongInformerWidth.compute(true, 910f, availableTripDp = 620f, availableIdleDp = 100f), 0.001f)
    }

    @Test
    fun belowTheMinimumOrWithoutRoomItIsHidden() {
        assertEquals(0f, SongInformerWidth.compute(true, 910f, availableTripDp = 100f, minDp = 140f), 0.001f)
        assertEquals(0f, SongInformerWidth.compute(true, 910f, availableTripDp = -5f), 0.001f)
        assertEquals(0f, SongInformerWidth.compute(false, 200f, minDp = 140f), 0.001f)
        assertEquals(140f, SongInformerWidth.compute(true, 910f, availableTripDp = 140f, minDp = 140f), 0.001f)
    }

    @Test
    fun layoutFollowsTheRule() {
        val wide = LayoutMode.WIDE_LANDSCAPE
        val s = ScreenDp(910f, 448f)
        val m = NavLayout.metrics(wide, s)
        val idle = NavLayout.idleSlots(wide, s, IdleWants(informer = true)).informer!!
        assertEquals(455f, idle.width, 0.01f)
        val trip = NavLayout.navSlots(wide, s, NavWants(informer = true))
        val pill = trip.informer!!
        assertEquals(trip.eta.width - NavLayout.etaStackedWidthDp(m), pill.width, 0.01f)
        assertTrue(pill.width > idle.width * 0.76f)
        assertEquals(trip.eta.right, pill.right, 0.01f)
    }
}
