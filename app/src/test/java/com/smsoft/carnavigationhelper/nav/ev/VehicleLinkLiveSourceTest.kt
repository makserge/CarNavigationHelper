package com.smsoft.carnavigationhelper.nav.ev

import com.smsoft.carnavigationhelper.nav.ev.data.VehicleLinkLiveSource
import com.smsoft.carnavigationhelper.vehicle.AdapterChoice
import com.smsoft.carnavigationhelper.vehicle.AdapterStatus
import com.smsoft.carnavigationhelper.vehicle.CellBlockState
import com.smsoft.carnavigationhelper.vehicle.ControlCommand
import com.smsoft.carnavigationhelper.vehicle.DeviceInfo
import com.smsoft.carnavigationhelper.vehicle.LinkIssue
import com.smsoft.carnavigationhelper.vehicle.LinkState
import com.smsoft.carnavigationhelper.vehicle.MockControl
import com.smsoft.carnavigationhelper.vehicle.PollProfile
import com.smsoft.carnavigationhelper.vehicle.QualitySource
import com.smsoft.carnavigationhelper.vehicle.QualityState
import com.smsoft.carnavigationhelper.vehicle.SignalIds
import com.smsoft.carnavigationhelper.vehicle.SignalState
import com.smsoft.carnavigationhelper.vehicle.VehicleClock
import com.smsoft.carnavigationhelper.vehicle.VehicleLink
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Collections

class VehicleLinkLiveSourceTest {
    private class FakeLink : VehicleLink {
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
        val wishes: MutableList<String> = Collections.synchronizedList(ArrayList())
        override fun wantPolling(owner: String, profile: PollProfile?) { wishes += "$owner:$profile" }
    }

    private val link = FakeLink()
    private var now = 1_000_000L
    private val source = VehicleLinkLiveSource(link, VehicleClock { now })

    private fun putSoc(pct: Double) {
        link.signals.value = mapOf(
            SignalIds.SOC_DISPLAY to SignalState(SignalIds.SOC_DISPLAY, QualityState.VALID, QualitySource.UDS, 0, pct, 0L, now),
        )
    }

    @Test
    fun exactlyOneHundredPercentIsAccepted() {
        putSoc(100.0)
        assertEquals(1.0, source.current()!!.socFrac, 1e-9)
        putSoc(0.0)
        assertNull(source.current())
        putSoc(100.4)
        assertNull(source.current())
    }

    @Test
    fun freshSocNeedsNoRequest() = runBlocking {
        putSoc(55.0)
        assertNotNull(source.awaitCurrent(12_000))
        assertEquals(emptyList<String>(), link.wishes)
    }

    @Test
    fun theReadAsksForTheEvSetAndWithdrawsWhenTheSocArrives() = runBlocking {
        var result: LiveVehicle? = null
        val job = launch(kotlinx.coroutines.Dispatchers.Default) { result = source.awaitCurrent(10_000) }
        while (link.wishes.isEmpty()) delay(5)
        assertEquals(listOf("ev-plan:DRIVING"), link.wishes.toList())
        putSoc(64.0)
        job.join()
        assertEquals(0.64, result!!.socFrac, 1e-9)
        assertEquals(listOf("ev-plan:DRIVING", "ev-plan:null"), link.wishes.toList())
    }

    @Test
    fun theReadGivesUpAtTheTimeoutAndWithdraws() = runBlocking {
        val r = source.awaitCurrent(150)
        assertNull(r)
        assertEquals(listOf("ev-plan:DRIVING", "ev-plan:null"), link.wishes.toList())
    }

    private class MemStore(var v: LastKnownSoc? = null) : LastSocStore {
        var saves = 0
        override fun load() = v
        override fun save(value: LastKnownSoc) { v = value; saves++ }
    }

    @Test
    fun aFreshSocIsRememberedWithItsTimeAndSurvivesStaleness() {
        val store = MemStore()
        var wall = 5_000_000L
        val src = VehicleLinkLiveSource(link, VehicleClock { now }, store, { wall })
        assertNull(src.lastKnown())
        putSoc(64.0)
        assertNotNull(src.current())
        assertEquals(0.64, src.lastKnown()!!.socFrac, 1e-9)
        assertEquals(1, store.saves)
        now += 10 * 60_000L; wall += 10 * 60_000L          // unfocused for ten minutes: no live value, the last known stays
        assertNull(src.current())
        assertEquals(0.64, src.lastKnown()!!.socFrac, 1e-9)
        assertEquals(10 * 60_000L, src.lastKnown()!!.ageMs(wall))
    }

    @Test
    fun theLastKnownSocIsLoadedAfterARestartAndMockIsNeverKept() {
        val store = MemStore(LastKnownSoc(0.5, 1_234L))
        val src = VehicleLinkLiveSource(link, VehicleClock { now }, store)
        assertEquals(0.5, src.lastKnown()!!.socFrac, 1e-9)
        link.dataIsMock.value = true
        putSoc(90.0)
        src.current()
        assertEquals(0.5, src.lastKnown()!!.socFrac, 1e-9)
    }
}
