package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.mock.MockVehicleLink
import com.smsoft.carnavigationhelper.vehicle.mock.ScenarioCsv
import com.smsoft.carnavigationhelper.vehicle.mock.ScenarioSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

// Per scenario: key values at given times, and the link loss behaviour. The mock runs on a fake clock, so every
// reading is exact and repeatable. All data passes through the real encoder and decoder.
class MockVehicleLinkTest {
    private val clock = FakeClock()

    private fun link(id: Int): MockVehicleLink = MockVehicleLink(clock, Scenarios.source, scope = null, defaultScenarioId = id)

    private fun MockVehicleLink.at(seconds: Double) {
        clock.now = Math.round(seconds * 1000)
        tick()
    }

    private fun MockVehicleLink.sig(id: Int): SignalState = signals.value.getValue(id)
    private fun MockVehicleLink.value(id: Int): Double = sig(id).physical!!
    private fun MockVehicleLink.fresh(id: Int): Freshness =
        signals.value[id]?.freshness(clock.now, status.value?.pollProfile) ?: Freshness.UNAVAILABLE
    private fun MockVehicleLink.state(): AdapterState = status.value!!.adapterState!!

    private fun started(id: Int): MockVehicleLink = link(id).also { it.connect() }

    // ---- basics ----

    @Test
    fun defaultsAndMarking() {
        val l = MockVehicleLink(clock, Scenarios.source, scope = null)
        assertEquals(MockVehicleLink.DEFAULT_SCENARIO_ID, l.selection.value.scenarioId)
        assertEquals(9, l.scenarios.size)
        assertEquals(LinkState.DISCONNECTED, l.connectionState.value)
        assertEquals(AdapterChoice.MOCK, l.source.value)
        assertTrue(l.dataIsMock.value)
        l.connect()
        assertEquals(LinkState.CONNECTED, l.connectionState.value)
        // INV-17: everything the mock produces says so, at every level
        assertTrue(l.status.value!!.mock)
        assertTrue(l.deviceInfo.value!!.mock)
        assertTrue(l.signals.value.values.all { it.isMock && it.source == QualitySource.MOCK })
        assertTrue(l.store.mockSeen.value)
        assertNotNull(l.mock)
    }

    @Test
    fun everyTickGoesThroughTheDecoderWithoutLossOrRejection() {
        val l = started(3)
        for (s in 1..600) l.at(s.toDouble())
        assertEquals(0L, l.store.rejectedFrames)
        assertEquals(0L, l.store.lostFrames)
        assertEquals(23, l.signals.value.size) // the 22 signal columns of the scenario and V12_ADAPTER
    }

    @Test
    fun theSameClockReadingsGiveTheSameBytes() {
        fun run(): Pair<Map<Int, SignalState>, AdapterStatus?> {
            clock.now = 0
            val l = started(4)
            for (s in listOf(1.0, 2.0, 7.0, 300.0, 1200.0)) l.at(s)
            return l.signals.value to l.status.value
        }
        assertEquals(run(), run())
    }

    // ---- scenarios ----

