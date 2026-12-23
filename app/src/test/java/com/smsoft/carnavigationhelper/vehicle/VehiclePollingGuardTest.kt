package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.nav.ev.EvPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VehiclePollingGuardTest {
    @Test
    fun anEvTripAsksForPollingOnlyWhileNavigating() {
        assertTrue(VehiclePollingGuard.wantsPolling(EvPhase.NAVIGATING))
        // planning, a preview that stays open, paused at a stop, finished, or no trip: no wish
        for (p in listOf(EvPhase.PLANNING, EvPhase.NEEDS_SOC, EvPhase.PREVIEW, EvPhase.AT_STOP, EvPhase.DONE, EvPhase.IDLE)) {
            assertFalse(p.name, VehiclePollingGuard.wantsPolling(p))
        }
    }

    @Test
    fun theTripWishIsTheEvSetNotTheDashboard() {
        assertEquals(PollProfile.DRIVING, VehiclePollingGuard.EV_PROFILE)
    }

    private class RecLink : VehicleLink {
        override val source = MutableStateFlow(AdapterChoice.REAL)
        override val dataIsMock = MutableStateFlow(false)
        override val connectionState = MutableStateFlow(LinkState.CONNECTED)
        override val issue = MutableStateFlow<LinkIssue?>(null)
        override val status = MutableStateFlow<AdapterStatus?>(null)
        override val deviceInfo = MutableStateFlow<DeviceInfo?>(null)
        override val signals = MutableStateFlow<Map<Int, SignalState>>(emptyMap())
        override val cellBlock = MutableStateFlow<CellBlockState>(CellBlockState.Idle)
        override val mock: MockControl? = null
        override fun connect() {}
        override fun disconnect() {}
        override fun requestCellBlock() {}
        override fun send(command: ControlCommand) {}
        val calls = ArrayList<String>()
        override fun wantPolling(owner: String, profile: PollProfile?) { calls += "want:$owner:$profile" }
        override fun carClosed() { calls += "closed" }
        override fun suspendPolling() { calls += "suspend" }
        override val standstillParked = MutableStateFlow(false)
        override fun parkSilence() { calls += "park"; standstillParked.value = true }
        var gate: () -> Boolean = { true }
        fun gate(): Boolean = gate.invoke()
        override fun setResumeGate(gate: () -> Boolean) { this.gate = gate }
        override fun resumePolling() {
            if (standstillParked.value && !gate()) { calls += "refused"; return }
            calls += "resume"; standstillParked.value = false
        }
        override fun setPollingAllowed(allowed: Boolean) { calls += "allowed:$allowed" }
        var reading = false
        override val readActive: Boolean get() = reading
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val link = RecLink()
    private var now = 10_000_000L
    private var lastTouch = now
    private val speed = MutableStateFlow<Float?>(null)
    private val screenOff = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    private val phase = MutableStateFlow(EvPhase.IDLE)
    private val focus = MutableStateFlow(true)
    private val carClosedFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    private val ticks = Channel<Unit>(Channel.UNLIMITED)
    private var waiting = 0
    private val waits = ArrayList<Long>()
    private val guard = VehiclePollingGuard(
        link, phase, carClosedFlow, scope, speed, { now }, { lastTouch }, screenOff, focus,
    ) { ms ->
        waits += ms
        waiting++
        try { ticks.receive() } finally { waiting-- }
    }

    @After
    fun tearDown() { scope.cancel() }

    // one check of the loop, [afterMs] later than the last one
    private fun check(afterMs: Long) {
        now += afterMs
        if (waiting > 0) ticks.trySend(Unit)
    }

    @Test
    fun theEvTripWishFollowsTheNavigatingPhaseOnly() {
        guard.start()
        phase.value = EvPhase.PLANNING
        phase.value = EvPhase.PREVIEW
        phase.value = EvPhase.NAVIGATING
        phase.value = EvPhase.AT_STOP
        assertEquals(
            listOf("want:ev-trip:null", "want:ev-trip:DRIVING", "want:ev-trip:null"),
            link.calls.filter { !it.startsWith("allowed") },
        )
    }

    @Test
    fun noTouchForFiveMinutesWhileParkedSuspendsPollingOnceEveryChecked() {
        guard.start()
        assertEquals(listOf(VehiclePollingGuard.CHECK_INTERVAL_MS), waits)
        check(4 * 60_000L)                           // 4 min since the touch: still wanted
        assertFalse(link.calls.contains("suspend"))
        check(60_000L)                               // 5 min: dead-man
        assertEquals(1, link.calls.count { it == "suspend" })
    }

    @Test
    fun aRecentTouchKeepsItAlive() {
        guard.start()
        now += 4 * 60_000L; lastTouch = now
        check(2 * 60_000L)                           // 2 min since the touch
        assertFalse(link.calls.contains("suspend"))
    }

    @Test
    fun theDeadManFiresWhileATripIsNavigatingAndParked() {
        guard.start()
        phase.value = EvPhase.NAVIGATING
        check(6 * 60_000L)
        assertEquals(1, link.calls.count { it == "suspend" })
    }

    @Test
    fun movingKeepsItAliveSlowOrUnknownSpeedDoesNot() {
        guard.start()
        speed.value = 5f
        check(10 * 60_000L)
        assertFalse(link.calls.contains("suspend"))
        speed.value = 0.5f
        check(30_000L)
        assertEquals(1, link.calls.count { it == "suspend" })
        speed.value = null
        check(30_000L)
        assertEquals(2, link.calls.count { it == "suspend" })
    }

    @Test
    fun noTouchOrKeyEverResumes() {
        guard.start()
        lastTouch = now + 1                           // a touch / onUserInteraction only moves the dead-man clock
        check(1_000L)
        assertFalse(link.calls.contains("resume"))
    }

    @Test
    fun screenOffSuspendsAlsoWhileATripIsNavigating() {
        guard.start()
        screenOff.tryEmit(Unit)
        assertEquals(1, link.calls.count { it == "suspend" })
        phase.value = EvPhase.NAVIGATING
        screenOff.tryEmit(Unit)
        assertEquals(2, link.calls.count { it == "suspend" })
    }

    @Test
    fun aClosedCarIsForwarded() {
        guard.start()
        carClosedFlow.tryEmit(Unit)
        assertEquals(1, link.calls.count { it == "closed" })
    }

    @Test
    fun theClockIsInjectedInTheDeadManRule() {
        guard.start()
        assertFalse(guard.idleExpired())
        now += VehiclePollingGuard.IDLE_LIMIT_MS
        assertTrue(guard.idleExpired())
    }

    @Test
    fun pollingIsAllowedOnlyWhileTheAppHasFocus() {
        guard.start()
        focus.value = false
        focus.value = true
        focus.value = false
        assertEquals(listOf("allowed:true", "allowed:false", "allowed:true", "allowed:false"), link.calls.filter { it.startsWith("allowed") })
    }

    @Test
    fun focusLossWhileTheTripIsNavigatingStopsPollingAndFocusGainAsksAnew() {
        guard.start()
        phase.value = EvPhase.NAVIGATING
        link.calls.clear()
        focus.value = false                           // navigating does not keep it alive
        assertEquals(listOf("allowed:false"), link.calls)
        link.calls.clear()
        focus.value = true                            // explicit resume: the trip wish is asked anew
        assertEquals(listOf("allowed:true", "want:ev-trip:DRIVING"), link.calls)
    }

    @Test
    fun focusGainWithoutARunningLegAsksForNothing() {
        guard.start()
        focus.value = false
        link.calls.clear()
        focus.value = true
        assertEquals(listOf("allowed:true"), link.calls)
    }

    @Test
    fun aStaleFixDoesNotKeepItAlive() {
        guard.start()
        speed.value = 5f
        check(10 * 60_000L)
        assertFalse(link.calls.contains("suspend"))
        speed.value = null                            // the module turns a fix older than 5 s into null
        check(30_000L)
        assertEquals(1, link.calls.count { it == "suspend" })
    }

    // ---- parked dead-man (2026-12-14): standing still and untouched for PARKED_IDLE_MS silences like a focus loss ----

    private fun parks() = link.calls.count { it == "park" }

    @Test
    fun theParkedThresholdIsThirtySecondsCheckedEverySecond() {
        assertEquals(30_000L, VehiclePollingGuard.PARKED_IDLE_MS)
        assertEquals(1_000L, VehiclePollingGuard.CHECK_INTERVAL_MS)
    }

    @Test
    fun stationaryWithoutATouchParksAtThirtySeconds() {
        guard.start()
        check(25_000L)
        assertEquals(0, parks())
        check(5_000L)
        assertEquals(1, parks())
        check(5_000L)                                 // already parked: not again
        assertEquals(1, parks())
    }

    @Test
    fun aTouchResetsTheParkedClock() {
        guard.start()
        check(20_000L)
        lastTouch = now                                // touched at 20 s
        check(10_000L)                                 // 30 s since start, 10 s since the touch
        assertEquals(0, parks())
        check(15_000L)
        assertEquals(0, parks())
        check(5_000L)                                  // 30 s since the touch
        assertEquals(1, parks())
    }

    @Test
    fun movingKeepsPollingForever() {
        guard.start()
        speed.value = 5f
        check(10 * 60_000L)
        check(10 * 60_000L)
        assertEquals(0, parks())
    }

    @Test
    fun standingStillIsCountedFromTheMomentTheCarStoppedNotFromTheLastTouch() {
        guard.start()
        speed.value = 15f
        check(10 * 60_000L)                            // driving, untouched for 10 min
        speed.value = 0f                               // red light
        check(30_000L)
        assertEquals("a stop from driving is not parked after 30 s", 0, parks())
        check(40_000L)
        assertEquals(0, parks())
        check(5_000L)                                  // 75 s standing, untouched
        assertEquals(1, parks())
    }

    @Test
    fun aNavigatingCarThatStandsStillForAMinuteWithoutATouchParksToo() {
        guard.start()
        phase.value = EvPhase.NAVIGATING
        check(60_000L)
        assertEquals(1, parks())
    }

    @Test
    fun movingFasterThanThreeMetersPerSecondResumesWhileFocusedAndAsksTheTripAnew() {
        guard.start()
        phase.value = EvPhase.NAVIGATING
        check(60_000L)
        assertEquals(1, parks())
        link.calls.clear()
        speed.value = 2f                               // creeping: not a moving car yet
        assertTrue(link.calls.isEmpty())
        speed.value = VehiclePollingGuard.RESUME_MPS
        assertEquals(listOf("resume", "want:ev-trip:DRIVING"), link.calls)
        assertFalse(link.standstillParked.value)
    }

    @Test
    fun movingDoesNotResumeWithoutFocus() {
        guard.start()
        check(60_000L)
        assertEquals(1, parks())
        focus.value = false
        link.calls.clear()
        speed.value = 10f
        assertFalse(link.calls.contains("resume"))
    }

    @Test
    fun aTouchAfterTheParkResumesAnEarlierTouchDoesNot() {
        guard.start()
        check(60_000L)
        assertEquals(1, parks())
        check(5_000L)
        assertFalse(link.calls.contains("resume"))
        lastTouch = now + 1
        check(5_000L)
        assertEquals(1, link.calls.count { it == "resume" })
        check(5_000L)                                  // touched a few seconds ago: not parked again
        assertEquals(1, parks())
    }

    @Test
    fun theParkedSilenceDoesNotDependOnTheOuterFiveMinuteRule() {
        guard.start()
        check(60_000L)
        assertEquals(1, parks())
        assertFalse(link.calls.contains("suspend"))     // the 5 min bound is still the outer one
    }

    // ---- 12 V rule and the adapter's lock gate (2026-12-14): same silence, resume only by touch AND a healthy 12 V ----

    private val v12 = MutableStateFlow<Int?>(null)
    private val gateBit = MutableStateFlow(false)
    private var charging = false
    private val link2 = RecLink()
    private val guard2 = VehiclePollingGuard(
        link2, phase, carClosedFlow, scope, speed, { now }, { lastTouch }, screenOff, focus, v12, { charging }, gateBit,
    ) { ms -> ticks2.receive() }
    private val ticks2 = Channel<Unit>(Channel.UNLIMITED)

    private fun parks2() = link2.calls.count { it == "park" }

    // An awake car sends a Status roughly every second; the link and the guard see the same value
    private fun sample(mv: Int, afterMs: Long = 1_000L) { now += afterMs; lastTouch = lastTouch; v12.value = mv }

    @Test
    fun anAwakeCarAt14Point8VoltNeverTrips() {
        guard2.start()
        repeat(120) { lastTouch = now; sample(14_800) }
        assertEquals(0, parks2())
        assertFalse(link2.calls.contains("refused"))
    }

    @Test
    fun thirteenPointTwoVoltAfterTheLockSilencesAtOnce() {
        guard2.start()
        sample(14_800)
        sample(13_253)
        assertEquals(1, parks2())
        assertTrue(link2.standstillParked.value)
        sample(13_240)                                                        // further low samples: still one silence
        assertEquals(1, parks2())
    }

    @Test
    fun chargingAt13Point4VoltWithEvidenceDoesNotTrip() {
        guard2.start()
        charging = true
        sample(14_900)
        sample(13_400)
        sample(13_200)
        assertEquals(0, parks2())
        charging = false                                                      // the evidence is gone: the rule applies again
        sample(13_400)
        assertEquals(1, parks2())
    }

    @Test
    fun aFallOfMoreThanOneVoltWithinThirtySecondsTripsEvenAbove13Point7() {
        guard2.start()
        sample(15_000)
        sample(13_950)                                                        // 1,050 mV below the last value at or above 14,000
        assertEquals(1, parks2())
    }

    @Test
    fun aSlowFallOrASmallFallDoesNotTripAbove13Point7() {
        guard2.start()
        sample(15_000)
        sample(14_100)                                                        // 900 mV
        assertEquals(0, parks2())
        sample(15_000)
        sample(13_950, afterMs = 31_000L)                                     // 1,050 mV but 31 s after the last high value
        assertEquals(0, parks2())
    }

    @Test
    fun resumeNeedsATouchAndAHealthy12Volt() {
        guard2.start()
        sample(14_800)
        sample(13_200)
        assertEquals(1, parks2())
        // a touch while the 12 V is still low: refused, and the touch is used up
        lastTouch = now + 1
        now += 1_000; guard2.checkParked()
        assertFalse(link2.calls.contains("resume"))
        // the 12 V is healthy again but there was no new touch: still silent
        v12.value = 14_800
        now += 1_000; guard2.checkParked()
        assertFalse(link2.calls.contains("resume"))
        // a new touch with a healthy 12 V resumes
        lastTouch = now + 1
        now += 1_000; guard2.checkParked()
        assertEquals(1, link2.calls.count { it == "resume" })
        assertFalse(link2.standstillParked.value)
    }

    @Test
    fun theResumeButtonIsRefusedWhileThe12VoltIsLowAndAllowedWithChargingEvidence() {
        guard2.start()
        sample(14_800)
        sample(13_200)
        link2.resumePolling()                                                 // the Resume button goes through the link gate
        assertTrue(link2.calls.contains("refused"))
        assertTrue(link2.standstillParked.value)
        charging = true                                                       // fresh charging evidence
        link2.resumePolling()
        assertFalse(link2.standstillParked.value)
    }

    @Test
    fun movingDoesNotLiftA12VoltSilenceWhileTheVoltageIsLow() {
        guard2.start()
        sample(14_800)
        sample(13_200)
        speed.value = 2f                              // creeping is no proof of a moving car
        assertFalse(link2.calls.contains("resume"))
        v12.value = 14_800
        speed.value = null
        speed.value = 10f
        assertTrue(link2.calls.contains("resume"))
    }

    @Test
    fun anInvalidVoltageReadingDecidesNothing() {
        guard2.start()
        sample(14_800)
        sample(0)
        sample(0xFFFF)
        assertEquals(0, parks2())
    }

    // ---- the adapter's lock gate (Status byte 14 bit 0) ----

    @Test
    fun theLockGateBitSilencesOnceAndOnlyTheClearedBitAllowsAResume() {
        guard2.start()
        gateBit.value = true
        assertEquals(1, parks2())
        lastTouch = now + 1
        now += 1_000; guard2.checkParked()                                    // touch, bit still set: refused, no retry loop
        assertFalse(link2.calls.contains("resume"))
        assertEquals(1, parks2())
        gateBit.value = false                                                 // the adapter lets go (its own 12 V / charging bypass rules)
        lastTouch = now + 1
        now += 1_000; guard2.checkParked()
        assertEquals(1, link2.calls.count { it == "resume" })
    }

    @Test
    fun aFocusGainWithoutATouchSilencesAgainAtOnce() {
        guard2.start()
        now += 40_000L
        focus.value = false
        focus.value = true
        assertTrue(parks2() >= 1)
    }

    // ---- the head unit's picture (2026-12-14 car test: the head unit drops the box session when the owner leaves) ----

    private val hu = MutableStateFlow<Boolean?>(null)
    private val ticks3 = Channel<Unit>(Channel.UNLIMITED)
    private val link3 = RecLink()
    private val guard3 = VehiclePollingGuard(
        link3, phase, carClosedFlow, scope, speed, { now }, { lastTouch }, screenOff, focus,
        v12mV = v12, chargingEvidence = { charging }, lockGate = gateBit, headUnitShown = hu,
    ) { ms -> ticks3.receive() }

    private fun parks3() = link3.calls.count { it == "park" }
    private fun resumes3() = link3.calls.count { it == "resume" }
    private fun tick3(afterMs: Long = 1_000L) { now += afterMs; guard3.checkParked() }

    @Test
    fun headUnitLostSilencesAtOnceWithoutWaitingForACheck() {
        guard3.start()
        phase.value = EvPhase.NAVIGATING
        hu.value = false
        assertEquals(1, parks3())
        assertTrue(link3.standstillParked.value)
    }

    @Test
    fun anUnknownHeadUnitChangesNothing() {
        guard3.start()
        hu.value = null
        tick3(); tick3()
        assertEquals(0, parks3())
        assertFalse(link3.calls.contains("refused"))
    }

    @Test
    fun thePictureComingBackDoesNotResume() {
        guard3.start()
        hu.value = false
        hu.value = true
        repeat(5) { tick3() }
        assertEquals(0, resumes3())
        assertTrue(link3.standstillParked.value)
    }

    @Test
    fun aTouchAfterThePictureIsBackResumesAndAsksTheTripAnew() {
        guard3.start()
        phase.value = EvPhase.NAVIGATING
        hu.value = false
        hu.value = true
        link3.calls.clear()
        lastTouch = now + 1
        tick3()
        assertEquals(listOf("resume", "want:ev-trip:DRIVING"), link3.calls)
    }

    @Test
    fun aTouchWhileThePictureIsGoneDoesNotResumeAndIsUsedUp() {
        guard3.start()
        hu.value = false
        lastTouch = now + 1
        tick3()
        assertEquals(0, resumes3())
        hu.value = true
        tick3()
        assertEquals("that touch is used up", 0, resumes3())
        lastTouch = now + 1
        tick3()
        assertEquals(1, resumes3())
    }

    @Test
    fun movingResumesOnlyWithThePicture() {
        guard3.start()
        hu.value = false
        speed.value = 5f
        assertEquals(0, resumes3())
        hu.value = true
        speed.value = null
        speed.value = 5f
        assertEquals(1, resumes3())
    }

    @Test
    fun theResumeButtonIsRefusedWhileThePictureIsGone() {
        guard3.start()
        hu.value = false
        link3.resumePolling()
        assertTrue(link3.calls.contains("refused"))
        assertTrue(link3.standstillParked.value)
    }

    @Test
    fun aFocusGainDoesNotLiftIt() {
        guard3.start()
        hu.value = false
        focus.value = false
        focus.value = true
        assertFalse("the gate says no", link3.gate())
        assertTrue(link3.standstillParked.value)
    }

    @Test
    fun theTwelveVoltRuleStillRulesAfterThePictureIsBack() {
        guard3.start()
        v12.value = 14_800
        hu.value = false
        v12.value = 13_200                                      // 12 V silence while the screen is off
        hu.value = true
        lastTouch = now + 1
        tick3()                                                  // picture back, touch, but 12 V low: refused
        assertEquals(0, resumes3())
        v12.value = 14_800
        lastTouch = now + 1
        tick3()
        assertEquals(1, resumes3())
    }

    @Test
    fun theHeadUnitLostTwiceParksOnce() {
        guard3.start()
        hu.value = false
        hu.value = null
        hu.value = false
        assertEquals(1, parks3())
    }

    @Test
    fun flappingNeverResumesAndParksOnce() {
        guard3.start()
        repeat(5) { hu.value = false; hu.value = true }
        repeat(3) { tick3() }
        assertEquals(1, parks3())
        assertEquals(0, resumes3())
    }

    @Test
    fun theParkedRuleOfThirtySecondsStillWorksWithAnUnknownHeadUnit() {
        guard3.start()
        tick3(29_000)
        assertEquals(0, parks3())
        tick3(1_000)
        assertEquals(1, parks3())
        hu.value = true                                         // a head unit that is shown never lifts a time park by itself
        tick3()
        assertEquals(0, resumes3())
    }

    @Test
    fun aFocusLossAndTheLockGateAreUnchangedByTheNewInput() {
        guard3.start()
        gateBit.value = true
        assertEquals(1, parks3())
        gateBit.value = false
        lastTouch = now + 1
        tick3()
        assertEquals(1, resumes3())
        focus.value = false
        assertTrue(link3.calls.contains("allowed:false"))
    }

    // ---- 10w: a running cell check / fault code read is presence (the check takes ~90 s without a touch) ----

    @Test
    fun aRunningReadHoldsTheParkedRuleAndAShortGraceFollowsIt() {
        guard3.start()
        link3.reading = true
        repeat(100) { tick3() } // 100 s without a touch, standing still
        assertEquals("a running check is not parked", 0, parks3())
        link3.reading = false
        repeat(8) { tick3() }
        assertEquals("grace after the end", 0, parks3())
        repeat(6) { tick3() }
        assertEquals("then the parked rule applies again", 1, parks3())
    }

    @Test
    fun withoutAReadTheParkedRuleStillFiresAfterThirtySeconds() {
        guard3.start()
        repeat(29) { tick3() }
        assertEquals(0, parks3())
        repeat(3) { tick3() }
        assertEquals(1, parks3())
    }

    @Test
    fun aReadNeverKeepsTheLockGateOrTheLostHeadUnitFromSilencing() {
        guard3.start()
        link3.reading = true
        gateBit.value = true
        assertEquals("the gate silences at once, read or not", 1, parks3())
        link3.standstillParked.value = false
        gateBit.value = false
        hu.value = false
        assertEquals(2, parks3())
    }

    @Test
    fun aReadIsNoPresenceWhileTheHeadUnitIsLostOrTheGateIsClosed() {
        guard3.start()
        hu.value = false // parked now
        link3.standstillParked.value = false // pretend it was lifted
        link3.reading = true
        tick3(40_000L)
        assertEquals("with the head unit lost the read does not hold the park timer", 2, parks3())
    }

    // ---- 10s: the job extends the touch window, capped at 4 min after the last real touch; the safety silences stay immediate ----

    @Test
    fun aJobExtendsTheTouchWindowPastThirtySeconds() {
        guard3.start()
        link3.reading = true
        repeat(120) { tick3() } // 2 min after the touch, job still running
        assertEquals(0, parks3())
    }

    @Test
    fun theJobExtensionStopsFourMinutesAfterTheLastRealTouch() {
        guard3.start()
        link3.reading = true
        repeat(239) { tick3() }
        assertEquals("just under 4 min: still held", 0, parks3())
        repeat(2) { tick3() }
        assertEquals("4 min after the touch: the job no longer holds", 1, parks3())
    }

    @Test
    fun aLostHeadUnitDuringAJobSilencesAtOnce() {
        guard3.start()
        link3.reading = true
        repeat(20) { tick3() }
        hu.value = false
        assertEquals(1, parks3())
    }

    @Test
    fun aTwelveVoltDropDuringAJobSilencesAtOnce() {
        guard3.start()
        link3.reading = true
        v12.value = 14_800
        repeat(20) { tick3() }
        v12.value = 13_250
        assertEquals(1, parks3())
    }

    @Test
    fun theLockGateDuringAJobSilencesAtOnce() {
        guard3.start()
        link3.reading = true
        repeat(20) { tick3() }
        gateBit.value = true
        assertEquals(1, parks3())
    }

    @Test
    fun noJobParksAfterThirtySecondsAndTheJobEndingGivesOnlyTheShortGrace() {
        guard3.start()
        repeat(31) { tick3() }
        assertEquals(1, parks3())
    }
}
