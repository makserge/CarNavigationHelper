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

// The wanted set, the CHARGING ticker and the one-tap cell check loop of SwitchingVehicleLink (change spec C.2)
class SwitchingVehicleLinkCheckTest {
    private class FakeLink : VehicleLink {
        val log = ArrayList<String>()
        override val source = MutableStateFlow(AdapterChoice.REAL)
        override val dataIsMock = MutableStateFlow(false)
        override val connectionState = MutableStateFlow(LinkState.CONNECTED)
        override val issue = MutableStateFlow<LinkIssue?>(null)
        override val status = MutableStateFlow<AdapterStatus?>(null)
        override val deviceInfo = MutableStateFlow<DeviceInfo?>(null)
        override val signals = MutableStateFlow<Map<Int, SignalState>>(emptyMap())
        override val cellBlock = MutableStateFlow<CellBlockState>(CellBlockState.Idle)
        override val mock: MockControl? = null

        // What the adapter does on a cell request: set by the test, null = nothing (timeout)
        var onCellRequest: (() -> Unit)? = null
        var aborts = 0
        override var cellBusyCount: Int = 0
        override fun abortCellRequest() { aborts++ }
        override fun requestDtc(ecu: Int) { log += "dtc:$ecu" }
        override fun connect() { connectionState.value = LinkState.CONNECTED }
        override fun disconnect() { connectionState.value = LinkState.DISCONNECTED }
        override fun requestCellBlock() {
            log += "cells"
            onCellRequest?.invoke()
        }
        override fun send(command: ControlCommand) {
            log += if (command is ControlCommand.SetPollProfile) "profile:${command.profile}" else "send"
            // The adapter answers a profile request with a polling status, a finished batch with an idle one
            if (command is ControlCommand.SetPollProfile) {
                status.value = st(if (command.profile == PollProfile.OFF) AdapterState.CAR_AWAKE_PASSIVE else AdapterState.ACTIVE_POLLING)
            }
        }
    }

    companion object {
        fun st(a: AdapterState, car: CarState = CarState.AWAKE_PARKED) =
            AdapterStatus(a.value, CanLink.NORMAL.value, car.value, 0, 12000, 100, 0, 1, 0)
        fun info(caps: Long) = DeviceInfo(1, 0, 0, 1, 0, 0, 1, "A1B2C3D4E5F6", 1, false, caps)
        const val CELLS = VehicleProtocol.CELL_TOTAL
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val real = FakeLink()
    private val mockLink = FakeLink()
    private val choice = MutableStateFlow<AdapterChoice?>(AdapterChoice.REAL)
    private val timing = CellCheckTiming(statusWaitMs = 300, chunkWaitMs = 400, minSpacingMs = 40, maxChunks = 12, maxTotalMs = 5_000)
    private val waits = ArrayList<Long>()
    private val link = SwitchingVehicleLink(scope, choice, mockLink, real, { ms -> waits += ms; kotlinx.coroutines.awaitCancellation() }, kotlinx.coroutines.flow.flowOf(true), timing)

    @After
    fun tearDown() { scope.cancel() }

    private fun until(ms: Long = 3000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(5) }
        return cond()
    }

    private fun ready(caps: Long = 0x7FL) {
        link.connect()
        until { link.connectionState.value == LinkState.CONNECTED }
        real.deviceInfo.value = info(caps)
        real.status.value = st(AdapterState.CAR_AWAKE_PASSIVE)
        link.wantPolling("screen", PollProfile.DASHBOARD)
        real.log.clear()
    }

    private var tCounter = 0L

    // A chunk of the pass: cells 0 until [attempted] read
    private fun chunk(attempted: Int, complete: Boolean, afterBatch: Boolean = true) {
        val cells = List(CELLS) { if (it < attempted) 3850 else null }
        tCounter++
        real.cellBlock.value = CellBlockState.Ready(CellBlock(cells, 1000, tCounter, attempted, complete))
        if (afterBatch) real.status.value = st(AdapterState.CAR_AWAKE_PASSIVE) // the batch ends after the chunk
    }

    @Test
    fun wantedSetTable() {
        val W = SwitchingVehicleLink
        assertEquals(null, W.wantedSet(emptyList()))
        assertEquals(PollProfile.DASHBOARD, W.wantedSet(listOf(PollProfile.CHARGING, PollProfile.DASHBOARD, PollProfile.DRIVING)))
        assertEquals(PollProfile.DRIVING, W.wantedSet(listOf(PollProfile.CHARGING, PollProfile.DRIVING)))
        assertEquals(PollProfile.CHARGING, W.wantedSet(listOf(PollProfile.CHARGING)))
    }

