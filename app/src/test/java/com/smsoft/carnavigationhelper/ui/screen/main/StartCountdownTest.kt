package com.smsoft.carnavigationhelper.ui.screen.main

import com.smsoft.carnavigationhelper.ui.screen.main.StartCountdown.Event
import com.smsoft.carnavigationhelper.ui.screen.main.StartCountdown.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartCountdownTest {
    private fun run(vararg events: Event): Phase = events.fold(Phase.FRESH) { p, e -> StartCountdown.reduce(p, e) }

    @Test
    fun launchArmsTheCountdownOnlyOnce() {
        assertEquals(Phase.ARMED, run(Event.AppLaunched))
        assertTrue(StartCountdown.mayRun(run(Event.AppLaunched, Event.AppLaunched)))
        // A later launch (resume after Settings or the background) does not arm it again
        assertEquals(Phase.CANCELLED, run(Event.AppLaunched, Event.Backgrounded, Event.AppLaunched))
    }

    @Test
    fun touchScreenBackgroundAndNavigationCancelForGood() {
        for (e in listOf(Event.UserTouched, Event.ScreenOpened, Event.Backgrounded, Event.NavigationStarted, Event.NavigationStopped)) {
            val p = run(Event.AppLaunched, e)
            assertEquals(e.name, Phase.CANCELLED, p)
            assertFalse(StartCountdown.mayRun(p))
            // Nothing brings it back
            assertEquals(Phase.CANCELLED, run(Event.AppLaunched, e, Event.AppLaunched, Event.Expired))
        }
    }

    @Test
    fun stopNavigationDoesNotRestartTheCountdown() {
        // Start dialog, Settings opened, navigation started in the background, then stopped
        assertEquals(
            Phase.CANCELLED,
            run(Event.AppLaunched, Event.ScreenOpened, Event.NavigationStarted, Event.NavigationStopped, Event.AppLaunched),
        )
        // Also after a cold start whose countdown simply expired
        assertEquals(Phase.FINISHED, run(Event.AppLaunched, Event.Expired, Event.NavigationStopped, Event.AppLaunched))
    }

    @Test
    fun expiryFinishesOnlyAnArmedCountdown() {
        assertEquals(Phase.FINISHED, run(Event.AppLaunched, Event.Expired))
        assertEquals(Phase.FRESH, run(Event.Expired))
        assertEquals(Phase.CANCELLED, run(Event.UserTouched, Event.Expired))
    }

    @Test
    fun touchBeforeLaunchCancelsToo() {
        assertEquals(Phase.CANCELLED, run(Event.UserTouched, Event.AppLaunched))
    }

    @Test
    fun zeroSecondsMeansNoAutoAction() {
        assertFalse(StartCountdown.enabled(0))
        assertTrue(StartCountdown.enabled(15))
    }
}

class FirstFixRulesTest {
    private val unknown = com.smsoft.carnavigationhelper.data.LocationType.UNKNOWN

    @Test fun usableFix() {
        assertTrue(StartCountdownRules.usableFix(49.3, 12.1, 15f))
        assertTrue(StartCountdownRules.usableFix(49.3, 12.1, 0f))
        assertFalse(StartCountdownRules.usableFix(0.0, 0.0, 5f))
        assertFalse(StartCountdownRules.usableFix(Double.NaN, 12.1, 5f))
        assertFalse(StartCountdownRules.usableFix(95.0, 12.1, 5f))
        assertFalse(StartCountdownRules.usableFix(49.3, 12.1, 5_000f))
    }

    @Test fun waitsUntilFixAtHomeOrWorkWithinWindow() {
        assertTrue(StartCountdownRules.keepWaiting(unknown, 25_000))
        assertFalse(StartCountdownRules.keepWaiting(unknown, 60_000))
        assertFalse(StartCountdownRules.keepWaiting(com.smsoft.carnavigationhelper.data.LocationType.HOME, 1_000))
        assertFalse(StartCountdownRules.keepWaiting(com.smsoft.carnavigationhelper.data.LocationType.WORK, 1_000))
    }

    @Test fun lateFixStillStartsCountdownWhileArmedAndUntouched() {
        var p = StartCountdown.reduce(StartCountdown.Phase.FRESH, StartCountdown.Event.AppLaunched)
        assertTrue(StartCountdown.mayRun(p))
        assertTrue(StartCountdownRules.keepWaiting(unknown, 44_000))
        p = StartCountdown.reduce(p, StartCountdown.Event.UserTouched)
        assertFalse(StartCountdown.mayRun(p))
    }
}
