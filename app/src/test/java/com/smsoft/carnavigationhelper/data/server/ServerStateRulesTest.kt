package com.smsoft.carnavigationhelper.data.server

import com.smsoft.carnavigationhelper.data.server.ServerState.RUNNING
import com.smsoft.carnavigationhelper.data.server.ServerState.STARTING
import com.smsoft.carnavigationhelper.data.server.ServerState.STOPPED
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerStateRulesTest {

    @Test
    fun startsWhenTheAppIsOpenedOnlyIfSwitchedOnAndStopped() {
        // The case of the bug: switch on, the start in the background was refused, nothing runs
        assertTrue(ServerStateRules.shouldStartOnForeground(switchOn = true, state = STOPPED))
        // A start on its way or a running server is left alone: no double start, no restart at every app open
        assertFalse(ServerStateRules.shouldStartOnForeground(switchOn = true, state = STARTING))
        assertFalse(ServerStateRules.shouldStartOnForeground(switchOn = true, state = RUNNING))
        // The user switched it off (or the server refused itself and turned the switch off): never started again
        for (state in ServerState.entries) {
            assertFalse(ServerStateRules.shouldStartOnForeground(switchOn = false, state = state))
        }
    }

    @Test
    fun startRequestMarksStartingOnlyFromStopped() {
        assertEquals(STARTING, ServerStateRules.afterStartRequest(STOPPED))
        assertEquals(STARTING, ServerStateRules.afterStartRequest(STARTING))
        // Apply on a running server: the service reports its own restart, until then it still runs
        assertEquals(RUNNING, ServerStateRules.afterStartRequest(RUNNING))
    }

    @Test
    fun onlyTheFirstOfTwoCallersFindsTheServerStopped() {
        // Application.onCreate and the first activity start race for the same start: the mark is made in one step
        val state = MutableStateFlow(STOPPED)
        val first = state.getAndUpdate(ServerStateRules::afterStartRequest)
        val second = state.getAndUpdate(ServerStateRules::afterStartRequest)
        assertEquals(STOPPED, first)
        assertEquals(STARTING, second)
        assertEquals(STARTING, state.value)
    }

    @Test
    fun refusedStartTakesBackOnlyItsOwnMark() {
        // Android 12+ refused the start from the background: the next caller must be able to try
        assertEquals(STOPPED, ServerStateRules.afterStartRefused(STARTING, before = STOPPED))
        // The request that found a start on its way, or a running server, made no mark of its own
        assertEquals(STARTING, ServerStateRules.afterStartRefused(STARTING, before = STARTING))
        assertEquals(RUNNING, ServerStateRules.afterStartRefused(RUNNING, before = RUNNING))
        // The service got going (or stopped) since: never overwritten by the late failure
        assertEquals(RUNNING, ServerStateRules.afterStartRefused(RUNNING, before = STOPPED))
        assertEquals(STOPPED, ServerStateRules.afterStartRefused(STOPPED, before = STOPPED))
    }

    @Test
    fun notRunningHintOnlyAfterTheGracePeriod() {
        // Switched on and still not running after the grace period: stopped, or a start that never finished
        assertTrue(ServerStateRules.showNotRunningHint(switchOn = true, state = STOPPED, graceOver = true))
        assertTrue(ServerStateRules.showNotRunningHint(switchOn = true, state = STARTING, graceOver = true))
        // A normal start takes a moment and must not flash the warning
        assertFalse(ServerStateRules.showNotRunningHint(switchOn = true, state = STOPPED, graceOver = false))
        assertFalse(ServerStateRules.showNotRunningHint(switchOn = true, state = STARTING, graceOver = false))
        // Running: nothing to warn about
        assertFalse(ServerStateRules.showNotRunningHint(switchOn = true, state = RUNNING, graceOver = true))
        // Switched off: not running is what the user asked for
        for (state in ServerState.entries) {
            assertFalse(ServerStateRules.showNotRunningHint(switchOn = false, state = state, graceOver = true))
        }
    }

    @Test
    fun applyNeedsThePermissionOnlyWhileTheServerIsOn() {
        assertTrue(ServerStateRules.applyNeedsLocalNetwork(serverEnabled = true))
        assertFalse(ServerStateRules.applyNeedsLocalNetwork(serverEnabled = false))
    }
}
