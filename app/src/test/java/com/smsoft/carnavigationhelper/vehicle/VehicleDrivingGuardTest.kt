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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-16: the guard never pauses a car that drives (GPS or vehicle speed), lifts by itself, and the vehicle speed evidence. */
class VehicleDrivingGuardTest {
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
        override fun setResumeGate(gate: () -> Boolean) { this.gate = gate }
        override fun resumePolling() {
            if (standstillParked.value && !gate()) { calls += "refused"; return }
            calls += "resume"; standstillParked.value = false
        }
        override fun setPollingAllowed(allowed: Boolean) {}
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val link = RecLink()
    private var now = 10_000_000L
    private var lastTouch = now
    private val gps = MutableStateFlow<Float?>(null)
    private val kmh = MutableStateFlow<Float?>(null)
    private val v12 = MutableStateFlow<Int?>(null)
    private val hu = MutableStateFlow<Boolean?>(null)
    private val gate = MutableStateFlow(false)
    private val ticks = Channel<Unit>(Channel.UNLIMITED)
    private val guard = VehiclePollingGuard(
        link, MutableStateFlow(EvPhase.IDLE), MutableSharedFlow(), scope, gps, { now }, { lastTouch }, MutableSharedFlow(), MutableStateFlow(true),
        v12mV = v12, lockGate = gate, headUnitShown = hu, vehicleKmh = kmh,
    ) { ticks.receive() }

    @After
    fun tearDown() { scope.cancel() }

    private fun tick(ms: Long = 1_000L) { now += ms; guard.checkParked() }
    private fun parks() = link.calls.count { it == "park" }

    // ---- moving: GPS or vehicle ----

    @Test
    fun aDrivingCarIsNeverParkedWhateverTheTouchAge() {
        guard.start()
        gps.value = 14f
        repeat(10) { tick(60_000L) }
        assertEquals(0, parks())
    }

    @Test
    fun theVehicleSpeedAloneKeepsItAliveWithoutAnyGpsFix() {
        guard.start()
        kmh.value = 50f                                // no GPS (tunnel, start): the car says it moves
        repeat(10) { tick(60_000L) }
        assertEquals(0, parks())
    }

    @Test
    fun aStandingCarWithZeroVehicleSpeedStillParksAtThirtySeconds() {
        guard.start()
        kmh.value = 0f
        tick(29_000L)
        assertEquals(0, parks())
        tick(2_000L)
        assertEquals(1, parks())
    }

    @Test
    fun theGpsGapOfATunnelDoesNotParkBefore90Seconds() {
        guard.start()
        gps.value = 20f
        tick(120_000L)
        gps.value = null                               // the fix vanished (the module turns an old fix into null)
        tick(80_000L)
        assertEquals("tunnel: the stop is not confirmed", 0, parks())
        tick(11_000L)
        assertEquals("a gap of 90 s without any reading is a parking", 1, parks())
    }

    @Test
    fun aLiveSlowFixConfirmsTheStopAndTheRedLightRuleApplies() {
        guard.start()
        gps.value = 20f
        tick(120_000L)
        gps.value = null
        tick(5_000L)
        gps.value = 0f                                 // a live reading: standing at a light
        assertEquals(VehiclePollingGuard.AFTER_DRIVE_IDLE_MS, guard.parkedLimitMs())
        tick(75_000L)
        assertEquals(1, parks())
    }

    @Test
    fun aCarThatWasNeverMovingKeepsTheThirtySecondRule() {
        guard.start()
        assertEquals(VehiclePollingGuard.PARKED_IDLE_MS, guard.parkedLimitMs())
        gps.value = null
        tick(31_000L)
        assertEquals(1, parks())
    }

    // ---- auto lift without a touch ----

    @Test
    fun aPauseLiftsByItselfWhenTheGpsShowsTheCarMovingAgain() {
        guard.start()
        tick(40_000L)
        assertEquals(1, parks())
        gps.value = 8f
        assertTrue(link.calls.contains("resume"))
        assertFalse(link.standstillParked.value)
    }