    @Test
    fun parkedAsleepShowsOnlyCachedStaleValuesThenTheAdapterSleeps() {
        val l = started(1)
        assertEquals(AdapterState.LISTEN_ONLY_ASLEEP, l.state())
        assertEquals(CarState.ASLEEP, l.status.value!!.carState)
        assertEquals(CanLink.LISTEN_NO_TRAFFIC, l.status.value!!.canLink)
        assertFalse(l.status.value!!.txGateOpen)
        // cached values of unknown age: known, but never live
        assertEquals(64.0, l.value(SignalIds.SOC_DISPLAY), 1e-9)
        assertEquals(QualityState.STALE, l.sig(SignalIds.SOC_DISPLAY).state)
        assertNull(l.sig(SignalIds.SOC_DISPLAY).ageAtReceiveMs)
        for (def in SignalCatalogue.all.filter { it.id != SignalIds.V12_ADAPTER }) {
            assertNotEquals_FRESH(def.id, l)
        }
        // the adapter's own 12 V measurement is always live
        assertEquals(12.45, l.value(SignalIds.V12_ADAPTER), 1e-9)
        assertEquals(Freshness.FRESH, l.fresh(SignalIds.V12_ADAPTER))
        l.at(599.0)
        assertEquals(LinkState.CONNECTED, l.connectionState.value)
        l.at(601.0)
        assertEquals(LinkState.WAITING_RETRY, l.connectionState.value)
        assertEquals(LinkProblem.ADAPTER_ASLEEP, l.issue.value!!.problem)
        assertEquals(Freshness.STALE, l.fresh(SignalIds.V12_ADAPTER)) // link lost: nothing is live
        l.at(3600.0)
        assertEquals(LinkState.WAITING_RETRY, l.connectionState.value)
    }

    private fun assertNotEquals_FRESH(id: Int, l: MockVehicleLink) {
        assertTrue("signal $id must not be fresh while the car sleeps", l.fresh(id) != Freshness.FRESH)
    }

    @Test
    fun wakeUpQualifiesThenPolls() {
        val l = started(2)
        l.at(5.0)
        assertEquals(AdapterState.LISTEN_ONLY_ASLEEP, l.state())
        l.at(10.5)
        assertEquals(AdapterState.CAR_AWAKE_PASSIVE, l.state())
        assertEquals(CanLink.LISTEN_TRAFFIC, l.status.value!!.canLink)
        assertEquals(CarState.AWAKE_PARKED, l.status.value!!.carState)
        assertFalse(l.status.value!!.txGateOpen)
        assertEquals(0, l.status.value!!.qualifyS)
        assertEquals(14200, l.status.value!!.v12mV)
        l.at(40.0)
        assertEquals(AdapterState.CAR_AWAKE_PASSIVE, l.state())
        assertEquals(30, l.status.value!!.qualifyS) // not polling before the 30 s are through
        assertTrue(l.fresh(SignalIds.SOC_DISPLAY) != Freshness.FRESH)
        l.at(41.5)
        assertEquals(AdapterState.ACTIVE_POLLING, l.state())
        assertEquals(31, l.status.value!!.qualifyS)
        assertTrue(l.status.value!!.txGateOpen && l.status.value!!.awakeQualified)
        assertEquals(CanLink.NORMAL, l.status.value!!.canLink)
        assertEquals(Freshness.FRESH, l.fresh(SignalIds.SOC_DISPLAY))
        assertEquals(64.0, l.value(SignalIds.SOC_DISPLAY), 1e-9)
        assertEquals(0.0, l.value(SignalIds.SPEED), 1e-9)
        l.at(119.0)
        assertEquals(49.17, l.value(SignalIds.SPEED), 0.05)
        assertEquals(CarState.AWAKE_PARKED, l.status.value!!.carState) // DRIVE_STATE holds at 1 until the last row
        l.at(120.0)
        assertEquals(50.0, l.value(SignalIds.SPEED), 1e-9)
        assertEquals(CarState.READY_DRIVING, l.status.value!!.carState)
    }

    @Test
    fun driving100() {
        val l = started(3)
        l.at(1.0)
        assertEquals(AdapterState.ACTIVE_POLLING, l.state())
        assertEquals(100.0, l.value(SignalIds.SPEED), 0.01)
        assertEquals(33.15, l.value(SignalIds.HV_POWER), 0.05)
        assertEquals(85.0, l.value(SignalIds.HV_CURRENT), 0.1)
        assertEquals(CarState.READY_DRIVING, l.status.value!!.carState)
        assertEquals(0, l.status.value!!.lastError)
        assertEquals(Freshness.FRESH, l.fresh(SignalIds.SPEED))
        l.at(300.0)
        assertEquals(78.7, l.value(SignalIds.SOC_DISPLAY), 0.05) // falling
        l.at(600.0)
        assertEquals(77.4, l.value(SignalIds.SOC_DISPLAY), 1e-9)
        assertEquals(12416.7, l.value(SignalIds.ODOMETER), 1e-9)
        assertEquals(100.0, l.value(SignalIds.SPEED), 1e-9)
    }

