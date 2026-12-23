package com.smsoft.carnavigationhelper.vehicle

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Safety bound A9 (10q, H8): MAX_SILENT_BATCHES unanswered requests AND SILENT_STOP_MS without a valid signal, or a car reported asleep
 * for ASLEEP_GRACE_MS without an answer, stop the polling; only focus gain or Resume restarts it. A healthy car (batch every ~7 s, Status
 * alternating ASLEEP / ACTIVE between batches) never trips it. Plus the parked dead-man at link level.
 */
class SwitchingVehicleLinkSilentBatchesTest {
    private class FakeLink : VehicleLink {
        val sent = ArrayList<ControlCommand>()
        override val source = MutableStateFlow(AdapterChoice.REAL)
        override val dataIsMock = MutableStateFlow(false)
        override val connectionState = MutableStateFlow(LinkState.DISCONNECTED)
        override val issue = MutableStateFlow<LinkIssue?>(null)
        override val status = MutableStateFlow<AdapterStatus?>(null)
        override val deviceInfo = MutableStateFlow<DeviceInfo?>(null)
        override val signals = MutableStateFlow<Map<Int, SignalState>>(emptyMap())
        override val cellBlock = MutableStateFlow<CellBlockState>(CellBlockState.Idle)
        override val mock: MockControl? = null
        override fun connect() { connectionState.value = LinkState.CONNECTED }
        override fun disconnect() { connectionState.value = LinkState.DISCONNECTED }
        override fun requestCellBlock() {}
        override fun send(command: ControlCommand) { sent += command }
        override fun silence() { sent += ControlCommand.SetPollProfile(PollProfile.OFF) }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val mockLink = FakeLink().also { it.source.value = AdapterChoice.MOCK }
    private val real = FakeLink()
    private val choice = MutableStateFlow<AdapterChoice?>(AdapterChoice.REAL)
    private val ticks = Channel<Unit>(Channel.UNLIMITED)
    private var waiting = 0
    private var mono = 0L
    private val focus = MutableStateFlow(true)
    private val link = SwitchingVehicleLink(
        scope, choice, mockLink, real,
        { _ -> waiting++; try { ticks.receive() } finally { waiting-- } },
        focus, monoMs = { mono },
    )
    private var stamp = 0L

    @After
    fun tearDown() { scope.cancel() }

    // One ticker interval: 2 s
    private fun tick() { mono += 2_000; fire() }
    private fun fire() { if (waiting > 0) ticks.trySend(Unit) }
    private fun set(p: PollProfile) = ControlCommand.SetPollProfile(p)
    private fun off() = set(PollProfile.OFF)
    private fun requests() = real.sent.count { it == set(PollProfile.DASHBOARD) }

    // 46 s of nothing: past SILENT_STOP_MS
    private fun stopIt() = repeat(23) { tick() }

    private fun answer() {
        stamp += 1000
        real.signals.value = mapOf(
            SignalIds.SOC_DISPLAY to SignalState(SignalIds.SOC_DISPLAY, QualityState.VALID, QualitySource.UDS, 0, 80.0, 0L, stamp),
        )
    }

    private fun status(car: CarState, profile: PollProfile = PollProfile.OFF) {
        real.status.value = AdapterStatus(2, 1, car.value, 0, 12_000, 100, 0, profile.value, 0)
    }

    private fun start() {
        link.connect()
        link.wantPolling("screen", PollProfile.DASHBOARD)
    }

    @Test
    fun healthyCarWithAnAnswerEveryBatchStaysOnForever() {
        start()
        repeat(50) { answer(); tick() }
        assertEquals(51, requests())
        assertTrue(real.sent.none { it == off() })
    }

    @Test
    fun occasionalSingleMissesNeverTripIt() {
        start()
        repeat(20) { i -> if (i % 3 == 2) answer(); tick() }
        assertEquals(21, requests())
        assertTrue(real.sent.none { it == off() })
    }

