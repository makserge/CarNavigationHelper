package com.smsoft.carnavigationhelper.vehicle

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleLinkKeeperTest {
    private class Holds : LinkHolds {
        val log = ArrayList<Pair<String, Boolean>>()
        override fun hold(owner: String, wanted: Boolean) {
            log += owner to wanted
        }
    }

    private class Fake(choice: AdapterChoice) : VehicleLink {
        val log = ArrayList<String>()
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
        }

        override fun disconnect() {
            log += "disconnect"
        }

        override fun requestCellBlock() {}
        override fun send(command: ControlCommand) {}
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun rule() {
        assertTrue(VehicleLinkKeeper.wanted(AdapterChoice.REAL, appInFront = true, navigating = false))
        assertTrue(VehicleLinkKeeper.wanted(AdapterChoice.REAL, appInFront = false, navigating = true))
        assertFalse(VehicleLinkKeeper.wanted(AdapterChoice.REAL, appInFront = false, navigating = false))
        // the mock stays cheap: never held by the app
        assertFalse(VehicleLinkKeeper.wanted(AdapterChoice.MOCK, appInFront = true, navigating = true))
        assertFalse(VehicleLinkKeeper.wanted(null, appInFront = true, navigating = true))
    }

    @Test
    fun keeperHoldsWhileNavigatingEvenInTheBackground() {
        val choice = MutableStateFlow<AdapterChoice?>(AdapterChoice.REAL)
        val fg = MutableStateFlow(true)
        val nav = MutableStateFlow(false)
        val holds = Holds()
        VehicleLinkKeeper(holds, choice, fg, nav, scope).start()
        assertEquals("app" to true, holds.log.last())
        nav.value = true
        fg.value = false
        assertEquals("app" to true, holds.log.last())
        nav.value = false
        assertEquals("app" to false, holds.log.last())
    }

    @Test
    fun switchingLinkStaysUpWhileAnyOwnerWantsIt() {
        val mock = Fake(AdapterChoice.MOCK)
        val real = Fake(AdapterChoice.REAL)
        val link = SwitchingVehicleLink(scope, MutableStateFlow<AdapterChoice?>(AdapterChoice.REAL), mock, real)
        link.hold("app", true)
        link.connect() // the Vehicle screen
        link.disconnect() // the screen leaves: the app still wants the link
        assertEquals(listOf("connect", "connect"), real.log)
        link.disconnect() // a repeated disconnect changes nothing
        assertEquals(listOf("connect", "connect"), real.log)
        link.hold("app", false)
        assertEquals(listOf("connect", "connect", "disconnect"), real.log)
    }
}