    @Test
    fun dcFastCharge() {
        val l = started(4)
        l.at(1.0)
        assertEquals(AdapterState.CHARGING_POLLING, l.state())
        assertEquals(CarState.CHARGING_DC, l.status.value!!.carState)
        assertEquals(ChargeState.DC.value.toDouble(), l.value(SignalIds.CHARGE_STATE), 0.0)
        assertEquals(120.0, l.value(SignalIds.CHARGE_POWER), 0.1)
        assertTrue(l.value(SignalIds.HV_CURRENT) < -300) // charging: negative current
        // the bracketed (slower) CHARGING intervals apply: SOC refreshes every 10 s here, not every 5 s (a 5 s interval would have refreshed it at 6 s)
        l.at(6.0)
        assertEquals(6_000L, l.sig(SignalIds.SOC_DISPLAY).ageMs(clock.now)) // first poll was at 0 s, not refreshed at 6 s
        l.at(900.0)
        assertEquals(50.0, l.value(SignalIds.SOC_DISPLAY), 1e-9)
        l.at(1800.0)
        assertEquals(70.0, l.value(SignalIds.SOC_DISPLAY), 1e-9)
        assertEquals(60.0, l.value(SignalIds.CHARGE_POWER), 1e-9)
        assertEquals(-146.3, l.value(SignalIds.HV_CURRENT), 0.1)
    }

    @Test
    fun acCharge() {
        val l = started(5)
        l.at(1.0)
        assertEquals(CarState.CHARGING_AC, l.status.value!!.carState)
        assertEquals(ChargeState.AC.value.toDouble(), l.value(SignalIds.CHARGE_STATE), 0.0)
        assertEquals(11.0, l.value(SignalIds.CHARGE_POWER), 0.01)
        l.at(1500.0)
        assertEquals(11.0, l.value(SignalIds.CHARGE_POWER), 0.01)
        l.at(1800.0)
        assertEquals(7.4, l.value(SignalIds.CHARGE_POWER), 0.01) // rate drop at the end
        assertEquals(52.5, l.value(SignalIds.SOC_DISPLAY), 1e-9)
    }

    @Test
    fun coldBattery() {
        val l = started(6)
        l.at(1.0)
        assertEquals(-5.0, l.value(SignalIds.HV_TEMP_MIN), 0.02)
        assertTrue(l.value(SignalIds.HV_TEMP_MAX) - l.value(SignalIds.HV_TEMP_MIN) > 5) // temperature spread
        assertEquals(35.0, l.value(SignalIds.CHARGE_POWER), 0.1) // reduced power
        assertEquals(50.0, l.value(SignalIds.CELL_V_DELTA), 0.5)
        assertEquals(-8.0, l.value(SignalIds.OUTSIDE_TEMP), 0.01)
        l.at(600.0)
        assertEquals(-3.0, l.value(SignalIds.HV_TEMP_MIN), 1e-9)
        assertEquals(40.0, l.value(SignalIds.CHARGE_POWER), 1e-9)
    }

    @Test
    fun low12vEndsInTheUndervoltageGuard() {
        val l = started(7)
        assertEquals(12400, l.status.value!!.v12mV)
        assertEquals(ErrorCodes.NONE, l.status.value!!.lastError)
        l.at(450.0)
        assertEquals(12150, l.status.value!!.v12mV)
        assertEquals(12.15, l.value(SignalIds.V12_ADAPTER), 0.01)
        assertEquals(ErrorCodes.NONE, l.status.value!!.lastError)
        l.at(850.0)
        assertTrue(l.status.value!!.v12mV < 12000)
        assertEquals(ErrorCodes.UNDERVOLTAGE_GUARD, l.status.value!!.lastError)
        assertTrue(l.status.value!!.undervoltageGuard)
        l.at(901.0)
        assertEquals(11900, l.status.value!!.v12mV)
        assertEquals(AdapterState.LISTEN_ONLY_ASLEEP, l.state())
        l.at(961.0)
        assertEquals(LinkState.WAITING_RETRY, l.connectionState.value)
        assertEquals(LinkProblem.ADAPTER_ASLEEP, l.issue.value!!.problem)
    }