    @Test
    fun threeEmptyTicksAloneNoLongerStopAHealthyCarWithASlowBatchCadence() {
        assertEquals(3, SwitchingVehicleLink.MAX_SILENT_BATCHES)
        start()
        repeat(10) { tick() }                    // 20 s without an answer: a slow batch, not a silent car
        assertTrue(real.sent.none { it == off() })
        assertEquals(11, requests())
    }

    @Test
    fun noAnswerForTheQuietTimeStopsAndSendsOffOnce() {
        assertEquals(45_000L, SwitchingVehicleLink.SILENT_STOP_MS)
        start()
        repeat(22) { tick() }                    // 44 s
        assertTrue(real.sent.none { it == off() })
        tick()                                   // 46 s: stop, no further request
        assertEquals(23, requests())
        assertEquals(1, real.sent.count { it == off() })
        tick(); tick()
        assertEquals(23, requests())
        assertEquals(1, real.sent.count { it == off() })
    }

    @Test
    fun observedSequenceBatchEverySevenSecondsWithAsleepStatusBetweenBatchesNeverStops() {
        start()
        // 10 minutes in 1 s steps: ticker every 2 s; a batch answers at second 6 of every 7 (status ACTIVE while it runs, ASLEEP / OFF between)
        for (t in 1..600) {
            mono += 1_000
            when (t % 7) {
                0, 1, 2, 3 -> status(CarState.ASLEEP, PollProfile.OFF)
                4, 5 -> status(CarState.AWAKE_PARKED, PollProfile.DASHBOARD)
                6 -> { status(CarState.AWAKE_PARKED, PollProfile.DASHBOARD); answer() }
            }
            if (t % 2 == 0) fire()
        }
        assertTrue("healthy car stopped", real.sent.none { it == off() })
        assertTrue(requests() > 250)
    }

    @Test
    fun theSameSequenceWithSlowBatchesOfSixteenSecondsAndAnAsleepStatusStaysOn() {
        start()
        for (t in 1..600) {
            mono += 1_000
            status(CarState.ASLEEP, PollProfile.OFF)
            if (t % 25 == 24) answer()           // 16 s spacing plus a batch of ~9 s
            if (t % 2 == 0) fire()
        }
        assertTrue("healthy car stopped", real.sent.none { it == off() })
    }

    @Test
    fun anAnswerBetweenMissesResetsTheQuietClock() {
        start()
        repeat(20) { tick() }                    // 40 s of nothing
        answer()
        tick()
        repeat(20) { tick() }                    // 40 s more
        assertTrue(real.sent.none { it == off() })
        repeat(3) { tick() }                     // past 45 s after the last answer
        assertEquals(1, real.sent.count { it == off() })
    }

    @Test
    fun aBatchTheAdapterStillRunsIsNotCountedAsUnanswered() {
        start()
        status(CarState.AWAKE_PARKED, PollProfile.DASHBOARD)
        repeat(5) { tick() }                     // 10 s, the batch is still running
        assertTrue(real.sent.none { it == off() })
        status(CarState.AWAKE_PARKED, PollProfile.OFF)   // the batch is over and nothing answered: now the quiet time counts
        repeat(17) { tick() }                    // 44 s in all
        assertTrue(real.sent.none { it == off() })
        repeat(2) { tick() }
        assertEquals(1, real.sent.count { it == off() })
    }

    @Test
    fun aCarReportedAsleepAndSilentStopsAfterTheGraceNotAtTheNextBatch() {
        assertEquals(30_000L, SwitchingVehicleLink.ASLEEP_GRACE_MS)
        start()
        status(CarState.ASLEEP)
        repeat(14) { tick() }                    // 28 s
        assertTrue(real.sent.none { it == off() })
        repeat(2) { tick() }                     // 32 s
        assertEquals(1, real.sent.count { it == off() })
    }

