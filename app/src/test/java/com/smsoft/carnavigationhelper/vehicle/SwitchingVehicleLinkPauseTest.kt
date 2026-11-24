package com.smsoft.carnavigationhelper.vehicle

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// The pause of the vehicle link while the adapter firmware is checked or updated (one BLE connection of the adapter)
class SwitchingVehicleLinkPauseTest {
    private class FakeLink(choice: AdapterChoice) : VehicleLink {
        val log = ArrayList<String>()
        override val source = MutableStateFlow(choice)
        override val dataIsMock = MutableStateFlow(false)
        override val connectionState = MutableStateFlow(LinkState.DISCONNECTED)
        override val issue = MutableStateFlow<LinkIssue?>(null)
        override val status = MutableStateFlow<AdapterStatus?>(null)
        override val deviceInfo = MutableStateFlow<DeviceInfo?>(null)
        override val signals = MutableStateFlow<Map<Int, SignalState>>(emptyMap())
        override val cellBlock = MutableStateFlow<CellBlockState>(CellBlockState.Idle)
        override val mock: MockControl? = null
        override fun connect() { log += "connect" }
        override fun disconnect() { log += "disconnect" }
        override fun requestCellBlock() {}
        override fun send(command: ControlCommand) { log += "send" }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val mockLink = FakeLink(AdapterChoice.MOCK)
    private val realLink = FakeLink(AdapterChoice.REAL)
    private val choice = MutableStateFlow<AdapterChoice?>(AdapterChoice.REAL)
    private val link = SwitchingVehicleLink(scope, choice, mockLink, realLink)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun pauseTakesTheLinkDownAndHoldsStayDownUntilResumed() {
        link.hold("app", true)
        assertEquals(listOf("connect"), realLink.log)
        link.setPaused("ota-update", true)
        assertEquals(listOf("connect", "disconnect"), realLink.log)
        // the screen or the keeper want it up, but it is paused
        link.hold("screen", true)
        link.connect()
        assertEquals(listOf("connect", "disconnect"), realLink.log)
        link.setPaused("ota-update", false)
        assertEquals(listOf("connect", "disconnect", "connect"), realLink.log)
        assertFalse(link.isPaused)
    }

    @Test
    fun twoPausersDoNotUnpauseEachOther() {
        link.hold("app", true)
        link.setPaused("ota-check", true)
        link.setPaused("ota-update", true)
        link.setPaused("ota-check", false)
        assertTrue(link.isPaused)
        assertEquals(listOf("connect", "disconnect"), realLink.log)
        link.setPaused("ota-update", false)
        assertEquals(listOf("connect", "disconnect", "connect"), realLink.log)
    }

    @Test
    fun resumingWithNobodyWantingTheLinkLeavesItDown() {
        link.setPaused("ota-check", true)
        link.setPaused("ota-check", false)
        assertEquals(emptyList<String>(), realLink.log.filter { it == "connect" })
    }

    // M4: the adapter takes one BLE connection, so the OTA connection waits until the vehicle link has let it go

    @Test
    fun pauseAndWaitReturnsOnlyAfterTheLinkIsDown() = runBlocking {
        link.hold("app", true)
        realLink.connectionState.value = LinkState.CONNECTED
        val waiter = async { link.pauseAndWait("ota-update", timeoutMs = 2_000, settleMs = 20) }
        delay(100)
        assertFalse(waiter.isCompleted) // disconnect() only posted the teardown
        assertEquals(listOf("connect", "disconnect"), realLink.log)
        realLink.connectionState.value = LinkState.DISCONNECTED
        assertTrue(waiter.await())
        assertTrue(link.isPaused)
    }

    @Test
    fun pauseAndWaitGivesUpAfterTheTimeout() = runBlocking {
        realLink.connectionState.value = LinkState.CONNECTED
        assertFalse(link.pauseAndWait("ota-check", timeoutMs = 50, settleMs = 0))
        assertTrue(link.isPaused)
        // an adapter that failed for good (FAILED) is down as well
        realLink.connectionState.value = LinkState.FAILED
        assertTrue(link.pauseAndWait("ota-check", timeoutMs = 50, settleMs = 0))
    }

    @Test
    fun noCommandReachesTheAdapterWhilePaused() {
        link.hold("app", true)
        link.setPaused("ota-update", true)
        link.send(ControlCommand.RequestAdapterSleep)
        assertFalse(realLink.log.contains("send"))
        link.setPaused("ota-update", false)
        link.send(ControlCommand.RequestAdapterSleep)
        assertTrue(realLink.log.contains("send"))
    }
}