    @Test
    fun chargingWishSendsChargingProfile() {
        link.connect()
        until { link.connectionState.value == LinkState.CONNECTED }
        real.log.clear()
        link.wantPolling("screen", PollProfile.CHARGING)
        assertEquals(listOf("profile:CHARGING"), real.log)
        assertTrue(until { waits.contains(SwitchingVehicleLink.BATCH_INTERVAL_CHARGING_MS) })
    }

    @Test
    fun loopRunsChunksUntilCompleteAndWritesInOrder() {
        ready()
        var n = 0
        val plan = listOf(40 to false, 80 to false, 108 to true)
        real.onCellRequest = { Thread { Thread.sleep(10); val (a, c) = plan[n++]; chunk(a, c) }.start() }
        link.checkCells()
        assertTrue(until { link.cellCheck.value is CellCheckState.Done })
        assertEquals(
            listOf("profile:DASHBOARD", "cells", "profile:DASHBOARD", "cells", "profile:DASHBOARD", "cells"),
            real.log.take(6),
        )
        assertEquals(3, n)
        // the normal ticker is back after the check
        assertTrue(until { real.log.size > 6 })
    }

    @Test
    fun noLoopWithoutChunkCapability() {
        ready(caps = 0x3FL)
        real.onCellRequest = { real.cellBlock.value = CellBlockState.Ready(CellBlock(List(96) { 3700 }, 1, 1)) }
        link.checkCells()
        assertTrue(until { link.cellCheck.value is CellCheckState.Done })
        assertEquals(1, real.log.count { it == "cells" })
    }

    @Test
    fun spacingBetweenCellRequests() {
        ready()
        val times = ArrayList<Long>()
        var n = 0
        real.onCellRequest = { times += System.nanoTime() / 1_000_000; val a = 54 * ++n; Thread { Thread.sleep(2); chunk(a, a >= 108) }.start() }
        link.checkCells()
        assertTrue(until { link.cellCheck.value is CellCheckState.Done })
        assertEquals(2, times.size)
        assertTrue(times[1] - times[0] >= timing.minSpacingMs)
    }

    @Test
    fun refusedWhenNotReady() {
        ready()
        real.status.value = st(AdapterState.CAR_AWAKE_PASSIVE, CarState.ASLEEP)
        link.checkCells()
        assertEquals(CellCheckState.Failed(CheckProblem.NOT_READY), link.cellCheck.value)
        assertTrue(real.log.isEmpty())
        real.status.value = st(AdapterState.FAULT)
        link.checkCells()
        assertEquals(CellCheckState.Failed(CheckProblem.NOT_READY), link.cellCheck.value)
        real.status.value = st(AdapterState.CAR_AWAKE_PASSIVE)
        real.deviceInfo.value = info(0x7EL) // no cell block capability
        link.checkCells()
        assertEquals(CellCheckState.Failed(CheckProblem.NOT_READY), link.cellCheck.value)
        assertFalse(real.log.contains("cells"))
    }

    @Test
    fun refusedWhileCarClosedOrDisconnected() {
        ready()
        link.carClosed()
        real.log.clear()
        link.checkCells()
        assertEquals(CellCheckState.Failed(CheckProblem.NOT_READY), link.cellCheck.value)
        assertTrue(real.log.isEmpty())
        link.wantPolling("screen", PollProfile.DASHBOARD)
        real.connectionState.value = LinkState.DISCONNECTED
        real.log.clear()
        link.checkCells()
        assertTrue(real.log.isEmpty())
    }

    @Test
    fun timeoutRetriesTheFirstChunkOnceThenFails() {
        ready()
        real.onCellRequest = null
        link.checkCells()
        assertTrue(until { link.cellCheck.value is CellCheckState.Failed })
        assertEquals(CellCheckState.Failed(CheckProblem.FAILED), link.cellCheck.value)
        assertEquals(2, real.log.count { it == "cells" })
    }

    @Test
    fun aLostFirstRequestIsAskedAgainOnce() {
        ready()
        var n = 0
        real.onCellRequest = { if (++n == 2) chunk(108, true) }
        link.checkCells()
        assertTrue(until { link.cellCheck.value is CellCheckState.Done })
        assertEquals(2, n)
    }