    @Test
    fun aStaleAsleepStatusDoesNotStopACarThatAnswers() {
        start()
        status(CarState.ASLEEP)
        answer()
        repeat(50) { answer(); tick() }
        assertTrue(real.sent.none { it == off() })
    }

    @Test
    fun anAsleepStatusBetweenBatchesDoesNotStopACarThatAnswersEveryEightSeconds() {
        start()
        status(CarState.ASLEEP)
        repeat(100) { i -> if (i % 4 == 3) answer(); tick() }
        assertTrue(real.sent.none { it == off() })
    }

    @Test
    fun theFirstRequestIsNeverBlockedByAnAsleepStatus() {
        status(CarState.ASLEEP)
        start()
        assertEquals(1, requests())
    }

    @Test
    fun resumeNeedsAFocusGainOrTheResumeButtonNeverAnAutomaticRestart() {
        start()
        stopIt()
        val before = real.sent.size
        assertTrue(link.pollingParked.value)     // the screen wish is parked: the Resume button shows
        tick(); tick()
        real.connectionState.value = LinkState.DISCONNECTED   // a reconnect does not ask either
        real.connectionState.value = LinkState.CONNECTED
        tick()
        link.wantPolling("ev-trip", null)
        assertEquals(before, real.sent.size)
        // the Resume button
        link.resumePolling()
        assertEquals(set(PollProfile.DASHBOARD), real.sent.last())
        assertEquals(before + 1, real.sent.size)
        // asking again after a resume starts with a clean count: a few misses do not stop it
        tick(); tick()
        assertEquals(1, real.sent.count { it == off() })
        // stopped again, then a focus loss and gain also resume
        stopIt()
        assertEquals(2, real.sent.count { it == off() })
        focus.value = false
        focus.value = true
        assertEquals(set(PollProfile.DASHBOARD), real.sent.last())
    }

    // ---- parked dead-man at link level (parkSilence): like a focus loss, but only the Resume button / a focus gain lifts it ----

    @Test
    fun parkSilenceSendsOffParksTheScreenWishAndClosesTheGate() {
        start()
        val n = requests()
        link.parkSilence()
        assertTrue(link.standstillParked.value)
        assertTrue(link.pollingParked.value)
        assertEquals(1, real.sent.count { it == off() })
        tick(); tick()
        link.wantPolling("ev-trip", PollProfile.DRIVING)             // a wish made meanwhile does not ask either
        link.send(ControlCommand.SetPollProfile(PollProfile.DASHBOARD))
        assertEquals(n, requests())
        assertEquals(1, real.sent.count { it == off() })
        link.parkSilence()                                            // idempotent
        assertEquals(1, real.sent.count { it == off() })
    }

    @Test
    fun resumePollingLiftsTheParkAndTheScreenAsksAgain() {
        start()
        link.parkSilence()
        link.resumePolling()
        assertFalse(link.standstillParked.value)
        assertEquals(set(PollProfile.DASHBOARD), real.sent.last())
    }

    @Test
    fun aFocusGainAlsoLiftsThePark() {
        start()
        link.parkSilence()
        focus.value = false
        focus.value = true
        assertFalse(link.standstillParked.value)
        assertEquals(set(PollProfile.DASHBOARD), real.sent.last())
    }

    @Test
    fun aResumeGateThatSaysNoKeepsTheParkUntilItSaysYes() {
        start()
        var open = false
        link.setResumeGate { open }
        link.parkSilence()
        link.resumePolling()
        assertTrue(link.standstillParked.value)
        focus.value = false
        focus.value = true                                            // a focus gain alone does not lift it either
        assertTrue(link.standstillParked.value)
        val n = requests()
        link.send(ControlCommand.SetPollProfile(PollProfile.DASHBOARD))
        assertEquals("the hard gate stays closed", n, requests())
        open = true
        link.resumePolling()
        assertFalse(link.standstillParked.value)
        assertEquals(set(PollProfile.DASHBOARD), real.sent.last())
    }
}
