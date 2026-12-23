package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ble.AdvCompat
import com.smsoft.carnavigationhelper.vehicle.ble.Advertisement
import com.smsoft.carnavigationhelper.vehicle.ble.PairingProblem
import com.smsoft.carnavigationhelper.vehicle.ble.PairingUi
import com.smsoft.carnavigationhelper.vehicle.ble.ScannedDevice
import com.smsoft.carnavigationhelper.vehicle.ui.PairingCountdown
import com.smsoft.carnavigationhelper.vehicle.ui.WindowMode
import com.smsoft.carnavigationhelper.vehicle.ui.PairingAction
import com.smsoft.carnavigationhelper.vehicle.ui.PairingScreenState
import com.smsoft.carnavigationhelper.vehicle.ui.PairingStep
import com.smsoft.carnavigationhelper.vehicle.ui.toView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// The 20 states of the pairing step screen (table 2.5 of the design review 2026-12-10) and their priorities
class PairingViewTest {
    private val bondedFlag = 0x01
    private val windowFlag = 0x02
    private val blockedFlag = 0x04
    private val replaceFlag = 0x08

    private fun dev(address: String, flags: Int?, compat: AdvCompat = AdvCompat.OK, name: String? = "CarNav-$address") =
        ScannedDevice(address, name, -50, flags?.let { Advertisement(it, 1, compat) })

    private fun check(
        ui: PairingUi,
        state: PairingScreenState,
        step: PairingStep,
        primary: PairingAction?,
        secondary: PairingAction?,
        selected: String? = null,
    ) {
        val v = ui.toView(selected)
        assertEquals(state, v.state)
        assertEquals("step of $state", step, v.step)
        assertEquals("primary of $state", primary, v.primary)
        assertEquals("secondary of $state", secondary, v.secondary)
    }

    private val s1 = PairingStep.REPLUG
    private val s2 = PairingStep.CHOOSE
    private val s3 = PairingStep.CONFIRM

    @Test
    fun problemStatesAtoE() {
        check(PairingUi(problem = PairingProblem.PERMISSION_MISSING), PairingScreenState.PERMISSION, s1, PairingAction.ALLOW_BLUETOOTH, PairingAction.BACK)
        check(PairingUi(problem = PairingProblem.BLUETOOTH_OFF), PairingScreenState.BT_OFF, s1, PairingAction.BLUETOOTH_SETTINGS, PairingAction.BACK)
        check(PairingUi(scanning = true), PairingScreenState.SEARCHING, s1, null, PairingAction.BACK)
        check(PairingUi(scanning = false), PairingScreenState.NONE_FOUND, s1, PairingAction.SEARCH, PairingAction.BACK)
        check(PairingUi(problem = PairingProblem.SCAN_FAILED), PairingScreenState.SEARCH_FAILED, s1, PairingAction.SEARCH, PairingAction.BACK)
    }

    @Test
    fun waitingStatesFtoHHaveNoButtonWhileTheSearchRuns() {
        check(PairingUi(scanning = true, devices = listOf(dev("A", 0))), PairingScreenState.CLOSED, s1, null, PairingAction.BACK)
        check(PairingUi(scanning = true, devices = listOf(dev("A", bondedFlag))), PairingScreenState.OTHER, s1, null, PairingAction.BACK)
        check(PairingUi(scanning = true, devices = listOf(dev("A", blockedFlag))), PairingScreenState.BLOCKED, s1, null, PairingAction.BACK)
        // two failed tries here: blocked as well
        check(PairingUi(scanning = true, devices = listOf(dev("A", windowFlag)), exhausted = setOf("A")), PairingScreenState.BLOCKED, s1, null, PairingAction.BACK)
        // the search has ended: no dead end
        check(PairingUi(scanning = false, devices = listOf(dev("A", bondedFlag))), PairingScreenState.OTHER, s1, PairingAction.SEARCH, PairingAction.BACK)
    }