    @Test
    fun bleLinkLossStopsDataAndReconnectsWithoutNewQualification() {
        val l = started(8)
        l.at(30.0)
        assertEquals(61.0, l.value(SignalIds.SPEED), 0.05)
        assertEquals(Freshness.FRESH, l.fresh(SignalIds.SPEED))
        l.at(59.0)
        assertEquals(LinkState.CONNECTED, l.connectionState.value)
        val speedBefore = l.value(SignalIds.SPEED)
        val before = l.signals.value
        // link drops at 60 s
        l.at(61.0)
        assertEquals(LinkState.WAITING_RETRY, l.connectionState.value)
        // a value 2 s old is not shown as live after a link loss
        assertEquals(Freshness.STALE, l.fresh(SignalIds.SPEED))
        assertEquals(Freshness.STALE, l.fresh(SignalIds.SOC_DISPLAY))
        l.at(75.0)
        assertEquals(before.mapValues { it.value.copy(linkLost = true) }, l.signals.value) // nothing new arrived
        assertEquals(speedBefore, l.value(SignalIds.SPEED), 0.0)
        assertEquals(LinkState.WAITING_RETRY, l.connectionState.value)
        // back at 90 s: polling at once, the qualification kept running (no new 30 s wait)
        l.at(91.0)
        assertEquals(LinkState.CONNECTED, l.connectionState.value)
        assertNull(l.issue.value)
        assertEquals(AdapterState.ACTIVE_POLLING, l.state())
        assertTrue(l.status.value!!.txGateOpen)
        assertEquals(91, l.status.value!!.qualifyS)
        assertEquals(Freshness.FRESH, l.fresh(SignalIds.SPEED))
        assertEquals(70.0, l.value(SignalIds.SPEED), 0.2)
    }

    @Test
    fun adapterFaultLatchesAndClearsOnlyWhenTheBusIsQuiet() {
        val l = started(9)
        l.at(30.0)
        assertEquals(Freshness.FRESH, l.fresh(SignalIds.SPEED))
        l.at(61.0)
        assertEquals(AdapterState.FAULT, l.state())
        val s = l.status.value!!
        assertTrue(s.faultLatched)
        assertFalse(s.txGateOpen)
        assertEquals(ErrorCodes.BUS_OFF, s.lastError)
        assertEquals(CanLink.BUS_OFF, s.canLink)
        // passive data only: held values are marked stale, none is live
        assertTrue(SignalCatalogue.all.filter { it.id != SignalIds.V12_ADAPTER }.all { l.fresh(it.id) != Freshness.FRESH })
        // CLEAR_FAULT while the bus still has errors is refused (ATT 0x84)
        l.at(70.0)
        l.send(ControlCommand.ClearFault)
        assertEquals(LinkIssue(LinkProblem.CONTROL_REJECTED, ControlErrors.NOT_ALLOWED_NOW), l.issue.value)
        assertEquals(AdapterState.FAULT, l.state())
        // bus quiet again: accepted, the latch clears and stays cleared until the end of the fault episode
        l.at(121.0)
        assertEquals(AdapterState.FAULT, l.state())
        l.send(ControlCommand.ClearFault)
        assertNull(l.issue.value)
        assertEquals(AdapterState.LISTEN_ONLY_ASLEEP, l.state())
        assertEquals(ErrorCodes.NONE, l.status.value!!.lastError)
        assertFalse(l.status.value!!.faultLatched)
        l.at(180.0)
        assertEquals(AdapterState.LISTEN_ONLY_ASLEEP, l.state())
        // nothing to clear any more
        assertEquals(ControlErrors.NOT_ALLOWED_NOW, l.writeControl(ControlCommand.ClearFault.toBytes()))
    }