    @Test
    fun aLaterChunkIsNotRetried() {
        ready()
        var n = 0
        real.onCellRequest = { if (++n == 1) chunk(40, false) }
        link.checkCells()
        assertTrue(until { link.cellCheck.value is CellCheckState.Failed })
        assertEquals(2, n)
    }

    @Test
    fun noPollingStatusFails() {
        ready()
        real.status.value = st(AdapterState.CAR_AWAKE_PASSIVE)
        // the adapter ignores the profile request: no polling status within the wait
        val dead = object : VehicleLink by real {
            override fun send(command: ControlCommand) { real.log += "send" }
        }
        val l = SwitchingVehicleLink(scope, MutableStateFlow(AdapterChoice.REAL), mockLink, dead, { awaitCancellationLike() }, kotlinx.coroutines.flow.flowOf(true), timing)
        l.connect()
        until { l.connectionState.value == LinkState.CONNECTED }
        l.checkCells()
        assertTrue(until { l.cellCheck.value is CellCheckState.Failed })
        assertEquals(0, real.log.count { it == "cells" })
    }

    private suspend fun awaitCancellationLike(): Unit = kotlinx.coroutines.awaitCancellation()

    @Test
    fun rejectedWithNotAllowedIsCarNotReady() {
        ready()
        real.onCellRequest = {
            real.issue.value = LinkIssue(LinkProblem.CONTROL_REJECTED, ControlErrors.NOT_ALLOWED_NOW)
            real.cellBlock.value = CellBlockState.Loading(0, 0)
            real.cellBlock.value = CellBlockState.Failed
        }
        link.checkCells()
        assertTrue(until { link.cellCheck.value is CellCheckState.Failed })
        assertEquals(CellCheckState.Failed(CheckProblem.NOT_READY), link.cellCheck.value)
    }

    @Test
    fun noProgressInAChunkFails() {
        ready()
        real.onCellRequest = { Thread { Thread.sleep(5); chunk(0, false) }.start() }
        link.checkCells()
        assertTrue(until { link.cellCheck.value is CellCheckState.Failed })
        assertEquals(CellCheckState.Failed(CheckProblem.FAILED), link.cellCheck.value)
    }

    @Test
    fun cancelSendsOffOnce() {
        ready()
        real.onCellRequest = null
        link.checkCells()
        assertTrue(until { real.log.contains("cells") })
        real.log.clear()
        link.cancelCheck()
        assertEquals(CellCheckState.Failed(CheckProblem.STOPPED), link.cellCheck.value)
        assertEquals(1, real.log.count { it == "profile:OFF" })
        Thread.sleep(500)
        assertEquals(CellCheckState.Failed(CheckProblem.STOPPED), link.cellCheck.value)
        assertEquals(0, real.log.count { it == "cells" })
    }

    @Test
    fun backMidPassStopsTheLoopWithoutFurtherChunksAndKeepsThePartialBlock() {
        ready()
        var n = 0
        // chunk 1 arrives, the next one never does
        real.onCellRequest = { if (n++ == 0) Thread { Thread.sleep(10); chunk(40, false) }.start() }
        link.checkCells()
        assertTrue(until { link.cellCheck.value == CellCheckState.Running(40, CELLS) })
        val before = real.log.size
        link.cancelCheck()
        assertEquals(CellCheckState.Failed(CheckProblem.STOPPED), link.cellCheck.value)
        Thread.sleep(600)
        // one OFF after the cancel and no cell request (the screen wish may start its ordinary polling again)
        val after = real.log.drop(before)
        assertEquals(1, after.count { it == "profile:OFF" })
        assertEquals("no chunk is asked after Back", 0, after.count { it == "cells" })
        assertEquals(1, n)
        // the cells read so far are still there, marked as not complete
        val block = (real.cellBlock.value as CellBlockState.Ready).block
        assertFalse(block.complete)
        assertEquals(40, block.cellMv.count { it != null })
        assertEquals(CellCheckState.Failed(CheckProblem.STOPPED), link.cellCheck.value)
    }