    @Test
    fun aPauseLiftsByItselfWhenOnlyTheVehicleSpeedShowsMovement() {
        guard.start()
        tick(40_000L)
        assertEquals(1, parks())
        kmh.value = 30f
        assertTrue(link.calls.contains("resume"))
    }

    @Test
    fun aCheckLoopPassLiftsTooWhenTheSpeedArrivedBeforeFocusReturned() {
        guard.start()
        tick(40_000L)
        kmh.value = 4f                                  // crawling: no lift
        tick()
        assertFalse(link.calls.contains("resume"))
        kmh.value = 40f
        assertTrue(link.calls.contains("resume"))
    }

    // ---- 12 V and the head unit never silence a moving car, but still a parked one ----

    @Test
    fun aTwelveVoltDipWhileDrivingDoesNotPause() {
        guard.start()
        gps.value = 12f
        guard.onV12(14_800)
        guard.onV12(13_500)                              // load / regen dip below 13.7 V at the adapter
        guard.onV12(12_900)
        assertEquals(0, parks())
    }

    @Test
    fun theSameDipWhileParkedStillSilences() {
        guard.start()
        gps.value = 0f
        guard.onV12(14_800)
        guard.onV12(13_200)
        assertEquals(1, parks())
    }

    @Test
    fun aTwelveVoltSilenceLiftsByMovementAtALowVoltageWithoutATouch() {
        guard.start()
        guard.onV12(14_800)
        guard.onV12(13_200)                              // parked: silenced
        assertEquals(1, parks())
        gps.value = 9f                                   // the car drives off at 13.5 V (DC-DC under load)
        guard.onV12(13_500)
        assertTrue(link.calls.contains("resume"))
        assertFalse(link.standstillParked.value)
    }

    @Test
    fun aHeadUnitFlapWhileDrivingDoesNotPauseButALossWhileStandingDoes() {
        guard.start()
        gps.value = 15f
        guard.onHeadUnit(false)
        assertEquals(0, parks())
        gps.value = 0f
        guard.onHeadUnit(false)
        assertEquals(1, parks())
    }

    @Test
    fun theAdaptersLockGateBitStillSilencesAndStillBlocksTheLiftWhileSet() {
        guard.start()
        gps.value = 15f
        guard.onLockGate(true)
        assertEquals(1, parks())
        gps.value = 16f
        assertFalse("the adapter refuses while its bit is set", link.calls.contains("resume"))
        guard.onLockGate(false)
        gps.value = 17f
        assertTrue(link.calls.contains("resume"))
    }

    // ---- the vehicle speed as evidence ----

    private fun sig(kmh: Double, receivedAt: Long, ageAtReceive: Long? = 0L, state: QualityState = QualityState.VALID, lost: Boolean = false) =
        SignalState(SignalIds.SPEED, state, QualitySource.UDS, 0, kmh, ageAtReceive, receivedAt, linkLost = lost)

    @Test
    fun theVehicleSpeedCountsOnlyWhenFreshAndValid() {
        val t = 100_000L
        assertEquals(42f, DrivingEvidence.kmh(mapOf(SignalIds.SPEED to sig(42.0, t - 3_000)), t)!!, 0.01f)
        assertNull("stale", DrivingEvidence.kmh(mapOf(SignalIds.SPEED to sig(42.0, t - 13_000)), t))
        assertNull("age at receive adds up", DrivingEvidence.kmh(mapOf(SignalIds.SPEED to sig(42.0, t - 1_000, ageAtReceive = 12_000)), t))
        assertNull("unknown age", DrivingEvidence.kmh(mapOf(SignalIds.SPEED to sig(42.0, t, ageAtReceive = null)), t))
        assertNull("link lost", DrivingEvidence.kmh(mapOf(SignalIds.SPEED to sig(42.0, t, lost = true)), t))
        assertNull("not valid", DrivingEvidence.kmh(mapOf(SignalIds.SPEED to sig(42.0, t, state = QualityState.INVALID)), t))
        assertNull("absent", DrivingEvidence.kmh(emptyMap(), t))
    }
}