    // ---- UDS failures (a scenario of its own) ----

    private fun custom(vararg rows: String): MockVehicleLink {
        val text = "#carnav-scenario proto=1.0 id=77 name=custom\n" +
            "t_s,mode,bus_fps,v12_mV,bus_err,uds,ble,SPEED,SOC_DISPLAY,expect_state\n" + rows.joinToString("\n")
        return MockVehicleLink(clock, ScenarioSource { listOf(ScenarioCsv.parse(text)) }, scope = null, defaultScenarioId = 77)
    }

    @Test
    fun udsTimeoutAgesTheValuesIntoStaleAndShowsTheErrorCode() {
        val l = custom(
            "0,step,400,14200,0,ok,up,50,80.0,ACTIVE_POLLING",
            "10,step,400,14200,0,timeout,up,60,79.0,ACTIVE_POLLING",
        )
        l.connect()
        l.at(9.0)
        assertEquals(Freshness.FRESH, l.fresh(SignalIds.SPEED))
        assertEquals(ErrorCodes.NONE, l.status.value!!.lastError)
        l.at(10.5) // the car stops answering: no refresh, value 1.5 s old = still live (limit 3 x 0.5 s)
        assertEquals(ErrorCodes.UDS_TIMEOUT_BACKOFF, l.status.value!!.lastError)
        assertEquals(50.0, l.value(SignalIds.SPEED), 0.0)
        l.at(12.0)
        assertEquals(Freshness.STALE, l.fresh(SignalIds.SPEED))
        assertEquals(QualityState.STALE, l.sig(SignalIds.SPEED).state) // the adapter itself says stale
        assertEquals(Freshness.FRESH, l.fresh(SignalIds.SOC_DISPLAY)) // 5 s interval: 3 s old is still live
        l.at(30.0)
        assertEquals(Freshness.STALE, l.fresh(SignalIds.SOC_DISPLAY))
    }

    @Test
    fun nrcShowsItsOwnCode() {
        val l = custom("0,step,400,14200,0,nrc22,up,50,80.0,ACTIVE_POLLING")
        l.connect()
        l.at(5.0)
        assertEquals(ErrorCodes.NRC_BACKOFF, l.status.value!!.lastError)
    }

    // ---- control ----

    @Test
    fun scenarioSwitchRestartsAndSpeedScalesTime() {
        val l = started(3)
        l.at(10.0)
        l.mock!!.select(4, 8)
        assertEquals(MockSelection(4, 8), l.selection.value)
        assertEquals(AdapterState.CHARGING_POLLING, l.state())
        clock.now += 10_000 // 10 s real = 80 s of scenario
        l.tick()
        assertEquals(80, l.status.value!!.uptimeS.toInt())
        // unknown scenario and bad speed are ignored
        l.mock!!.select(99, 1)
        l.mock!!.select(4, 3)
        assertEquals(MockSelection(4, 8), l.selection.value)
    }

    @Test
    fun setMockScenarioCommandSwitchesTheScenario() {
        val l = started(3)
        l.send(ControlCommand.SetMockScenario(5, 2))
        assertEquals(MockSelection(5, 2), l.selection.value)
        assertEquals(CarState.CHARGING_AC, l.status.value!!.carState)
        assertEquals(ControlErrors.BAD_ARGUMENT, l.writeControl(ControlCommand.SetMockScenario(99, 1).toBytes()))
        assertEquals(MockSelection(5, 2), l.selection.value)
    }

