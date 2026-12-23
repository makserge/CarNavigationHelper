package com.smsoft.carnavigationhelper.vehicle

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SwitchingVehicleLinkTest {
    private class FakeLink(choice: AdapterChoice) : VehicleLink {
        val log = ArrayList<String>()
        val sent = ArrayList<ControlCommand>()
        override val source = MutableStateFlow(choice)
        override val dataIsMock = MutableStateFlow(choice == AdapterChoice.MOCK)
        override val connectionState = MutableStateFlow(LinkState.DISCONNECTED)
        override val issue = MutableStateFlow<LinkIssue?>(null)
        override val status = MutableStateFlow<AdapterStatus?>(null)
        override val deviceInfo = MutableStateFlow<DeviceInfo?>(null)
        override val signals = MutableStateFlow<Map<Int, SignalState>>(emptyMap())
        override val cellBlock = MutableStateFlow<CellBlockState>(CellBlockState.Idle)
        override val mock: MockControl? = null
        override fun connect() {
            log += "connect"
            connectionState.value = LinkState.CONNECTED
        }

        override fun disconnect() {
            log += "disconnect"
            connectionState.value = LinkState.DISCONNECTED
        }

        override fun requestCellBlock() {
            log += "cells"
        }

        override fun send(command: ControlCommand) {
            log += "send"
            sent += command
        }

        val gate = ArrayList<Boolean>()
        var silences = 0
        override fun setCanAllowed(allowed: Boolean) { gate += allowed }
        override fun silence() { silences++; sent += ControlCommand.SetPollProfile(PollProfile.OFF) }
        val dtcAsked = ArrayList<Int>()
        override fun requestDtc(ecu: Int) { dtcAsked += ecu }
        var reconnects = 0
        override fun reconnectNow() { reconnects++ }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val mockLink = FakeLink(AdapterChoice.MOCK)
    private val realLink = FakeLink(AdapterChoice.REAL)
    private val choice = MutableStateFlow<AdapterChoice?>(null)
    // The ticker's waits are stepped by hand: each tickerDelay call records its length and suspends until tick()
    private val waits = ArrayList<Long>()
    private val ticks = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    // A tick only counts when a ticker is waiting for it: a step taken while none runs must not be kept for the next one
    private var waiting = 0
    private fun newLink(allowed: kotlinx.coroutines.flow.Flow<Boolean> = kotlinx.coroutines.flow.flowOf(true)) =
        SwitchingVehicleLink(scope, choice, mockLink, realLink, { ms ->
            waits += ms
            waiting++
            try { ticks.receive() } finally { waiting-- }
        }, allowed)
    private val link = newLink()
    private fun tick() { if (waiting > 0) ticks.trySend(Unit) }
    private fun off() = ControlCommand.SetPollProfile(PollProfile.OFF)
    private fun set(p: PollProfile) = ControlCommand.SetPollProfile(p)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun nothingConnectsBeforeTheSettingIsKnownThenTheChosenLinkDoes() {
        link.connect()
        assertEquals(emptyList<String>(), mockLink.log)
        assertEquals(emptyList<String>(), realLink.log)
        choice.value = AdapterChoice.REAL
        assertEquals(false, mockLink.log.contains("connect")) // a user with the real adapter never sees the mock start
        assertEquals(listOf("connect"), realLink.log)
        assertEquals(AdapterChoice.REAL, link.source.value)
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
    }

    @Test
    fun defaultIsMockAndSwitchingDisconnectsTheOldLinkFirst() {
        choice.value = AdapterChoice.MOCK
        link.connect()
        assertEquals(listOf("connect"), mockLink.log)
        assertEquals(AdapterChoice.MOCK, link.source.value)
        choice.value = AdapterChoice.REAL
        assertEquals(listOf("connect", "disconnect"), mockLink.log)
        assertEquals(listOf("connect"), realLink.log)
        assertEquals(AdapterChoice.REAL, link.source.value)
        link.requestCellBlock()
        link.send(ControlCommand.RequestSnapshot)
        assertEquals(listOf("connect", "cells", "send"), realLink.log)
        link.disconnect()
        assertEquals(listOf("connect", "cells", "send", "disconnect"), realLink.log)
    }

    @Test
    fun flowsFollowTheActiveLink() {
        choice.value = AdapterChoice.REAL
        realLink.issue.value = LinkIssue(LinkProblem.NOT_PAIRED)
        assertEquals(LinkProblem.NOT_PAIRED, link.issue.value!!.problem)
        choice.value = AdapterChoice.MOCK
        assertNull(link.issue.value)
        mockLink.dataIsMock.value = false
        assertEquals(false, link.dataIsMock.value)
    }

    @Test
    fun notConnectedMeansNoConnectOnSwitch() {
        choice.value = AdapterChoice.MOCK
        choice.value = AdapterChoice.REAL
        assertEquals(emptyList<String>(), realLink.log)
    }

    // ---- polling wishes (2026-12-04): one batch per request, asked again while somebody wants data ----

    @Test
    fun aWishIsSentWhenTheLinkIsUpAndNeverBefore() {
        choice.value = AdapterChoice.REAL
        link.wantPolling("screen", PollProfile.DASHBOARD)                  // the link is not up yet: nothing goes out
        assertEquals(emptyList<ControlCommand>(), realLink.sent)
        link.connect()                                                      // up: the wish is applied
        assertEquals(listOf<ControlCommand>(set(PollProfile.DASHBOARD)), realLink.sent)
    }

    @Test
    fun dashboardAsksEveryBatchIntervalAndStopsWithOneOff() {
        choice.value = AdapterChoice.REAL
        link.connect()
        link.wantPolling("screen", PollProfile.DASHBOARD)
        assertEquals(listOf(SwitchingVehicleLink.BATCH_INTERVAL_ALL_MS), waits)
        // the car answers every batch (without any answer the A9 bound stops the polling after 3 batches)
        for (i in 1..3) {
            realLink.signals.value = mapOf(1 to SignalState(1, QualityState.VALID, QualitySource.UDS, 0, 1.0, 0L, i.toLong()))
            tick()
        }
        assertEquals(List(4) { set(PollProfile.DASHBOARD) }, realLink.sent)
        assertEquals(List(4) { SwitchingVehicleLink.BATCH_INTERVAL_ALL_MS }, waits)
        realLink.sent.clear()
        link.wantPolling("screen", null)
        assertEquals(listOf<ControlCommand>(off()), realLink.sent)
        tick(); tick()                                                      // nothing is asked after that
        assertEquals(listOf<ControlCommand>(off()), realLink.sent)
    }

    @Test
    fun evTripAsksEveryEvIntervalForTheDrivingSet() {
        choice.value = AdapterChoice.REAL
        link.connect()
        link.wantPolling("ev-trip", PollProfile.DRIVING)
        tick(); tick()
        assertEquals(List(3) { set(PollProfile.DRIVING) }, realLink.sent)
        assertEquals(List(3) { SwitchingVehicleLink.BATCH_INTERVAL_EV_MS }, waits)
    }

    @Test
    fun dashboardWinsOverDrivingAndTheTripKeepsTheSetWhenTheScreenLeaves() {
        choice.value = AdapterChoice.REAL
        link.connect()
        link.wantPolling("ev-trip", PollProfile.DRIVING)
        link.wantPolling("screen", PollProfile.DASHBOARD)                   // the stronger set at once, slower rhythm
        assertEquals(listOf<ControlCommand>(set(PollProfile.DRIVING), set(PollProfile.DASHBOARD)), realLink.sent)
        assertEquals(SwitchingVehicleLink.BATCH_INTERVAL_ALL_MS, waits.last())
        link.wantPolling("screen", null)                                    // the trip still wants data: no OFF, back to its set
        assertEquals(set(PollProfile.DRIVING), realLink.sent.last())
        assertEquals(3, realLink.sent.size)
        assertEquals(SwitchingVehicleLink.BATCH_INTERVAL_EV_MS, waits.last())
        link.wantPolling("ev-trip", null)
        assertEquals(off(), realLink.sent.last())
    }

    @Test
    fun aClosedCarSendsOffAtOnceAndNothingAfter() {
        choice.value = AdapterChoice.REAL
        link.connect()
        link.wantPolling("screen", PollProfile.DASHBOARD)
        link.wantPolling("ev-trip", PollProfile.DRIVING)
        realLink.sent.clear()
        link.carClosed()
        assertEquals(listOf<ControlCommand>(off()), realLink.sent)
        tick(); tick()
        realLink.connectionState.value = LinkState.DISCONNECTED            // the link drops and comes back: no wish is left
        realLink.connectionState.value = LinkState.CONNECTED
        tick()
        assertEquals(listOf<ControlCommand>(off()), realLink.sent)
        // 2026-12-14: a closed car is a latch. A screen entered again does not ask (only a real focus gain clears it)
        link.wantPolling("screen", PollProfile.DASHBOARD)
        assertEquals(listOf<ControlCommand>(off()), realLink.sent)
    }

    @Test
    fun nothingIsAskedWhileDisconnectedOrPausedAndAReconnectAsksAgain() {
        choice.value = AdapterChoice.REAL
        link.connect()
        link.wantPolling("screen", PollProfile.DASHBOARD)
        realLink.sent.clear()
        realLink.connectionState.value = LinkState.DISCONNECTED            // lost: the ticker stops, no OFF either
        tick(); tick()
        assertEquals(emptyList<ControlCommand>(), realLink.sent)
        realLink.connectionState.value = LinkState.CONNECTED               // back with the standing wish: asked at once
        assertEquals(listOf<ControlCommand>(set(PollProfile.DASHBOARD)), realLink.sent)
        link.setPaused("ota", true)                                         // paused: link down, nothing asked
        realLink.sent.clear()
        tick(); tick()
        assertEquals(emptyList<ControlCommand>(), realLink.sent)
        link.setPaused("ota", false)                                        // resumed: connect, then asked again
        assertEquals(listOf<ControlCommand>(set(PollProfile.DASHBOARD)), realLink.sent)
    }

    @Test
    fun theSameWishIsNotSentTwiceAtOnce() {
        choice.value = AdapterChoice.REAL
        link.connect()
        link.wantPolling("screen", PollProfile.DASHBOARD)
        link.wantPolling("screen", PollProfile.DASHBOARD)
        assertEquals(1, realLink.sent.size)
    }

    @Test
    fun suspendDropsEveryWishSendsOffAndTheTouchGivesTheScreenWishBack() {
        choice.value = AdapterChoice.REAL
        link.connect()
        link.wantPolling("screen", PollProfile.DASHBOARD)
        link.wantPolling("ev-trip", PollProfile.DRIVING)
        realLink.sent.clear()
        link.suspendPolling()
        assertEquals(listOf<ControlCommand>(off()), realLink.sent)
        tick(); tick()
        assertEquals("nothing asks again", 1, realLink.sent.size)
        link.resumePolling()
        assertEquals(set(PollProfile.DASHBOARD), realLink.sent.last())   // only the screen wish returns
        link.wantPolling("screen", null)
        assertEquals(off(), realLink.sent.last())
        link.suspendPolling(); link.resumePolling()                      // nothing parked: nothing comes back
        assertEquals(off(), realLink.sent.last())
    }

    // 10v: the Resume button reconnects at once when the link is down, and polls as soon as it is up
    @Test
    fun resumeAfterAParkReconnectsAtOnceWhenTheLinkIsDownAndPollsWhenItIsUp() {
        choice.value = AdapterChoice.REAL
        link.connect()
        link.wantPolling("screen", PollProfile.DASHBOARD)
        link.parkSilence()
        realLink.connectionState.value = LinkState.WAITING_RETRY // the link went down while parked
        realLink.sent.clear()
        link.resumePolling()
        assertEquals("reconnect requested", 1, realLink.reconnects)
        realLink.connectionState.value = LinkState.CONNECTED // it is up: the standing wish asks at once
        assertEquals(set(PollProfile.DASHBOARD), realLink.sent.last())
    }

    @Test
    fun resumeDoesNotReconnectWhenTheLinkIsUpOrTheResumeGateRefuses() {
        choice.value = AdapterChoice.REAL
        link.connect()
        link.wantPolling("screen", PollProfile.DASHBOARD)
        link.parkSilence()
        link.resumePolling()
        assertEquals("link is up: nothing to reconnect", 0, realLink.reconnects)
        link.parkSilence()
        realLink.connectionState.value = LinkState.WAITING_RETRY
        var ok = false
        link.setResumeGate { ok } // 12 V rule / head unit not shown
        link.resumePolling()
        assertEquals("the 12 V / head-unit rule refuses: no reconnect, no polling", 0, realLink.reconnects)
        ok = true
        link.resumePolling()
        assertEquals(1, realLink.reconnects)
    }

    @Test
    fun aScreenLeftWhileSuspendedIsNotRestored() {
        choice.value = AdapterChoice.REAL
        link.connect()
        link.wantPolling("screen", PollProfile.DASHBOARD)
        link.suspendPolling()
        link.wantPolling("screen", null)
        realLink.sent.clear()
        link.resumePolling()
        assertEquals(emptyList<ControlCommand>(), realLink.sent)
    }

    @Test
    fun aClosedCarForgetsTheParkedWish() {
        choice.value = AdapterChoice.REAL
        link.connect()
        link.wantPolling("screen", PollProfile.DASHBOARD)
        link.suspendPolling()
        link.carClosed()
        realLink.sent.clear()
        link.resumePolling()
        assertEquals(emptyList<ControlCommand>(), realLink.sent)
    }

    @Test
    fun theTickerStopsWhenTheAppLeavesTheFrontAndNothingNavigates() {
        val allowed = MutableStateFlow(true)
        val l = newLink(allowed)
        choice.value = AdapterChoice.REAL
        l.connect()
        l.wantPolling("screen", PollProfile.DASHBOARD)
        realLink.sent.clear()
        allowed.value = false                                              // last activity stopped, no trip
        assertEquals(listOf<ControlCommand>(off()), realLink.sent)
        tick(); tick()
        assertEquals(1, realLink.sent.size)
        l.wantPolling("ev-trip", PollProfile.DRIVING)                      // a wish made meanwhile is not asked either
        assertEquals(1, realLink.sent.size)
        tick()
        assertEquals(1, realLink.sent.size)
        allowed.value = true                                               // focus gained: the parked screen wish returns, the stronger set counts
        assertEquals(set(PollProfile.DASHBOARD), realLink.sent.last())
    }

    // ---- focus rule (2026-12-14): nothing asks the car unless the app has focus ----

    private fun focusLink(): Pair<SwitchingVehicleLink, MutableStateFlow<Boolean>> {
        val focus = MutableStateFlow(true)
        return newLink(focus) to focus
    }

    @Test
    fun focusLossWhilePollingSilencesAtOnceAndGatesTheLink() {
        val (l, focus) = focusLink()
        choice.value = AdapterChoice.REAL
        l.connect()
        l.wantPolling("screen", PollProfile.DASHBOARD)
        realLink.sent.clear()
        focus.value = false
        assertEquals(1, realLink.silences)
        assertEquals(listOf<ControlCommand>(off()), realLink.sent)
        assertEquals(false, realLink.gate.last())
        tick(); tick()
        assertEquals("no batch request after the silence", 1, realLink.sent.size)
    }

    @Test
    fun focusLossWhileNavigatingTheTripWishIsDroppedToo() {
        val (l, focus) = focusLink()
        choice.value = AdapterChoice.REAL
        l.connect()
        l.wantPolling("ev-trip", PollProfile.DRIVING)
        realLink.sent.clear()
        focus.value = false
        assertEquals(listOf<ControlCommand>(off()), realLink.sent)
        tick(); tick(); tick()
        assertEquals(1, realLink.sent.size)
    }

    @Test
    fun whileUnfocusedRequestsAndCanCausingSendsAreRefusedLocally() {
        val (l, focus) = focusLink()
        choice.value = AdapterChoice.REAL
        l.connect()
        focus.value = false
        realLink.sent.clear(); realLink.log.clear()
        l.requestDtc(1)
        l.requestCellBlock()
        l.send(set(PollProfile.DASHBOARD))
        l.send(ControlCommand.RequestSnapshot)
        l.send(ControlCommand.RequestCellBlock)
        l.send(ControlCommand.RequestDtc(0))
        l.checkCells()
        assertEquals(emptyList<ControlCommand>(), realLink.sent)
        assertEquals(emptyList<Int>(), realLink.dtcAsked)
        assertEquals(emptyList<String>(), realLink.log)
        l.send(off())                                                      // OFF, STOP_JOB and the rest still pass
        l.send(ControlCommand.StopJob)
        assertEquals(listOf<ControlCommand>(off(), ControlCommand.StopJob), realLink.sent)
    }

    @Test
    fun aReconnectWhileUnfocusedSendsNothing() {
        val (l, focus) = focusLink()
        choice.value = AdapterChoice.REAL
        l.connect()
        l.wantPolling("screen", PollProfile.DASHBOARD)
        focus.value = false
        realLink.sent.clear()
        realLink.connectionState.value = LinkState.DISCONNECTED
        realLink.connectionState.value = LinkState.CONNECTED
        l.wantPolling("screen", PollProfile.DASHBOARD)                     // even a new wish is only remembered
        tick(); tick()
        assertEquals(emptyList<ControlCommand>(), realLink.sent)
    }

    @Test
    fun focusGainResumesFromACleanStateWithOneBatchRequest() {
        val (l, focus) = focusLink()
        choice.value = AdapterChoice.REAL
        l.connect()
        l.wantPolling("screen", PollProfile.DASHBOARD)
        focus.value = false
        realLink.sent.clear()
        focus.value = true
        assertEquals(true, realLink.gate.last())
        assertEquals(listOf<ControlCommand>(set(PollProfile.DASHBOARD)), realLink.sent)  // the parked screen wish, once
        tick()
        assertEquals(2, realLink.sent.size)
    }

    @Test
    fun aClosedCarStaysLatchedAcrossWishesAndIsClearedOnlyByAFocusGain() {
        val (l, focus) = focusLink()
        choice.value = AdapterChoice.REAL
        l.connect()
        l.wantPolling("ev-trip", PollProfile.DRIVING)
        l.carClosed()
        realLink.sent.clear()
        l.wantPolling("ev-trip", PollProfile.DRIVING)
        l.wantPolling("screen", PollProfile.DASHBOARD)
        l.setPollingAllowed(true)                                          // already allowed: no event, no resume
        l.resumePolling()
        assertEquals(emptyList<ControlCommand>(), realLink.sent)
        l.send(set(PollProfile.DASHBOARD))
        assertEquals(emptyList<ControlCommand>(), realLink.sent)
        focus.value = false                                                // a real focus loss and gain clears the latch
        realLink.sent.clear()
        focus.value = true
        assertEquals(set(PollProfile.DASHBOARD), realLink.sent.last())
    }

    @Test
    fun focusLossCancelsARunningCheckAndSilences() {
        val (l, focus) = focusLink()
        choice.value = AdapterChoice.REAL
        l.connect()
        l.wantPolling("screen", PollProfile.DASHBOARD)
        realLink.sent.clear()
        focus.value = false
        assertEquals(1, realLink.silences)
        assertEquals(CellCheckState.Idle, l.cellCheck.value)
    }

    // ---- 2026-12-16: the next batch is asked for the moment the adapter reports the last one over ----

    private fun st(profile: PollProfile) = AdapterStatus(2, 3, 3, 0, 14_500, 100, 0, profile.value, 0)

    @Test
    fun aBatchThatEndsIsFollowedByTheNextRequestAtOnceNotAtTheNextTick() {
        choice.value = AdapterChoice.REAL
        link.connect()
        realLink.status.value = st(PollProfile.OFF)
        link.wantPolling("ev-trip", PollProfile.DRIVING)
        assertEquals(listOf<ControlCommand>(set(PollProfile.DRIVING)), realLink.sent)
        realLink.status.value = st(PollProfile.DRIVING)                    // the batch runs: nothing more
        assertEquals(1, realLink.sent.size)
        realLink.status.value = st(PollProfile.OFF)                        // the batch is over: asked again without waiting for the 2 s tick
        assertEquals(List(2) { set(PollProfile.DRIVING) }, realLink.sent)
        realLink.status.value = st(PollProfile.OFF)                        // the same status again is no new edge
        assertEquals(2, realLink.sent.size)
    }

    @Test
    fun noBatchEndRequestIsSentAfterTheWishIsGone() {
        choice.value = AdapterChoice.REAL
        link.connect()
        realLink.status.value = st(PollProfile.DRIVING)
        link.wantPolling("ev-trip", PollProfile.DRIVING)
        link.wantPolling("ev-trip", null)
        realLink.sent.clear()
        realLink.status.value = st(PollProfile.OFF)
        assertEquals(emptyList<ControlCommand>(), realLink.sent)
    }
}