    @Test
    fun oldPairingStatesIandJ() {
        val old = dev("OLD", null)
        val v = PairingUi(scanning = true, oldBonds = listOf(old), bonded = setOf("OLD"), orphanBonds = true).toView(null)
        assertEquals(PairingScreenState.OLD_BOND, v.state)
        assertEquals("OLD", v.oldAddress)
        assertEquals(PairingAction.REMOVE_OLD, v.primary)
        assertEquals(PairingAction.BACK, v.secondary)
        // an old pairing on a listed adapter
        check(
            PairingUi(scanning = true, devices = listOf(dev("A", 0)), bonded = setOf("A"), orphanBonds = true),
            PairingScreenState.OLD_BOND, s1, PairingAction.REMOVE_OLD, PairingAction.BACK,
        )
        // removing failed
        val failed = PairingUi(scanning = true, oldBonds = listOf(old), bonded = setOf("OLD"), orphanBonds = true, removeFailed = true).toView(null)
        assertEquals(PairingScreenState.OLD_BOND_SETTINGS, failed.state)
        assertEquals(PairingAction.BLUETOOTH_SETTINGS, failed.primary)
        assertEquals("CarNav-OLD", failed.subject)
        // stale pairing, as a row and as a problem
        check(
            PairingUi(devices = listOf(dev("A", 0)), bonded = setOf("A"), staleAddress = "A"),
            PairingScreenState.OLD_BOND_SETTINGS, s1, PairingAction.BLUETOOTH_SETTINGS, PairingAction.BACK,
        )
        check(PairingUi(problem = PairingProblem.STALE_BOND, staleAddress = "A"), PairingScreenState.OLD_BOND_SETTINGS, s1, PairingAction.BLUETOOTH_SETTINGS, PairingAction.BACK)
    }

    @Test
    fun foundStatesKtoM() {
        val k = PairingUi(scanning = true, devices = listOf(dev("A", windowFlag)))
        check(k, PairingScreenState.FOUND, s2, PairingAction.PAIR, PairingAction.BACK)
        assertEquals("A", k.toView(null).selected) // one adapter: preselected
        assertEquals("CarNav-A", k.toView(null).subject)
        val l = PairingUi(scanning = true, devices = listOf(dev("A", windowFlag), dev("B", windowFlag)))
        check(l, PairingScreenState.CHOOSE, s2, PairingAction.PAIR, PairingAction.BACK)
        assertFalse(l.toView(null).primaryEnabled) // off until one is chosen
        assertNull(l.toView(null).selected)
        assertTrue(l.toView("B").primaryEnabled)
        assertEquals("B", l.toView("B").selected)
        assertFalse(l.toView("GONE").primaryEnabled) // a choice that left the list does not count
        check(
            PairingUi(scanning = true, devices = listOf(dev("A", bondedFlag or replaceFlag))),
            PairingScreenState.FOUND_REPLACE, s2, PairingAction.PAIR, PairingAction.BACK,
        )
    }

    @Test
    fun confirmingAndResultStatesNtoP() {
        check(
            PairingUi(devices = listOf(dev("A", bondedFlag or replaceFlag)), confirmReplace = "A"),
            PairingScreenState.CONFIRM_REPLACE, s3, PairingAction.REPLACE, PairingAction.CANCEL_REPLACE,
        )
        val pairing = PairingUi(devices = listOf(dev("A", windowFlag)), pairingAddress = "A").toView(null)
        assertEquals(PairingScreenState.PAIRING, pairing.state)
        assertEquals(s3, pairing.step)
        assertNull(pairing.primary)
        assertNull(pairing.secondary)
        val done = PairingUi(devices = listOf(dev("A", windowFlag)), pairedAddress = "A").toView(null)
        assertEquals(PairingScreenState.DONE, done.state)
        assertEquals(PairingAction.DONE, done.primary)
        assertNull(done.secondary)
        assertTrue(done.allDone)
        assertEquals("CarNav-A", done.subject)
    }

    @Test
    fun failureStatesQtoT() {
        check(PairingUi(problem = PairingProblem.REFUSED), PairingScreenState.REFUSED, s1, PairingAction.SEARCH, PairingAction.BACK)
        check(PairingUi(problem = PairingProblem.BOND_FAILED), PairingScreenState.NOT_CONFIRMED, s3, PairingAction.SEARCH, PairingAction.BACK)
        check(PairingUi(problem = PairingProblem.ADAPTER_NO_ANSWER), PairingScreenState.NO_ANSWER, s1, PairingAction.SEARCH, PairingAction.BACK)
        check(PairingUi(scanning = true, devices = listOf(dev("A", 0, AdvCompat.UNKNOWN_VERSION))), PairingScreenState.UPDATE, s1, PairingAction.BACK, null)
    }