    @Test
    fun pollProfileOffStopsPolling() {
        val l = started(3)
        l.at(1.0)
        assertEquals(AdapterState.ACTIVE_POLLING, l.state())
        l.send(ControlCommand.SetPollProfile(PollProfile.OFF))
        assertEquals(AdapterState.CAR_AWAKE_PASSIVE, l.state())
        assertEquals(PollProfile.OFF, l.status.value!!.pollProfile)
        assertFalse(l.status.value!!.txGateOpen)
        l.at(30.0)
        assertTrue(l.fresh(SignalIds.SPEED) != Freshness.FRESH)
        l.send(ControlCommand.SetPollProfile(PollProfile.DASHBOARD))
        assertEquals(AdapterState.ACTIVE_POLLING, l.state())
        assertEquals(Freshness.FRESH, l.fresh(SignalIds.SPEED))
    }

    @Test
    fun cellBlockIsServedWhilePollingAndRefusedWhileAsleep() {
        val l = started(3)
        l.at(1.0)
        l.requestCellBlock()
        val block = (l.cellBlock.value as CellBlockState.Ready).block
        assertEquals(96, block.cellMv.size)
        assertEquals(l.value(SignalIds.CELL_V_MIN).toInt(), block.minMv)
        assertEquals(l.value(SignalIds.CELL_V_MAX).toInt(), block.maxMv)
        assertEquals(block.maxMv!! - block.minMv!!, block.deltaMv)
        assertNull(l.issue.value)

        val asleep = started(1)
        asleep.requestCellBlock()
        assertEquals(CellBlockState.Failed, asleep.cellBlock.value)
        assertEquals(LinkIssue(LinkProblem.CONTROL_REJECTED, 0x84), asleep.issue.value)
    }

    @Test
    fun adapterSleepOnlyWhenTheCarSleeps() {
        val asleep = started(1)
        asleep.send(ControlCommand.RequestAdapterSleep)
        assertNull(asleep.issue.value)
        val driving = started(3)
        driving.at(1.0)
        driving.send(ControlCommand.RequestAdapterSleep)
        assertEquals(0x84, driving.issue.value!!.code)
    }

    @Test
    fun garbageOnTheControlCharacteristicIsRejectedAndNeverThrows() {
        val l = started(3)
        l.at(1.0)
        assertEquals(ControlErrors.UNKNOWN_OPCODE_OR_LENGTH, l.writeControl(hexToBytes("55")))
        assertEquals(ControlErrors.UNKNOWN_OPCODE_OR_LENGTH, l.writeControl(hexToBytes("02 00")))
        assertEquals(ControlErrors.UNKNOWN_OPCODE_OR_LENGTH, l.writeControl(ByteArray(0)))
        assertEquals(ControlErrors.BAD_ARGUMENT, l.writeControl(hexToBytes("01 09")))
        val rnd = Random(7)
        val allowed = setOf(0, 0x80, 0x81, 0x84)
        repeat(3000) {
            if (l.connectionState.value != LinkState.CONNECTED) l.connect()
            val b = ByteArray(rnd.nextInt(5)).also { rnd.nextBytes(it) }
            assertTrue(l.writeControl(b) in allowed)
        }
    }

    @Test
    fun requestDisconnectAndDisconnectEndTheLinkAndConnectRestarts() {
        val l = started(3)
        l.at(5.0)
        l.send(ControlCommand.RequestDisconnect)
        assertEquals(LinkState.DISCONNECTED, l.connectionState.value)
        assertEquals(Freshness.STALE, l.fresh(SignalIds.SPEED)) // last values stay, none is live
        l.at(50.0) // ticks do nothing while disconnected
        assertEquals(LinkState.DISCONNECTED, l.connectionState.value)
        l.connect()
        assertEquals(LinkState.CONNECTED, l.connectionState.value)
        assertEquals(Freshness.FRESH, l.fresh(SignalIds.SPEED))
        l.disconnect()
        l.disconnect()
        assertEquals(LinkState.DISCONNECTED, l.connectionState.value)
    }
}
