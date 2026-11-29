package com.smsoft.carnavigationhelper.ui.screen.main

import com.smsoft.carnavigationhelper.ui.screen.main.StartCountdown.Event
import com.smsoft.carnavigationhelper.ui.screen.main.StartCountdown.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StartCountdownGraceTest {
    private fun run(grace: Boolean, vararg events: Event): Phase =
        events.fold(Phase.FRESH) { p, e -> StartCountdown.reduceInGrace(p, e, grace) }

    @Test
    fun backgroundedInGraceThenResumedIsArmedAgain() {
        assertEquals(Phase.SUSPENDED, run(true, Event.AppLaunched, Event.Backgrounded))
        assertFalse(StartCountdown.mayRun(Phase.SUSPENDED))
        assertEquals(Phase.ARMED, run(true, Event.AppLaunched, Event.Backgrounded, Event.Resumed))
        assertEquals(Phase.ARMED, run(true, Event.AppLaunched, Event.Backgrounded, Event.CarConnected))
        // two pauses in a row (display change twice)
        assertEquals(Phase.ARMED, run(true, Event.AppLaunched, Event.Backgrounded, Event.Resumed, Event.Backgrounded, Event.Resumed))
    }

    @Test
    fun touchScreenAndNavigationStayFinal() {
        for (e in listOf(Event.UserTouched, Event.ScreenOpened, Event.NavigationStarted, Event.NavigationStopped)) {
            assertEquals(e.name, Phase.CANCELLED, run(true, Event.AppLaunched, e, Event.Resumed, Event.CarConnected))
            assertEquals(e.name, Phase.CANCELLED, run(true, Event.AppLaunched, Event.Backgrounded, e, Event.Resumed, Event.CarConnected))
        }
    }

    @Test
    fun backgroundedOutsideGraceIsFinal() {
        assertEquals(Phase.CANCELLED, run(false, Event.AppLaunched, Event.Backgrounded))
        assertEquals(Phase.CANCELLED, run(false, Event.AppLaunched, Event.Backgrounded, Event.Resumed))
        var p = StartCountdown.reduceInGrace(Phase.FRESH, Event.AppLaunched, true)
        p = StartCountdown.reduceInGrace(p, Event.Backgrounded, true)
        assertEquals(Phase.CANCELLED, StartCountdown.reduceInGrace(p, Event.Resumed, false))
    }

    @Test
    fun finishedAndFreshAreNotRearmed() {
        assertEquals(Phase.FINISHED, run(true, Event.AppLaunched, Event.Expired, Event.Backgrounded, Event.Resumed, Event.CarConnected))
        assertEquals(Phase.FRESH, StartCountdown.reduceInGrace(Phase.FRESH, Event.CarConnected, true))
    }

    @Test
    fun retryScheduleIsFiveFifteenFortyFiveThenStops() {
        assertEquals(5_000L, StartCountdown.retryDelayMs(0))
        assertEquals(15_000L, StartCountdown.retryDelayMs(1))
        assertEquals(45_000L, StartCountdown.retryDelayMs(2))
        assertNull(StartCountdown.retryDelayMs(3))
    }

    @Test
    fun processWideStateHonoursTheGraceWindow() {
        // StartCountdownState is process global: this is the only test that touches it
        val t0 = 1_000_000L
        StartCountdownState.send(Event.AppLaunched, t0)
        StartCountdownState.send(Event.Backgrounded, t0 + 10_000)
        assertEquals(Phase.SUSPENDED, StartCountdownState.phase.value)
        StartCountdownState.send(Event.Resumed, t0 + 12_000)
        assertTrue(StartCountdown.mayRun(StartCountdownState.phase.value))
        StartCountdownState.send(Event.Backgrounded, t0 + StartCountdown.LAUNCH_GRACE_MS + 1)
        assertEquals(Phase.CANCELLED, StartCountdownState.phase.value)
    }
}