    @Test
    fun theTwentyStatesAreAllReachable() {
        val seen = HashSet<PairingScreenState>()
        fun s(ui: PairingUi) = seen.add(ui.toView(null).state)
        s(PairingUi(problem = PairingProblem.PERMISSION_MISSING)); s(PairingUi(problem = PairingProblem.BLUETOOTH_OFF))
        s(PairingUi(scanning = true)); s(PairingUi()); s(PairingUi(problem = PairingProblem.SCAN_FAILED))
        s(PairingUi(scanning = true, devices = listOf(dev("A", 0)))); s(PairingUi(scanning = true, devices = listOf(dev("A", bondedFlag))))
        s(PairingUi(scanning = true, devices = listOf(dev("A", blockedFlag))))
        s(PairingUi(oldBonds = listOf(dev("O", null)))); s(PairingUi(problem = PairingProblem.STALE_BOND))
        s(PairingUi(devices = listOf(dev("A", windowFlag)))); s(PairingUi(devices = listOf(dev("A", windowFlag), dev("B", windowFlag))))
        s(PairingUi(devices = listOf(dev("A", bondedFlag or replaceFlag)))); s(PairingUi(confirmReplace = "A"))
        s(PairingUi(pairingAddress = "A")); s(PairingUi(pairedAddress = "A"))
        s(PairingUi(problem = PairingProblem.REFUSED)); s(PairingUi(problem = PairingProblem.BOND_FAILED))
        s(PairingUi(problem = PairingProblem.ADAPTER_NO_ANSWER))
        s(PairingUi(devices = listOf(dev("A", 0, AdvCompat.UNKNOWN_VERSION))))
        assertEquals(PairingScreenState.entries.toSet(), seen)
    }

    @Test
    fun priorities() {
        val found = dev("A", windowFlag)
        // done wins over a leftover problem; pairing hides everything else
        assertEquals(PairingScreenState.DONE, PairingUi(pairedAddress = "A", problem = PairingProblem.BOND_FAILED, devices = listOf(found)).toView(null).state)
        assertEquals(
            PairingScreenState.PAIRING,
            PairingUi(pairingAddress = "A", confirmReplace = "A", problem = PairingProblem.REFUSED, oldBonds = listOf(dev("O", null))).toView(null).state,
        )
        // an old pairing wins over a selectable adapter
        assertEquals(
            PairingScreenState.OLD_BOND,
            PairingUi(devices = listOf(found), oldBonds = listOf(dev("O", null)), bonded = setOf("O"), orphanBonds = true).toView(null).state,
        )
        // a selectable adapter with another one listed as used by another device: one card
        val v = PairingUi(devices = listOf(found, dev("B", bondedFlag))).toView(null)
        assertEquals(PairingScreenState.FOUND, v.state)
        assertEquals(listOf("A"), v.adapters.map { it.address })
    }

    @Test
    fun confirmCountdownCountsThirtySecondsFromTheBondingRequest() {
        val v = PairingUi(devices = listOf(dev("A", windowFlag)), pairingAddress = "A", pairingStartedAtMs = 10_000L).toView(null)
        assertEquals(PairingScreenState.PAIRING, v.state)
        assertEquals(10_000L, v.startedAtMs)
        assertEquals(30, PairingCountdown.secondsLeft(v.startedAtMs, 10_000L))
        assertEquals(30, PairingCountdown.secondsLeft(v.startedAtMs, 10_400L))
        assertEquals(29, PairingCountdown.secondsLeft(v.startedAtMs, 11_000L))
        assertEquals(1, PairingCountdown.secondsLeft(v.startedAtMs, 39_000L))
        assertEquals(0, PairingCountdown.secondsLeft(v.startedAtMs, 40_000L))
        assertEquals(0, PairingCountdown.secondsLeft(v.startedAtMs, 90_000L)) // never negative
        assertEquals(30, PairingCountdown.secondsLeft(null, 5L))
        val w = PairingCountdown.window(v.startedAtMs, 35_000L)
        assertEquals(WindowMode.TIME, w.mode)
        assertEquals(5, w.secondsLeft)
        assertEquals(30, w.total)
        assertTrue(w.low) // the last 10 s turn the ring red
        assertFalse(PairingCountdown.window(v.startedAtMs, 10_000L).low)
    }

    @Test
    fun bondingTimeoutShowsTheFailureStateWithTryAgain() {
        // the controller ends the bonding at 30 s: PairingProblem.BOND_FAILED, the existing "not confirmed" state, Try again = search
        val v = PairingUi(problem = PairingProblem.BOND_FAILED).toView(null)
        assertEquals(PairingScreenState.NOT_CONFIRMED, v.state)
        assertEquals(PairingAction.SEARCH, v.primary)
    }

    @Test
    fun backIsBlockedOnlyWhileBonding() {
        val bonding = PairingUi(pairingAddress = "A").toView(null)
        assertFalse(bonding.canLeave)
        assertNull(bonding.secondary)
        assertNull(bonding.primary)
        assertTrue(PairingUi(scanning = true).toView(null).canLeave)
        assertTrue(PairingUi(pairedAddress = "A").toView(null).canLeave)
        assertTrue(PairingUi(problem = PairingProblem.BOND_FAILED).toView(null).canLeave)
        assertTrue(PairingUi(confirmReplace = "A").toView(null).canLeave)
    }
}
