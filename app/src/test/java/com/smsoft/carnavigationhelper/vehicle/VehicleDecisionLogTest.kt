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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleDecisionLogTest {
    private var now = 1_000_000L
    private val lines = ArrayList<String>()
    private val log = VehicleDecisionLog({ now }, { lines += it })
    private val ctx = VehicleDecisionLog.Context(gpsMps = 0.04f, vehicleKmh = 12.5f, v12mV = 12410, stillS = 31, touchS = 45)

    @Test
    fun aPauseLineCarriesReasonSpeedsV12AndAges() {
        log.pause(VehicleDecisionLog.PARKED, ctx)
        assertEquals("veh-guard: PAUSE parked gps=0.0m/s veh=12.5km/h v12=12.41V still=31s touch=45s", lines.single())
    }

    @Test
    fun unknownValuesAreDashes() {
        log.lift(VehicleDecisionLog.TOUCH, VehicleDecisionLog.Context(null, null, null, null, null))
        assertEquals("veh-guard: LIFT touch gps=- veh=- v12=- still=- touch=-", lines.single())
    }

    @Test
    fun refusalsAndSkipsAreNamed() {
        log.refused("LIFT", VehicleDecisionLog.V12, ctx)
        log.skipped("PAUSE", VehicleDecisionLog.DRIVING_EVIDENCE, ctx)
        assertTrue(lines[0].startsWith("veh-guard: LIFT refused 12V "))
        assertTrue(lines[1].startsWith("veh-guard: PAUSE skipped driving-evidence "))
    }

    @Test
    fun theSameDecisionIsNotRepeatedWithinTenSecondsButADifferentOneIs() {
        log.skipped("PAUSE", VehicleDecisionLog.DRIVING_EVIDENCE, ctx)
        now += 1_000
        log.skipped("PAUSE", VehicleDecisionLog.DRIVING_EVIDENCE, ctx)
        log.pause(VehicleDecisionLog.V12, ctx)
        assertEquals(2, lines.size)
        now += 10_000
        log.skipped("PAUSE", VehicleDecisionLog.DRIVING_EVIDENCE, ctx)
        assertEquals(3, lines.size)
    }

    @Test
    fun theStatusLineIsCompactAndHasTheFields() {
        val line = VehicleDecisionLog.statusLine(9, 12, 1_900, LinkState.CONNECTED, parked = false, paused = true, ref83 = 3, ref84 = 2)
        assertEquals("veh: sig=9/12 newest=1s link=CONNECTED parked=0 paused=1 ref83=3 ref84=2", line)
        assertEquals(
            "veh: sig=0/0 newest=- link=WAITING_RETRY parked=1 paused=0 ref83=0 ref84=0",
            VehicleDecisionLog.statusLine(0, 0, null, LinkState.WAITING_RETRY, true, false, 0, 0),
        )
        assertTrue(line.length < 100)
    }

    // ---- the ticker ----

    private class StubLink : VehicleLink {
        override val source = MutableStateFlow(AdapterChoice.REAL)
        override val dataIsMock = MutableStateFlow(false)
        override val connectionState = MutableStateFlow(LinkState.DISCONNECTED)
        override val issue = MutableStateFlow<LinkIssue?>(null)
        override val status = MutableStateFlow<AdapterStatus?>(null)
        override val deviceInfo = MutableStateFlow<DeviceInfo?>(null)
        override val signals = MutableStateFlow<Map<Int, SignalState>>(emptyMap())
        override val cellBlock = MutableStateFlow<CellBlockState>(CellBlockState.Idle)
        override val mock: MockControl? = null
        override val controlResults = MutableSharedFlow<ControlResult>(extraBufferCapacity = 16)
        override fun connect() {}
        override fun disconnect() {}
        override fun requestCellBlock() {}
        override fun send(command: ControlCommand) {}
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() { scope.cancel() }

    @Test
    fun theTickerSaysNothingForADeadLinkAndCountsRefusalsAndFreshSignals() {
        val link = StubLink()
        val clock = FakeClock(100_000)
        val ticker = VehicleDiagTicker(link, clock, { lines += it }, scope, intervalMs = 3_600_000L)
        ticker.start()
        assertNull(ticker.line())
        link.connectionState.value = LinkState.CONNECTED
        val soc = SignalState(SignalIds.SOC_DISPLAY, QualityState.VALID, QualitySource.UDS, 0, 50.0, 0L, 99_000)
        val old = SignalState(SignalIds.HV_POWER, QualityState.VALID, QualitySource.UDS, 0, 1.0, 0L, 10_000)
        link.signals.value = mapOf(SignalIds.SOC_DISPLAY to soc, SignalIds.HV_POWER to old)
        link.controlResults.tryEmit(ControlResult(0x01, 0x83))
        link.controlResults.tryEmit(ControlResult(0x02, 0x84))
        link.controlResults.tryEmit(ControlResult(0x02, 0x84))
        link.controlResults.tryEmit(ControlResult(0x02, 0x00))
        assertEquals("veh: sig=1/2 newest=1s link=CONNECTED parked=0 paused=0 ref83=1 ref84=2", ticker.line())
    }

    // ---- the guard writes its decisions ----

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
        override val standstillParked = MutableStateFlow(false)
        override fun parkSilence() { standstillParked.value = true }
        var gate: () -> Boolean = { true }
        override fun setResumeGate(gate: () -> Boolean) { this.gate = gate }
        override fun resumePolling() { if (!standstillParked.value || gate()) standstillParked.value = false }
    }

    private val link = RecLink()
    private var gnow = 10_000_000L
    private var lastTouch = gnow
    private val gps = MutableStateFlow<Float?>(null)
    private val kmh = MutableStateFlow<Float?>(null)
    private val v12 = MutableStateFlow<Int?>(null)
    private val lockGate = MutableStateFlow(false)
    private val ticks = Channel<Unit>(Channel.UNLIMITED)
    private val glines = ArrayList<String>()
    private val guard = VehiclePollingGuard(
        link, MutableStateFlow(EvPhase.IDLE), MutableSharedFlow(), scope, gps, { gnow }, { lastTouch }, MutableSharedFlow(), MutableStateFlow(true),
        v12mV = v12, lockGate = lockGate, vehicleKmh = kmh,
        diag = VehicleDecisionLog({ gnow }, { glines += it }),
    ) { ticks.receive() }

    private fun tick(ms: Long) { gnow += ms; guard.checkParked() }

    @Test
    fun theParkedSilenceAndTheTouchLiftAreLoggedWithReasonAndSpeeds() {
        guard.start()
        gps.value = 0.0f
        v12.value = 14_200
        tick(31_000)
        assertTrue(glines.toString(), glines.any { it.startsWith("veh-guard: PAUSE parked gps=0.0m/s veh=- v12=14.20V still=") })
        assertTrue(link.standstillParked.value)
        lastTouch = gnow + 1
        gnow += 1_000
        guard.checkParked()
        assertFalse(link.standstillParked.value)
        assertNotNull(glines.firstOrNull { it.startsWith("veh-guard: LIFT touch ") })
    }

    @Test
    fun aLockGateSilenceIsLoggedAndALiftIsRefusedWhileItHolds() {
        guard.start()
        lockGate.value = true
        assertTrue(glines.toString(), glines.any { it.startsWith("veh-guard: PAUSE lockgate ") })
        assertFalse(guard.liftAllowed())
        assertTrue(glines.toString(), glines.any { it.startsWith("veh-guard: LIFT refused lockgate ") })
    }

    @Test
    fun aDrivingCarSkipsTheTwelveVoltSilenceAndTheLogSaysDrivingEvidence() {
        guard.start()
        kmh.value = 50f
        gps.value = 14f
        v12.value = 13_200 // the locked plateau: the 12 V rule would silence a parked car
        assertFalse(link.standstillParked.value)
        assertTrue(glines.toString(), glines.any { it.startsWith("veh-guard: PAUSE skipped driving-evidence ") && it.contains("gps=14.0m/s veh=50.0km/h") })
    }

    @Test
    fun aTwelveVoltSilenceOnAParkedCarIsLoggedAndTheLiftIsRefusedAtALowVoltage() {
        guard.start()
        gps.value = 0f
        v12.value = 13_200
        assertTrue(glines.toString(), glines.any { it.startsWith("veh-guard: PAUSE 12V ") && it.contains("v12=13.20V") })
        assertFalse(guard.liftAllowed())
        assertTrue(glines.toString(), glines.any { it.startsWith("veh-guard: LIFT refused 12V ") })
    }

    @Test
    fun theLogIsOptionalAndTheGuardWorksWithoutIt() {
        val plain = VehiclePollingGuard(
            RecLink(), MutableStateFlow(EvPhase.IDLE), MutableSharedFlow(), scope, gps, { gnow }, { lastTouch }, MutableSharedFlow(), MutableStateFlow(true),
        ) { ticks.receive() }
        plain.start()
        plain.checkParked()
    }
}
