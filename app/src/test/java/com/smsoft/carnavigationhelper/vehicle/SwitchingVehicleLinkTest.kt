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
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val mockLink = FakeLink(AdapterChoice.MOCK)
    private val realLink = FakeLink(AdapterChoice.REAL)
    private val choice = MutableStateFlow<AdapterChoice?>(null)
    private val link = SwitchingVehicleLink(scope, choice, mockLink, realLink)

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
}