    // 10o (car test 10n F4): a fault code read ends a running cell check for good; the check is never started again by itself
    @Test
    fun aFaultCodeReadStopsARunningCellCheckAndTheCheckDoesNotResume() {
        ready()
        var n = 0
        real.onCellRequest = { if (n++ == 0) Thread { Thread.sleep(10); chunk(24, false) }.start() }
        link.checkCells()
        assertTrue(until { link.cellCheck.value == CellCheckState.Running(24, CELLS) })
        val before = real.log.size
        link.requestDtc(0)
        assertEquals("the check is over (partial result kept), the stop reaches the adapter once", CellCheckState.Failed(CheckProblem.STOPPED), link.cellCheck.value)
        assertEquals(1, real.aborts)
        Thread.sleep(800)
        val after = real.log.drop(before)
        assertEquals("the read itself is asked", 1, after.count { it == "dtc:0" })
        assertEquals("no chunk is asked after the read, whatever the adapter reports", 0, after.count { it == "cells" })
        assertEquals("no OFF: the read needs the batch", 0, after.count { it == "profile:OFF" })
        // the adapter reports the superseded chunk as stopped, then idle: still nothing starts
        chunk(24, false)
        Thread.sleep(400)
        assertEquals(1, n)
        assertEquals(CellCheckState.Failed(CheckProblem.STOPPED), link.cellCheck.value)
        assertEquals(24, (real.cellBlock.value as CellBlockState.Ready).block.cellMv.count { it != null })
    }

    @Test
    fun aFaultCodeReadWithoutACheckRunningDoesNotTouchTheCheckState() {
        ready()
        link.requestDtc(1)
        assertEquals(0, real.aborts)
        assertEquals(1, real.log.count { it == "dtc:1" })
        assertEquals(CellCheckState.Idle, link.cellCheck.value)
    }

    @Test
    fun aUserStopTellsTheLinkToGiveUpTheCellRequestQuietly() {
        ready()
        real.onCellRequest = { } // the adapter never answers: the request is on its way when Back is pressed
        link.checkCells()
        assertTrue(until { real.log.contains("cells") })
        assertEquals(0, real.aborts)
        link.cancelCheck()
        assertEquals(1, real.aborts)
        assertEquals("a user stop is STOPPED, never FAILED", CellCheckState.Failed(CheckProblem.STOPPED), link.cellCheck.value)
        link.cancelCheck() // nothing runs any more: no second abort
        assertEquals(1, real.aborts)
    }

    @Test
    fun suspendAndCarClosedCancelTheCheck() {
        for (event in listOf<() -> Unit>({ link.suspendPolling() }, { link.carClosed() })) {
            ready()
            real.onCellRequest = null
            link.checkCells()
            assertTrue(until { real.log.contains("cells") })
            real.log.clear()
            event()
            assertEquals(CellCheckState.Failed(CheckProblem.STOPPED), link.cellCheck.value)
            assertEquals(1, real.log.count { it == "profile:OFF" })
            real.log.clear()
            Thread.sleep(450)
            assertTrue(real.log.none { it == "cells" })
            link.wantPolling("screen", null)
        }
    }

    @Test
    fun leavingTheScreenCancelsAndLinkLossFails() {
        ready()
        real.onCellRequest = null
        link.checkCells()
        assertTrue(until { real.log.contains("cells") })
        link.wantPolling("screen", null)
        assertEquals(CellCheckState.Failed(CheckProblem.STOPPED), link.cellCheck.value)
        ready()
        link.checkCells()
        assertTrue(until { real.log.contains("cells") })
        real.connectionState.value = LinkState.DISCONNECTED
        assertTrue(until { link.cellCheck.value == CellCheckState.Failed(CheckProblem.FAILED) })
    }

    @Test
    fun tickerIsPausedDuringTheCheck() {
        ready()
        real.onCellRequest = null
        link.checkCells()
        assertTrue(until { real.log.contains("cells") })
        // a changed wish during the check does not restart the ticker
        real.log.clear()
        link.wantPolling("ev-trip", PollProfile.DRIVING)
        assertTrue(real.log.isEmpty())
    }

    // 10w: a start the adapter kept refusing as busy (after the link's retries) ends the check with the busy text, not the generic failure
    @Test
    fun aCheckStartRefusedAsBusyEndsWithTheBusyProblem() {
        ready()
        real.onCellRequest = { real.cellBusyCount++; real.cellBlock.value = CellBlockState.Failed }
        link.checkCells()
        assertTrue(until { link.cellCheck.value is CellCheckState.Failed })
        assertEquals(CellCheckState.Failed(CheckProblem.BUSY), link.cellCheck.value)
    }
}
