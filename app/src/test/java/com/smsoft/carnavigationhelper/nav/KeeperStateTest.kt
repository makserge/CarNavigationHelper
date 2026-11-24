package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The start/stop decisions of the keeper on the trip hooks, the setting and the prompts (no BASS, no Handler). */
class KeeperStateTest {
    private var now = 1_000L
    private val state = KeeperState { now }
    private val grace = AudioPathPolicy.GRACE_MS
    private val hold = AudioPathPolicy.PROMPT_HOLD_MS

    @Test
    fun aTripStartsItAndTheGraceStopsItAfterTheTripEnded() {
        assertFalse(state.decide().keepAlive)
        state.setTripActive(AudioPathPolicy.SOURCE_NAV, true)
        assertTrue(state.decide().keepAlive)
        now += 60_000
        state.setTripActive(AudioPathPolicy.SOURCE_NAV, false)
        assertTrue(state.decide().keepAlive)
        assertEquals(grace, state.decide().recheckInMs)
        now += grace - 1
        assertTrue(state.decide().keepAlive)
        now += 1
        assertFalse(state.decide().keepAlive)
    }

    @Test
    fun theTripHoldsUntilEverySourceHasEnded() {
        state.setTripActive(AudioPathPolicy.SOURCE_NAV, true)
        state.setTripActive(AudioPathPolicy.SOURCE_EV, true)
        state.setTripActive(AudioPathPolicy.SOURCE_NAV, false)
        assertTrue(state.tripActive)
        assertNull(state.decide().recheckInMs)
        state.setTripActive(AudioPathPolicy.SOURCE_EV, false)
        assertFalse(state.tripActive)
        assertEquals(grace, state.decide().recheckInMs)
    }

    @Test
    fun aNewTripCancelsTheGrace() {
        state.setTripActive(AudioPathPolicy.SOURCE_NAV, true)
        state.setTripActive(AudioPathPolicy.SOURCE_NAV, false)
        now += 30_000
        state.setTripActive(AudioPathPolicy.SOURCE_EV, true)
        now += 10 * grace
        assertTrue(state.decide().keepAlive)
        assertNull(state.decide().recheckInMs)
    }

    @Test
    fun endingASourceThatNeverStartedChangesNothing() {
        state.setTripActive(AudioPathPolicy.SOURCE_NAV, false)
        assertFalse(state.decide().keepAlive)
    }

    @Test
    fun switchingTheSettingOffStopsTripGraceAndHoldAtOnce() {
        state.setTripActive(AudioPathPolicy.SOURCE_NAV, true)
        assertTrue(state.decide().keepAlive)
        state.setEnabled(false)
        assertFalse(state.decide().keepAlive)
        state.setEnabled(true)
        state.setTripActive(AudioPathPolicy.SOURCE_NAV, false)
        assertTrue(state.decide().keepAlive)
        state.setEnabled(false)
        assertFalse(state.decide().keepAlive)
        state.setEnabled(true)
        state.endPrompt()
        assertTrue(state.decide().keepAlive)
        state.setEnabled(false)
        assertFalse(state.decide().keepAlive)
    }

    @Test
    fun anOpenPromptKeepsThePrimerEvenWithTheSettingOffAndEndsWithThePrompt() {
        state.setEnabled(false)
        state.beginPrompt()
        now += 60_000
        assertTrue(state.decide().keepAlive)
        state.endPrompt()
        // Setting off: nothing is held after the prompt
        assertFalse(state.decide().keepAlive)
    }

    @Test
    fun withTheSettingOnTheHoldCountsFromTheEndOfALongPrompt() {
        state.beginPrompt()
        now += 20_000 // a prompt with its wait and lead-in longer than the hold
        assertTrue(state.decide().keepAlive)
        state.holdAfterPrompt()
        assertTrue(state.decide().keepAlive)
        now += hold - 1
        assertTrue(state.decide().keepAlive)
        state.endPrompt()
        now += hold - 1
        assertTrue(state.decide().keepAlive)
        now += 1
        assertFalse(state.decide().keepAlive)
    }

    @Test
    fun theHoldBetweenTwoPromptsOfABurstDoesNotRunOutBecauseTheBurstIsOpen() {
        state.beginPrompt()
        state.holdAfterPrompt()
        now += hold + 1
        assertTrue("burst still open", state.decide().keepAlive)
    }
}
