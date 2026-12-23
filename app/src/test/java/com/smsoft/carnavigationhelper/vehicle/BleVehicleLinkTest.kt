package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ble.AdapterWire
import com.smsoft.carnavigationhelper.vehicle.ble.BleEnvironment
import com.smsoft.carnavigationhelper.vehicle.ble.BleVehicleLink
import com.smsoft.carnavigationhelper.vehicle.ble.GattConnection
import com.smsoft.carnavigationhelper.vehicle.ble.GattEvents
import com.smsoft.carnavigationhelper.vehicle.ble.GattStatus
import com.smsoft.carnavigationhelper.vehicle.ble.GattTransport
import com.smsoft.carnavigationhelper.vehicle.ble.ReconnectPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.launch
import java.util.UUID

// The BLE client logic against fakes: connect sequence (one GATT operation at a time), reassembly, backoff, errors
class BleVehicleLinkTest {

    private class FakeConn(val events: GattEvents) : GattConnection {
        val ops = ArrayList<String>()
        var disconnected = 0
        var closed = 0
        var refuse: String? = null

        private fun start(op: String): Boolean {
            ops += op
            return refuse != op.substringBefore(':')
        }

        private fun name(u: UUID) = u.toString().substring(4, 8)
        override fun requestMtu(mtu: Int) = start("mtu:$mtu")
        override fun discoverServices() = start("discover")
        override fun read(uuid: UUID) = start("read:${name(uuid)}")
        override fun write(uuid: UUID, data: ByteArray) = start("write:${name(uuid)}:${data.toHex().replace(" ", "")}")
        override fun enableNotifications(uuid: UUID) = start("notify:${name(uuid)}")
        override fun disconnect() {
            disconnected++
        }

        override fun close() {
            closed++
        }
    }

    private class FakeTransport : GattTransport {
        val opened = ArrayList<Pair<String, FakeConn>>()
        var failOpen = false

        override fun open(address: String, events: GattEvents): GattConnection? {
            if (failOpen) return null
            return FakeConn(events).also { opened += address to it }
        }
    }

    private class FakeEnv : BleEnvironment {
        var enabled = true
        var permissions = true
        var bonded = true
        override fun bluetoothEnabled() = enabled
        override fun hasPermissions() = permissions
        override fun isBonded(address: String) = bonded
    }

    private val scheduler = FakeScheduler()
    private val transport = FakeTransport()
    private val env = FakeEnv()
    private var address: String? = "AA:BB:CC:DD:EE:01"

    // The lease keep-alive is off in the older tests (their writes are never completed by the fake while time runs); its own tests turn it on
    private fun newLink(policy: ReconnectPolicy = ReconnectPolicy(), keepAliveMs: Long = Long.MAX_VALUE / 4, statusFreshMs: Long = Long.MAX_VALUE / 4) =
        BleVehicleLink(transport, env, scheduler, scheduler.clock, { address }, policy, keepAliveMs = keepAliveMs, statusFreshMs = statusFreshMs)

    private var link = newLink()
    private val conn: FakeConn get() = transport.opened.last().second

    private val devInfo = "01 01 01  00 01 00  01 00  01 02 03 04 05 06  01  00  0F 00 00 00"
    private val devInfoRelease = "01 01 01  00 01 00  01 00  01 02 03 04 05 06  01  00  2F 00 00 00"
    private val devInfoNoCells = "01 01 01  00 01 00  01 00  01 02 03 04 05 06  01  00  0E 00 00 00"
    private val statusBytes = "03 03 03 21 78 37 10 0E 00 00 00 00 01 20 00 00"

    private fun bytes(hex: String) = hexToBytes(hex)
    private fun id(n: String) = UUID.fromString("7d3a$n-5c2e-4b91-a6f4-2e8d19c0b7e3")
    private val vehicleData = id("0004")
    private val statusChar = id("0003")
    private val cellChar = id("0006")
    private val control = id("0005")
    private val infoChar = id("0002")

    // Drives the happy path up to (not including) the answer of the Device Info read
    private fun connectUntilDeviceInfoRead() {
        link.connect()
        assertEquals(LinkState.CONNECTING, link.connectionState.value)
        conn.events.onConnectionChange(true, 0)
        assertEquals(listOf("mtu:247"), conn.ops)
        conn.events.onMtu(247, 0)
        assertEquals(listOf("mtu:247", "discover"), conn.ops)
        conn.events.onServicesDiscovered(true, true)
        assertEquals(listOf("mtu:247", "discover", "read:0002"), conn.ops)
    }

    private fun completeSetup(info: String = devInfo, cells: Boolean = true) {
        connectUntilDeviceInfoRead()
        conn.events.onRead(infoChar, bytes(info), 0)
        // one operation at a time: only the first notification is enabled so far
        assertEquals("notify:0003", conn.ops.last())
        assertEquals(4, conn.ops.size)
        conn.events.onNotifyEnabled(statusChar, 0)
        assertEquals("notify:0004", conn.ops.last())
        conn.events.onNotifyEnabled(vehicleData, 0)
        if (cells) {
            assertEquals("notify:0006", conn.ops.last())
            conn.events.onNotifyEnabled(cellChar, 0)
            if (conn.ops.last() == "notify:0007") conn.events.onNotifyEnabled(id("0007"), 0)
        }
        assertEquals("read:0003", conn.ops.last())
        assertEquals(LinkState.CONNECTING, link.connectionState.value)
        conn.events.onRead(statusChar, bytes(statusBytes), 0)
        // 2026-12-04: nothing is written here any more, the adapter polls only when a screen / trip asks (see wantPolling)
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
        assertEquals("read:0003", conn.ops.last())
    }

    // ---- connect sequence ----

    @Test
    fun fullSetupSequenceEndsConnectedWithDecodedData() {
        completeSetup()
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
        assertEquals("AA:BB:CC:DD:EE:01", transport.opened.single().first)
        assertEquals(7, conn.ops.size)   // no automatic poll profile write any more
        assertEquals(AdapterState.ACTIVE_POLLING, link.status.value!!.adapterState)
        assertTrue(link.deviceInfo.value!!.hasCellBlock)
        assertEquals(AdapterChoice.REAL, link.source.value)
        assertNull(link.mock)
        assertFalse(link.dataIsMock.value)
        // a Vehicle Data notification is decoded by the shared decoder
        conn.events.onNotification(vehicleData, bytes("01 00 05 00 10 27 00 00  01 02 04 03 00 2E 03"))
        assertEquals(81.4, link.signals.value.getValue(SignalIds.SOC_DISPLAY).physical!!, 1e-9)
        // and a Status notification replaces the status
        conn.events.onNotification(statusChar, bytes("04 03 04 21 78 37 10 0E 00 00 00 00 03 20 00 00"))
        assertEquals(AdapterState.CHARGING_POLLING, link.status.value!!.adapterState)
        assertTrue(link.connectionState.value == LinkState.CONNECTED)
    }

    @Test
    fun noCellBlockCapabilitySkipsThatNotificationAndTheRequest() {
        completeSetup(devInfoNoCells, cells = false)
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
        assertFalse(conn.ops.contains("notify:0006"))
        link.requestCellBlock()
        assertEquals(LinkProblem.CELL_BLOCK_UNSUPPORTED, link.issue.value!!.problem)
        assertFalse(conn.ops.any { it.startsWith("write:0005:03") })
    }

    @Test
    fun releaseBondIsNotSentWithoutTheCapability() {
        completeSetup()                                  // capabilities 0x0F: no bond release
        link.releaseBond()
        assertFalse(conn.ops.any { it.lowercase().startsWith("write:0005:23") })
    }

    @Test
    fun releaseBondWritesTheConfirmedOpcodeWithTheCapability() {
        completeSetup(devInfoRelease)
        link.releaseBond()
        assertEquals("write:0005:23a5", conn.ops.last().lowercase())
    }

    @Test
    fun setWebIsWrittenWithTheCapabilityAndTheAnswerIsDelivered() {
        completeSetup("01 01 01  00 01 00  01 00  01 02 03 04 05 06  01  00  8F 00 00 00")
        assertTrue(link.deviceInfo.value!!.hasWebSwitch)
        val got = ArrayList<ControlResult>()
        kotlinx.coroutines.runBlocking {
            val job = launch(kotlinx.coroutines.Dispatchers.Unconfined) {
                link.controlResults.collect { got += it }
            }
            link.send(ControlCommand.SetWeb(0))
            assertEquals("write:0005:2400", conn.ops.last().lowercase())
            conn.events.onWrite(control, 0x84) // an update runs
            link.send(ControlCommand.SetWeb(0))
            scheduler.advance(2_500) // the limiter spaces 0x24 writes
            conn.events.onWrite(control, 0x84) // the same refusal again: still delivered (the issue flow would drop it)
            assertEquals(LinkProblem.CONTROL_REJECTED, link.issue.value!!.problem)
            link.send(ControlCommand.SetWeb(2))
            scheduler.advance(2_500)
            conn.events.onWrite(control, 0)
            job.cancel()
        }
        assertEquals(listOf(ControlResult(0x24, 0x84), ControlResult(0x24, 0x84), ControlResult(0x24, 0)), got)
        // a later successful write clears the refusal line
        assertNull(link.issue.value)
    }

    @Test
    fun anOlderAdapterProtocolIsReadOnlyWithTheUpdateAdapterIssue() {
        connectUntilDeviceInfoRead()
        conn.events.onRead(infoChar, bytes("01 00 00  00 01 00  01 00  01 02 03 04 05 06  01  00  0F 00 00 00"), 0)
        assertEquals("notify:0003", conn.ops.last())
        conn.events.onNotifyEnabled(statusChar, 0)
        conn.events.onRead(statusChar, bytes(statusBytes), 0)
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
        assertEquals(LinkProblem.ADAPTER_UPDATE_REQUIRED, link.issue.value!!.problem)
        assertFalse(conn.ops.contains("notify:0004"))
        link.send(ControlCommand.SetWeb(1))
        assertFalse(conn.ops.any { it.startsWith("write") })
    }

    @Test
    fun mockFlagFromTheAdapterShowsAsMockData() {
        completeSetup("01 01 01  00 01 00  01 00  01 02 03 04 05 06  01  01  0F 00 00 00")
        assertTrue(link.dataIsMock.value)
    }

    @Test
    fun chunkedPagesWithTrailerArriveAsAPartialBlock() {
        completeSetup()
        link.requestCellBlock()
        conn.events.onWrite(control, 0)
        val cells = List(108) { if (it < 20) 3850 else null }
        for (p in CellBlockCodec.buildPages(cells, 7, attempted = 20, passComplete = false)) conn.events.onNotification(cellChar, p)
        val b = (link.cellBlock.value as CellBlockState.Ready).block
        assertEquals(20, b.attempted)
        assertEquals(false, b.complete)
        assertEquals(20, b.cellMv.count { it != null })
    }

    @Test
    fun aRateRefusedBatchRequestIsAbsorbedAndNotShown() {
        completeSetup()
        link.send(ControlCommand.SetPollProfile(PollProfile.DASHBOARD))
        conn.events.onWrite(control, 0x83)
        assertNull(link.issue.value)
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
    }

    @Test
    fun refusedCellRequestFailsTheStateAndKeepsTheLink() {
        completeSetup()
        link.requestCellBlock()
        var guard = 0
        while (link.cellBlock.value is CellBlockState.Loading && guard++ < 20) { // 10w: asked again for a few seconds first
            conn.events.onWrite(control, 0x84)
            scheduler.advance(3_000)
        }
        assertEquals(CellBlockState.Failed, link.cellBlock.value)
        assertNull("a state refusal of a cell request is absorbed, no red line", link.issue.value)
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
    }

    @Test
    fun cellBlockPagesAreReassembledAndTimeoutFails() {
        completeSetup()
        link.requestCellBlock()
        assertEquals("write:0005:03", conn.ops.last())
        assertEquals(CellBlockState.Loading(0, 0), link.cellBlock.value)
        // a second request while loading does nothing
        link.requestCellBlock()
        assertEquals(1, conn.ops.count { it == "write:0005:03" })
        conn.events.onWrite(control, 0)
        val pages = CellBlockCodec.buildPages(List(96) { 3700 + it }, 1)
        for (p in pages.take(5)) conn.events.onNotification(cellChar, p)
        assertEquals(CellBlockState.Loading(5, 6), link.cellBlock.value)
        conn.events.onNotification(cellChar, pages[5])
        assertEquals(96, (link.cellBlock.value as CellBlockState.Ready).block.cellMv.size)
        scheduler.advance(60_000) // the timer was cancelled: nothing turns Ready into Failed
        assertTrue(link.cellBlock.value is CellBlockState.Ready)

        // second request: pages never come
        link.requestCellBlock()
        conn.events.onWrite(control, 0)
        conn.events.onNotification(cellChar, pages[0])
        scheduler.advance(20_000)
        assertEquals(CellBlockState.Failed, link.cellBlock.value)
        assertEquals(LinkProblem.CELL_BLOCK_TIMEOUT, link.issue.value!!.problem)
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
    }

    @Test
    fun commandsAreWrittenOneAtATime() {
        completeSetup()
        link.send(ControlCommand.RequestSnapshot)
        link.send(ControlCommand.SetPollProfile(PollProfile.CHARGING))
        // the second write waits for the first answer
        assertEquals(1, conn.ops.count { it == "write:0005:02" })
        assertEquals(0, conn.ops.count { it == "write:0005:0103" })
        conn.events.onWrite(control, 0)
        assertEquals("write:0005:0103", conn.ops.last())
    }

    @Test
    fun refusedCommandIsShownAndTheLinkStaysUp() {
        completeSetup()
        link.send(ControlCommand.RequestAdapterSleep)
        conn.events.onWrite(control, 0x84)
        assertEquals(LinkIssue(LinkProblem.CONTROL_REJECTED, 0x84), link.issue.value)
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
        // and the next command goes out (after the hold that follows a refusal)
        link.send(ControlCommand.RequestSnapshot)
        scheduler.advance(2_500)
        assertEquals("write:0005:02", conn.ops.last())
    }

    @Test
    fun controlWritesAreSpacedQueuedCoalescedAndRefusalsAreLogged() {
        val lines = ArrayList<String>()
        val l = BleVehicleLink(transport, env, scheduler, scheduler.clock, { address }, ReconnectPolicy(), diag = { lines += it })
        l.connect()
        val c = transport.opened.last().second
        c.events.onConnectionChange(true, 0); c.events.onMtu(247, 0); c.events.onServicesDiscovered(true, true)
        c.events.onRead(infoChar, bytes(devInfo), 0)
        c.events.onNotifyEnabled(statusChar, 0); c.events.onNotifyEnabled(vehicleData, 0); c.events.onNotifyEnabled(cellChar, 0)
        c.events.onRead(statusChar, bytes(statusBytes), 0)
        val writes = { c.ops.count { it.startsWith("write:0005") } }
        // six writes at once: at most 4 within one second, the rest waits in order
        for (cmd in listOf(ControlCommand.RequestSnapshot, ControlCommand.RequestAdapterSleep, ControlCommand.ClearFault, ControlCommand.RequestDisconnect,
            ControlCommand.RequestAdapterSleep, ControlCommand.ClearFault)) { l.send(cmd); c.events.onWrite(control, 0) }
        assertEquals(4, writes())
        scheduler.advance(1_000)
        c.events.onWrite(control, 0)
        assertEquals(6, writes())
        c.events.onWrite(control, 0) // the sixth is answered too
        // state writes are coalesced: of three poll profiles queued behind a write in flight only the newest goes out
        scheduler.advance(2_000)
        l.send(ControlCommand.RequestSnapshot)
        l.send(ControlCommand.SetPollProfile(PollProfile.DASHBOARD))
        l.send(ControlCommand.SetPollProfile(PollProfile.CHARGING))
        l.send(ControlCommand.SetPollProfile(PollProfile.DRIVING))
        c.events.onWrite(control, 0)
        val newest = "write:0005:" + ControlCommand.SetPollProfile(PollProfile.DRIVING).toBytes().toHex().replace(" ", "")
        assertEquals(newest.lowercase(), c.ops.last().lowercase())
        assertEquals(1, c.ops.count { it.lowercase().startsWith("write:0005:01") })
        c.events.onWrite(control, 0)
        // a refusal is logged with opcode and status, not retried, and holds further writes
        scheduler.advance(2_700) // the keep-alive snapshot keeps 2.6 s from the one before (10q)
        l.send(ControlCommand.RequestSnapshot)
        scheduler.advance(1_000)
        val n = writes()
        c.events.onWrite(control, 0x83)
        assertTrue(lines.any { it.contains("refused") && it.contains("0x02") && it.contains("0x83") })
        l.send(ControlCommand.RequestSnapshot)
        assertEquals(n, writes()) // held (10v: a refused keep-alive only holds for 1 s)
        scheduler.advance(1_000)
        assertEquals(n + 1, writes())
    }

    // ---- version handling ----

    @Test
    fun differentProtocolMajorStopsEverythingWithoutRetry() {
        connectUntilDeviceInfoRead()
        conn.events.onRead(infoChar, bytes("02 00 00  00 01 00  01 00  01 02 03 04 05 06  01  00  0F 00 00 00"), 0)
        assertEquals(LinkState.FAILED, link.connectionState.value)
        assertEquals(LinkProblem.PROTOCOL_MISMATCH, link.issue.value!!.problem)
        assertEquals(1, conn.closed)
        assertFalse(conn.ops.any { it.startsWith("notify") })
        scheduler.advance(10 * 60_000)
        assertEquals(1, transport.opened.size)
    }

    @Test
    fun adapterNeedingANewerAppIsReadOnlyStatus() {
        connectUntilDeviceInfoRead()
        // min_app_proto_minor = 2 > the app's 1
        conn.events.onRead(infoChar, bytes("01 01 02  00 02 00  01 00  01 02 03 04 05 06  01  00  0F 00 00 00"), 0)
        assertEquals("notify:0003", conn.ops.last())
        conn.events.onNotifyEnabled(statusChar, 0)
        assertEquals("read:0003", conn.ops.last()) // no Vehicle Data, no poll profile
        conn.events.onRead(statusChar, bytes(statusBytes), 0)
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
        assertEquals(LinkProblem.APP_UPDATE_REQUIRED, link.issue.value!!.problem)
        assertFalse(conn.ops.contains("notify:0004"))
        assertFalse(conn.ops.any { it.startsWith("write") })
        // Vehicle Data is ignored, commands are not sent
        conn.events.onNotification(vehicleData, bytes("01 00 05 00 10 27 00 00  01 02 04 03 00 2E 03"))
        assertTrue(link.signals.value.isEmpty())
        link.send(ControlCommand.RequestSnapshot)
        link.requestCellBlock()
        assertFalse(conn.ops.any { it.startsWith("write") })
        assertEquals(AdapterState.ACTIVE_POLLING, link.status.value!!.adapterState)
    }

    @Test
    fun frameWithAnotherMajorStopsTheLink() {
        completeSetup()
        conn.events.onNotification(vehicleData, bytes("02 00 00 00 00 00 00 00"))
        assertEquals(LinkState.FAILED, link.connectionState.value)
        assertEquals(LinkProblem.PROTOCOL_MISMATCH, link.issue.value!!.problem)
        assertEquals(1, conn.closed)
    }

    @Test
    fun garbageNotificationsAreDroppedWithoutHarm() {
        completeSetup()
        conn.events.onNotification(vehicleData, bytes("01 00 05"))
        conn.events.onNotification(vehicleData, bytes("01 00 05 00 10 27 00 00 01 02 04"))
        conn.events.onNotification(statusChar, bytes("01 02"))
        conn.events.onNotification(cellChar, bytes("01 00"))
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
        assertTrue(link.signals.value.isEmpty())
        assertEquals(AdapterState.ACTIVE_POLLING, link.status.value!!.adapterState)
        assertEquals(3L, link.store.rejectedFrames) // two frames and one cell page; the short status is not counted
    }

    // ---- start conditions ----

    @Test
    fun missingPermissionOrPairingNeedsTheUserAndDoesNotRetry() {
        env.permissions = false
        link.connect()
        assertEquals(LinkState.FAILED, link.connectionState.value)
        assertEquals(LinkProblem.PERMISSION_MISSING, link.issue.value!!.problem)
        env.permissions = true
        address = null
        link.connect() // the screen calls connect again after the user acted
        assertEquals(LinkProblem.NOT_PAIRED, link.issue.value!!.problem)
        address = "AA:BB:CC:DD:EE:01"
        env.bonded = false
        link.connect()
        assertEquals(LinkProblem.NOT_PAIRED, link.issue.value!!.problem)
        scheduler.advance(10 * 60_000)
        assertTrue(transport.opened.isEmpty())
        env.bonded = true
        link.connect()
        assertEquals(LinkState.CONNECTING, link.connectionState.value)
        assertEquals(1, transport.opened.size)
    }

    @Test
    fun bluetoothOffIsRetriedUntilItIsSwitchedOn() {
        env.enabled = false
        link.connect()
        assertEquals(LinkState.WAITING_RETRY, link.connectionState.value)
        assertEquals(LinkProblem.BLUETOOTH_OFF, link.issue.value!!.problem)
        scheduler.advance(1_000)
        assertEquals(LinkState.WAITING_RETRY, link.connectionState.value) // still off, next try later
        assertTrue(transport.opened.isEmpty())
        env.enabled = true
        scheduler.advance(2_000)
        assertEquals(1, transport.opened.size)
        assertEquals(LinkState.CONNECTING, link.connectionState.value)
    }

    @Test
    fun openFailureIsRetried() {
        transport.failOpen = true
        link.connect()
        assertEquals(LinkState.WAITING_RETRY, link.connectionState.value)
        assertEquals(LinkProblem.GATT_ERROR, link.issue.value!!.problem)
        transport.failOpen = false
        scheduler.advance(1_000)
        assertEquals(1, transport.opened.size)
    }

    // ---- failures during setup ----

    @Test
    fun smallMtuServiceMissingAndRefusedOperationsAreRetried() {
        link.connect()
        conn.events.onConnectionChange(true, 0)
        conn.events.onMtu(23, 0)
        assertEquals(LinkProblem.MTU_TOO_SMALL, link.issue.value!!.problem)
        assertEquals(1, conn.closed)
        scheduler.advance(1_000)
        assertEquals(2, transport.opened.size)

        conn.events.onConnectionChange(true, 0)
        conn.events.onMtu(247, 0)
        conn.events.onServicesDiscovered(true, false)
        assertEquals(LinkProblem.SERVICE_MISSING, link.issue.value!!.problem)
        scheduler.advance(2_000)
        assertEquals(3, transport.opened.size)

        // the stack refuses to start the MTU request
        conn.refuse = "mtu"
        conn.events.onConnectionChange(true, 0)
        assertEquals(LinkState.WAITING_RETRY, link.connectionState.value)
        assertEquals(1, conn.closed)
    }

    @Test
    fun anOperationThatNeverAnswersTimesOut() {
        connectUntilDeviceInfoRead()
        scheduler.advance(10_000)
        assertEquals(LinkState.WAITING_RETRY, link.connectionState.value)
        assertEquals(LinkProblem.GATT_ERROR, link.issue.value!!.problem)
        assertEquals(1, conn.closed)
    }

    @Test
    fun connectAttemptTimesOutAndBacksOff() {
        link.connect()
        scheduler.advance(20_000)
        assertEquals(LinkState.WAITING_RETRY, link.connectionState.value)
        assertEquals(LinkProblem.CONNECT_TIMEOUT, link.issue.value!!.problem)
        assertEquals(1, transport.opened.size)
        assertEquals(1, conn.closed)
        assertEquals(listOf(1_000L), scheduler.pendingDelays())
        scheduler.advance(1_000)
        assertEquals(2, transport.opened.size)
        scheduler.advance(20_000) // the second attempt fails too: next delay doubles
        assertEquals(listOf(2_000L), scheduler.pendingDelays())
    }

    // ---- authentication ----

    @Test
    fun authenticationFailureNeedsPairingAgainAndNeverRetries() {
        for (status in listOf(5, 15, 137, 6, 61)) {
            assertTrue(GattStatus.isAuthFailure(status))
        }
        assertFalse(GattStatus.isAuthFailure(8))
        assertFalse(GattStatus.isAuthFailure(133))
        connectUntilDeviceInfoRead()
        conn.events.onRead(infoChar, ByteArray(0), GattStatus.INSUFFICIENT_AUTHENTICATION)
        assertEquals(LinkState.FAILED, link.connectionState.value)
        assertEquals(LinkProblem.AUTH_FAILED, link.issue.value!!.problem)
        assertEquals(1, conn.closed)
        scheduler.advance(10 * 60_000)
        assertEquals(1, transport.opened.size)
    }

    @Test
    fun authenticationFailureOnConnectionLossOrNotifyOrWrite() {
        completeSetup()
        conn.events.onConnectionChange(false, 6) // PIN or key missing: the adapter forgot the bond
        assertEquals(LinkProblem.AUTH_FAILED, link.issue.value!!.problem)
        assertEquals(LinkState.FAILED, link.connectionState.value)
        link.connect()
        connectUntilDeviceInfoRead_second()
        conn.events.onRead(infoChar, bytes(devInfo), 0)
        conn.events.onNotifyEnabled(statusChar, GattStatus.INSUFFICIENT_ENCRYPTION)
        assertEquals(LinkProblem.AUTH_FAILED, link.issue.value!!.problem)
    }

    @Test
    fun aSingleEarlyHciAuthDropIsRetriedTwiceInARowMeansLostKeys() {
        link.connect()
        conn.events.onConnectionChange(false, GattStatus.HCI_AUTH_FAILURE) // the adapter's 1 s encryption guard
        assertEquals(LinkState.WAITING_RETRY, link.connectionState.value)
        assertEquals(LinkProblem.GATT_ERROR, link.issue.value!!.problem)
        scheduler.advance(2_000)
        assertEquals(2, transport.opened.size)
        conn.events.onConnectionChange(false, GattStatus.HCI_AUTH_FAILURE)
        assertEquals(LinkState.FAILED, link.connectionState.value)
        assertEquals(LinkProblem.AUTH_FAILED, link.issue.value!!.problem)
    }

    @Test
    fun repeatedNoAnswerDropsRaiseTheNoAnswerIssueAndKeepRetrying() {
        link.connect()
        for (i in 1..BleVehicleLink.NO_ANSWER_LIMIT) {
            conn.events.onConnectionChange(false, GattStatus.LINK_NO_ANSWER)
            val expected = if (i >= BleVehicleLink.NO_ANSWER_LIMIT) LinkProblem.ADAPTER_NO_ANSWER else LinkProblem.GATT_ERROR
            assertEquals(expected, link.issue.value!!.problem)
            assertEquals(LinkState.WAITING_RETRY, link.connectionState.value)
            scheduler.advance(120_000)
        }
        assertTrue(transport.opened.size > BleVehicleLink.NO_ANSWER_LIMIT)
    }

    @Test
    fun anIncompleteCachedTableIsRefreshedOnceThenReportedMissing() {
        link.connect()
        conn.events.onConnectionChange(true, 0)
        conn.events.onMtu(247, 0)
        conn.events.onServicesDiscovered(true, false)
        // the fake cannot refresh: straight to SERVICE_MISSING
        assertEquals(LinkProblem.SERVICE_MISSING, link.issue.value!!.problem)
    }

    private fun connectUntilDeviceInfoRead_second() {
        conn.events.onConnectionChange(true, 0)
        conn.events.onMtu(247, 0)
        conn.events.onServicesDiscovered(true, true)
    }

    // ---- reconnect and teardown ----

    @Test
    fun lostLinkMarksDataStaleAndReconnectsWithBackoffThatResets() {
        completeSetup()
        conn.events.onNotification(vehicleData, bytes("01 00 05 00 10 27 00 00  01 02 04 00 00 2E 03"))
        assertEquals(Freshness.FRESH, link.signals.value.getValue(1).freshness(scheduler.now, PollProfile.DASHBOARD))
        val first = conn
        scheduler.advance(5_000)
        first.events.onConnectionChange(false, 8)
        assertEquals(LinkState.WAITING_RETRY, link.connectionState.value)
        assertNull(link.issue.value) // an established link that drops: just "reconnecting"
        assertEquals(1, first.closed)
        assertEquals(Freshness.STALE, link.signals.value.getValue(1).freshness(scheduler.now, PollProfile.DASHBOARD))
        assertEquals(listOf(1_000L), scheduler.pendingDelays()) // held only 5 s: a short link does not reset the backoff
        scheduler.advance(1_000)
        assertEquals(2, transport.opened.size)

        // reconnects fine and stays long enough
        conn.events.onConnectionChange(true, 0)
        conn.events.onMtu(247, 0)
        conn.events.onServicesDiscovered(true, true)
        conn.events.onRead(infoChar, bytes(devInfo), 0)
        conn.events.onNotifyEnabled(statusChar, 0)
        conn.events.onNotifyEnabled(vehicleData, 0)
        conn.events.onNotifyEnabled(cellChar, 0)
        conn.events.onRead(statusChar, bytes(statusBytes), 0)
        conn.events.onWrite(control, 0)
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
        scheduler.advance(40_000)
        conn.events.onConnectionChange(false, 8)
        // 40 s stable: the backoff starts from the beginning again
        assertEquals(listOf(1_000L), scheduler.pendingDelays())
    }

    @Test
    fun disconnectTearsDownCancelsTimersAndIsSafeTwice() {
        completeSetup()
        conn.events.onNotification(vehicleData, bytes("01 00 05 00 10 27 00 00  01 02 04 00 00 2E 03"))
        val c = conn
        link.disconnect()
        // 2026-12-14: the OFF and STOP_JOB are written first, the link goes down when they are written
        assertEquals(listOf("write:0005:0100"), c.ops.filter { it.startsWith("write:0005") })
        c.events.onWrite(control, 0)
        c.events.onWrite(control, 0)
        assertEquals(LinkState.DISCONNECTED, link.connectionState.value)
        assertEquals(1, c.disconnected)
        assertEquals(1, c.closed)
        assertEquals(Freshness.STALE, link.signals.value.getValue(1).freshness(scheduler.now, PollProfile.DASHBOARD))
        link.disconnect()
        assertEquals(LinkState.DISCONNECTED, link.connectionState.value)
        // commands after the disconnect go nowhere
        val opsBefore = c.ops.size
        link.send(ControlCommand.RequestSnapshot)
        assertEquals(opsBefore, c.ops.size)
        scheduler.advance(10 * 60_000)
        assertEquals(1, transport.opened.size)
    }

    @Test
    fun disconnectWhileWaitingToRetryCancelsTheRetry() {
        link.connect()
        scheduler.advance(20_000)
        assertEquals(LinkState.WAITING_RETRY, link.connectionState.value)
        link.disconnect()
        assertTrue(scheduler.pendingDelays().isEmpty())
        scheduler.advance(10 * 60_000)
        assertEquals(1, transport.opened.size)
        assertEquals(LinkState.DISCONNECTED, link.connectionState.value)
    }

    @Test
    fun disconnectDuringConnectAttemptClosesTheHandle() {
        link.connect()
        val c = conn
        link.disconnect()
        assertEquals(1, c.closed)
        assertTrue(scheduler.pendingDelays().isEmpty())
    }

    @Test
    fun connectAgainAfterDisconnectStartsAFreshAttempt() {
        link.connect()
        link.disconnect()
        link.connect()
        assertEquals(2, transport.opened.size)
        assertEquals(LinkState.CONNECTING, link.connectionState.value)
        link.connect() // already connecting: nothing new
        assertEquals(2, transport.opened.size)
    }

    // ---- 2026-12-10m: a stopped check keeps its cells; fault code requests keep the adapter's spacing ----

    private fun partialPass(attempted: Int) {
        val cells = List(108) { if (it < attempted) 3850 else null }
        for (p in CellBlockCodec.buildPages(cells, 7, attempted = attempted, passComplete = false)) conn.events.onNotification(cellChar, p)
    }

    @Test
    fun aStoppedCellRequestKeepsTheCellsAlreadyReadAndRaisesNoTimeoutLine() {
        completeSetup()
        link.requestCellBlock()
        conn.events.onWrite(control, 0)
        partialPass(20)
        assertEquals(20, (link.cellBlock.value as CellBlockState.Ready).block.cellMv.count { it != null })
        // the next chunk is asked, the user presses Back before it arrives
        scheduler.advance(2_500)
        link.requestCellBlock()
        conn.events.onWrite(control, 0)
        assertTrue(link.cellBlock.value is CellBlockState.Loading)
        link.abortCellRequest()
        conn.events.onWrite(control, 0) // the STOP_JOB is acknowledged
        val kept = link.cellBlock.value as CellBlockState.Ready
        assertEquals(20, kept.block.cellMv.count { it != null })
        scheduler.advance(120_000) // the 20 s timer is gone: nothing turns it into Failed, no red line
        assertSame(kept, link.cellBlock.value)
        assertNull(link.issue.value)
    }

    @Test
    fun aStoppedCellRequestWithNothingReadIsIdleNotFailed() {
        completeSetup()
        link.requestCellBlock()
        conn.events.onWrite(control, 0)
        link.abortCellRequest()
        conn.events.onWrite(control, 0) // the STOP_JOB is acknowledged
        assertEquals(CellBlockState.Idle, link.cellBlock.value)
        scheduler.advance(120_000)
        assertEquals(CellBlockState.Idle, link.cellBlock.value)
        assertNull(link.issue.value)
    }

    @Test
    fun aRealCellTimeoutLineIsClearedByAStopAndByTheNextRequest() {
        completeSetup()
        link.requestCellBlock()
        conn.events.onWrite(control, 0)
        scheduler.advance(20_000)
        assertEquals(LinkProblem.CELL_BLOCK_TIMEOUT, link.issue.value!!.problem)
        link.abortCellRequest()
        conn.events.onWrite(control, 0) // the STOP_JOB is acknowledged
        assertNull("it does not stay in the header", link.issue.value)
        // and a new request starts without the old line
        scheduler.advance(20_000)
        link.requestCellBlock()
        scheduler.advance(19_999)
        assertNull(link.issue.value)
    }

    private val devInfoDtc = "01 01 01  00 01 00  01 00  01 02 03 04 05 06  01  00  5F 00 00 00"

    private fun dtcWrites() = conn.ops.filter { it.startsWith("write:0005:04") }

    private fun answer(ecu: Int) = conn.events.onNotification(id("0007"), byteArrayOf(ecu.toByte(), 0, 0x59, 0x02, 0x0C))

    // 10v (car test 10t G2): Gateway, then Battery 1-2 s later: the adapter refuses a request that would supersede a running read (0x83 / 0x84), so the link HOLDS the
    // second one until the first ends (answer / marker / refusal); no STOP_JOB, nothing written over the running read
    @Test
    fun aSecondFaultCodeRequestWaitsForTheRunningReadAndIsWrittenAfterItsAnswer() {
        completeSetup(info = devInfoDtc)
        link.requestDtc(0)
        conn.events.onWrite(control, 0)
        assertEquals(1, dtcWrites().size)
        scheduler.advance(1_500)
        link.requestDtc(2) // Gateway, then Battery 1.5 s later
        scheduler.advance(4_000)
        assertEquals("held: the Gateway read still runs", 1, dtcWrites().size)
        assertEquals("no stop in between", 0, stopWrites())
        answer(0) // the Gateway read ends; its result is on the link
        assertEquals(0, link.dtc.value!!.ecu)
        scheduler.advance(6_100) // the adapter's spacing after the first request
        assertEquals(2, dtcWrites().size)
        assertTrue(dtcWrites().last().startsWith("write:0005:0402"))
        assertEquals(0, stopWrites())
        conn.events.onWrite(control, 0)
        answer(2)
        assertEquals(2, link.dtc.value!!.ecu)
        assertNull(link.issue.value)
    }

    @Test
    fun aHeldFaultCodeRequestIsWrittenAfterAReadThatNeverEnds() {
        completeSetup(info = devInfoDtc)
        link.requestDtc(0)
        conn.events.onWrite(control, 0)
        link.requestDtc(2)
        scheduler.advance(BleVehicleLink.DTC_JOB_MAX_MS - 100)
        assertEquals(1, dtcWrites().size)
        scheduler.advance(200)
        assertEquals("the running read is given up after its bound", 2, dtcWrites().size)
        assertTrue(dtcWrites().last().startsWith("write:0005:0402"))
    }

    @Test
    fun aHeldFaultCodeRequestIsReleasedByTheCancelMarkerOfTheRunningRead() {
        completeSetup(info = devInfoDtc)
        link.requestDtc(0)
        conn.events.onWrite(control, 0)
        link.requestDtc(2)
        conn.events.onNotification(id("0007"), byteArrayOf(0, 1, 0)) // the Gateway read ended without a result
        scheduler.advance(6_100)
        assertEquals(2, dtcWrites().size)
        assertTrue(dtcWrites().last().startsWith("write:0005:0402"))
    }

    @Test
    fun aHeldFaultCodeRequestIsNeverWrittenWhileTheLockGateIsClosedOrAfterASilence() {
        completeSetup(info = devInfoDtc)
        link.requestDtc(0)
        conn.events.onWrite(control, 0)
        link.requestDtc(2)
        conn.events.onNotification(statusChar, bytes("04 03 04 21 78 37 10 0E 00 00 00 00 03 20 01 00")) // LOCK_GATE
        answer(0)
        scheduler.advance(30_000)
        assertEquals("gate closed: the held request is dropped, not written", 1, dtcWrites().size)
    }

    @Test
    fun aSilenceDropsAHeldFaultCodeRequest() {
        completeSetup(info = devInfoDtc)
        link.requestDtc(0)
        conn.events.onWrite(control, 0)
        link.requestDtc(2)
        link.silence()
        conn.events.onWrite(control, 0) // OFF
        conn.events.onWrite(control, 0) // STOP_JOB
        answer(0)
        scheduler.advance(30_000)
        assertEquals(1, dtcWrites().size)
    }

    // The previous read ENDED (its answer came): the adapter's 5 s spacing holds; the request waits in the queue (6 s margin) and is never dropped
    @Test
    fun aFaultCodeRequestAfterAFinishedReadWaitsForTheSpacingAndIsNeverDropped() {
        completeSetup(info = devInfoDtc)
        link.requestDtc(2) // Battery
        conn.events.onWrite(control, 0)
        answer(2)
        scheduler.advance(1_400)
        link.requestDtc(0) // Battery -> Gateway
        assertEquals("inside the spacing: queued, not sent", 1, dtcWrites().size)
        assertEquals("no stop either: nothing runs on the adapter", 0, stopWrites())
        scheduler.advance(3_700)
        assertEquals(1, dtcWrites().size)
        scheduler.advance(100) // 17d: 5.2 s after the ACK of the first (its arrival was before the ack; send + 6 s would be later)
        assertEquals(2, dtcWrites().size)
        assertTrue(dtcWrites().last().startsWith("write:0005:0400"))
        conn.events.onWrite(control, 0)
        assertNull(link.issue.value)
    }

    // ---- 2026-12-10n: STOP_JOB (0x05) on stop / switch, fault code busy retries ----

    private fun stopWrites() = conn.ops.count { it.lowercase() == "write:0005:05" }
    private fun jobWrites() = conn.ops.map { it.lowercase() }.filter { it.startsWith("write:0005:04") || it.startsWith("write:0005:05") }

    @Test
    fun stoppingACellCheckSendsOneStopJobAtOnceDespiteTheCellSpacingAndNeverRepeatsIt() {
        completeSetup()
        link.requestCellBlock()
        conn.events.onWrite(control, 0)
        scheduler.advance(100) // far inside the 2.3 s spacing of cell requests
        link.abortCellRequest()
        conn.events.onWrite(control, 0) // the STOP_JOB is acknowledged
        assertEquals("the stop is written at once", 1, stopWrites())
        conn.events.onWrite(control, 0)
        scheduler.advance(120_000)
        assertEquals(1, stopWrites())
        assertNull(link.issue.value)
        assertTrue(link.cellBlock.value is CellBlockState.Idle)
    }

    @Test
    fun aRefusedStopJobIsNeitherRetriedNorShown() {
        completeSetup()
        link.requestCellBlock()
        conn.events.onWrite(control, 0)
        link.abortCellRequest()
        conn.events.onWrite(control, 0x80) // an adapter that does not know the opcode
        scheduler.advance(120_000)
        assertEquals(1, stopWrites())
        assertNull(link.issue.value)
    }

    @Test
    fun aReadCancelledByOurStopIsNoAnswerAndNoResult() {
        completeSetup(info = devInfoDtc)
        link.requestDtc(1)
        conn.events.onWrite(control, 0)
        conn.events.onNotification(id("0007"), byteArrayOf(1, 1, 0))
        assertNull("[ecu, 1, 0] is the cancel marker, not an NRC 00 result", link.dtc.value)
        assertNull(link.issue.value)
    }

    // 10v: Gateway -> Cluster -> Battery within a second: only the first is written; the later selections are held, the LAST one is written when the Gateway read ends
    @Test
    fun rapidThreeTapSwitchingHoldsTheLaterSelectionsAndWritesOnlyTheLastAfterTheFirstEnds() {
        completeSetup(info = devInfoDtc)
        link.requestDtc(0)
        conn.events.onWrite(control, 0)
        scheduler.advance(300)
        link.requestDtc(1) // Cluster
        scheduler.advance(300)
        link.requestDtc(2) // Battery
        scheduler.advance(3_000)
        assertEquals(listOf("write:0005:0400"), jobWrites())
        answer(0)
        scheduler.advance(6_100)
        assertEquals(listOf("write:0005:0400", "write:0005:0402"), jobWrites())
        assertNull(link.issue.value)
        conn.events.onWrite(control, 0)
        answer(2) // the Battery answer is the one the screen gets last
        assertEquals(2, link.dtc.value!!.ecu)
    }

    // Taps faster than the writes: the held selections replace each other, the last one is always written once the running read is over
    @Test
    fun aTapBurstFasterThanTheWritesKeepsOnlyTheLatestSelection() {
        completeSetup(info = devInfoDtc)
        link.requestDtc(0) // in flight (not acknowledged yet)
        link.requestDtc(1)
        link.requestDtc(2)
        link.requestDtc(1)
        link.requestDtc(2)
        conn.events.onWrite(control, 0)
        scheduler.advance(BleVehicleLink.DTC_JOB_MAX_MS + 100)
        assertEquals(listOf("write:0005:0400", "write:0005:0402"), jobWrites())
    }

    @Test
    fun theSameUnitIsNotAskedTwiceWhileItWaits() {
        completeSetup(info = devInfoDtc)
        link.requestDtc(1)
        conn.events.onWrite(control, 0)
        scheduler.advance(500)
        link.requestDtc(1)
        scheduler.advance(10_000)
        assertEquals(1, dtcWrites().size)
    }

    // 10o: the spacing refusal (0x83) of the LAST selection is retried with that selection, never turned into "no answer" while it is the newest
    @Test
    fun aFaultCodeRequestRefusedForTheSpacingIsRetriedWithTheLatestSelection() {
        completeSetup(info = devInfoDtc)
        collectBusy { busy ->
            link.requestDtc(0)
            conn.events.onWrite(control, 0)
            answer(0) // Gateway answered
            scheduler.advance(6_100)
            link.requestDtc(2) // Battery: the adapter says 0x83 (the write arrived early on a slow link)
            assertEquals(2, dtcWrites().size)
            conn.events.onWrite(control, 0x83)
            assertTrue(busy.isEmpty())
            link.requestDtc(1) // the user switches to Cluster before the retry
            scheduler.advance(10_000)
            conn.events.onWrite(control, 0)
            val w = dtcWrites().map { it.lowercase() }
            assertEquals("Battery is not retried any more, Cluster is the newest and is written", "write:0005:0401", w.last())
            assertTrue(busy.isEmpty())
            assertNull(link.issue.value)
        }
    }

    @Test
    fun aSpacingRefusalOfTheNewestSelectionIsRetriedUntilItRuns() {
        completeSetup(info = devInfoDtc)
        collectBusy { busy ->
            link.requestDtc(2)
            conn.events.onWrite(control, 0x83)
            scheduler.advance(10_000)
            conn.events.onWrite(control, 0)
            val w = dtcWrites().map { it.lowercase() }
            assertTrue(w.size >= 2)
            assertTrue(w.all { it == "write:0005:0402" })
            assertTrue(busy.isEmpty())
            assertNull(link.issue.value)
        }
    }

    // [ecu, 1, 0] three seconds after the write of that very request: the adapter could not start the read (no polling session in its 3 s): asked again.
    // The same marker within a moment of a newer write belongs to the read it superseded: ignored
    @Test
    fun aNoSessionMarkerOfTheLatestRequestIsRetriedAndAnEarlierUnitsMarkerIsIgnored() {
        completeSetup(info = devInfoDtc)
        link.requestDtc(0)
        conn.events.onWrite(control, 0)
        scheduler.advance(300)
        link.requestDtc(2) // Battery is held behind the Gateway read
        conn.events.onNotification(id("0007"), byteArrayOf(0, 1, 0)) // the Gateway read ended (marker of another unit)
        scheduler.advance(6_100)
        assertEquals("Battery written after the Gateway read ended", 2, dtcWrites().size)
        conn.events.onWrite(control, 0)
        conn.events.onNotification(id("0007"), byteArrayOf(2, 1, 0)) // too early after the write of Battery
        scheduler.advance(100)
        assertEquals(2, dtcWrites().size)
        scheduler.advance(2_600)
        conn.events.onNotification(id("0007"), byteArrayOf(2, 1, 0)) // 2.7 s after it: gave up waiting for the session
        scheduler.advance(8_000)
        conn.events.onWrite(control, 0)
        assertEquals("Battery is asked again", 3, dtcWrites().size)
        assertTrue(dtcWrites().last().startsWith("write:0005:0402"))
        assertNull(link.dtc.value)
    }

    private fun <T> collectBusy(block: (ArrayList<Int>) -> T): T {
        val busy = ArrayList<Int>()
        return kotlinx.coroutines.runBlocking {
            val job = launch(kotlinx.coroutines.Dispatchers.Unconfined) { link.dtcBusy.collect { busy += it } }
            try { block(busy) } finally { job.cancel() }
        }
    }

    // 10v: 0x84 (resting, no UDS-awake evidence) is retried for a few seconds only (DTC_STATE_RETRY_WINDOW_MS after the first), then the screen is told
    @Test
    fun aFaultCodeRequestRefusedAsBusyIsRetriedForAFewSecondsThenReportedAndNeverLooped() {
        completeSetup(info = devInfoDtc)
        collectBusy { busy ->
            link.requestDtc(1)
            assertEquals(1, dtcWrites().size)
            conn.events.onWrite(control, 0x84)
            assertTrue("nothing reported yet, a retry is coming", busy.isEmpty())
            scheduler.advance(2_600)
            assertEquals(2, dtcWrites().size)
            conn.events.onWrite(control, 0x84)
            assertTrue(busy.isEmpty())
            scheduler.advance(2_600)
            assertEquals(3, dtcWrites().size)
            conn.events.onWrite(control, 0x84)
            assertEquals("16f: two retries at most, the screen is told", listOf(1), busy)
            scheduler.advance(120_000)
            assertEquals("no further retry", 3, dtcWrites().size)
            assertEquals(listOf(1), busy)
            assertNull("a busy answer is no red link issue", link.issue.value)
        }
    }

    // 10v (G2): 0x83 on the second unit is retried (spacing), up to DTC_SPACING_RETRY_WINDOW_MS, then the screen is told
    @Test
    fun aFaultCodeRequestRefusedForTheSpacingIsRetriedUntilTheWindowEndsThenReported() {
        completeSetup(info = devInfoDtc)
        collectBusy { busy ->
            link.requestDtc(2)
            var refusals = 0
            while (busy.isEmpty() && refusals < 20) {
                conn.events.onWrite(control, 0x83)
                refusals++
                scheduler.advance(3_000)
            }
            assertTrue("retried several times (got ${dtcWrites().size} writes)", dtcWrites().size >= 4)
            assertEquals(listOf(2), busy)
            val n = dtcWrites().size
            scheduler.advance(60_000)
            assertEquals("not retried after the window", n, dtcWrites().size)
        }
    }

    @Test
    fun aSpacingRefusalIsNotRetriedWhileTheLockGateIsClosed() {
        completeSetup(info = devInfoDtc)
        collectBusy { busy ->
            link.requestDtc(2)
            conn.events.onNotification(statusChar, bytes("04 03 04 21 78 37 10 0E 00 00 00 00 03 20 01 00")) // LOCK_GATE
            conn.events.onWrite(control, 0x83)
            scheduler.advance(60_000)
            assertEquals(1, dtcWrites().size)
            assertTrue("no busy text either: the car is locked", busy.isEmpty())
        }
    }

    private fun snapshotWrites() = conn.ops.count { it.lowercase().startsWith("write:0005:02") }

    // 10v (H6): one refused keep-alive (0x02 / 0x83) must not let the adapter's 5 s lease run out: it is asked again after the spacing
    @Test
    fun aRefusedKeepAliveDuringACellCheckIsAskedAgainAfterTheSpacing() {
        link = newLink(keepAliveMs = 3_000)
        completeSetup()
        link.requestCellBlock()
        conn.events.onWrite(control, 0)
        scheduler.advance(3_000)
        assertEquals(1, snapshotWrites())
        conn.events.onWrite(control, 0x83) // refused
        scheduler.advance(1_200)
        assertEquals("asked again about a second later, not at the next 3 s tick", 2, snapshotWrites())
        assertTrue(link.cellBlock.value is CellBlockState.Loading)
        assertNull("an absorbed refusal shows no line", link.issue.value)
    }

    @Test
    fun aRefusedKeepAliveIsRetriedAFewTimesAtMostInARow() {
        link = newLink(keepAliveMs = 100_000)
        completeSetup()
        link.requestCellBlock()
        conn.events.onWrite(control, 0)
        // the regular keep-alive is far away; only the retries count
        link.send(ControlCommand.RequestSnapshot)
        val seen = snapshotWrites()
        repeat(6) {
            conn.events.onWrite(control, 0x83)
            scheduler.advance(1_200)
        }
        assertTrue("a bounded number of retries", snapshotWrites() - seen <= BleVehicleLink.SNAPSHOT_RETRIES)
        assertTrue(snapshotWrites() - seen >= 1)
    }

    @Test
    fun aRefusedKeepAliveIsNotRetriedWhileTheLockGateIsClosed() {
        link = newLink(keepAliveMs = 3_000)
        completeSetup()
        link.requestCellBlock()
        conn.events.onWrite(control, 0)
        scheduler.advance(3_000)
        conn.events.onNotification(statusChar, bytes("04 03 04 21 78 37 10 0E 00 00 00 00 03 20 01 00")) // LOCK_GATE
        conn.events.onWrite(control, 0x83)
        scheduler.advance(1_200)
        assertEquals(1, snapshotWrites())
    }

    @Test
    fun aRefusedKeepAliveIsNotRetriedAfterASilence() {
        link = newLink(keepAliveMs = 3_000)
        completeSetup()
        link.requestCellBlock()
        conn.events.onWrite(control, 0)
        scheduler.advance(3_000)
        link.setCanAllowed(false)
        conn.events.onWrite(control, 0x83)
        scheduler.advance(10_000)
        assertEquals(1, snapshotWrites())
    }

    // 10v (Resume): a link that waits for its reconnect backoff connects at once
    @Test
    fun reconnectNowSkipsTheBackoff() {
        link.connect()
        conn.events.onConnectionChange(false, 133)
        assertEquals(LinkState.WAITING_RETRY, link.connectionState.value)
        assertEquals(1, transport.opened.size)
        link.reconnectNow()
        assertEquals(LinkState.CONNECTING, link.connectionState.value)
        assertEquals("connecting at once, no waiting", 2, transport.opened.size)
    }

    @Test
    fun reconnectNowDoesNothingWithoutAWishOrAfterAHardFailure() {
        link.reconnectNow()
        assertTrue(transport.opened.isEmpty())
        env.bonded = false
        link.connect()
        assertEquals(LinkState.FAILED, link.connectionState.value)
        link.reconnectNow()
        assertEquals("no bond: stays failed, the user pairs again", LinkState.FAILED, link.connectionState.value)
    }

    @Test
    fun aFaultCodeRequestRefusedWhileTheStatusSaysLockGateIsNotRetriedAndNotBusy() {
        completeSetup(info = devInfoDtc)
        collectBusy { busy ->
            // Status byte 14 bit 0 = LOCK_GATE
            conn.events.onNotification(statusChar, bytes("04 03 04 21 78 37 10 0E 00 00 00 00 03 20 01 00"))
            assertTrue(link.status.value!!.lockGate)
            link.requestDtc(1)
            assertEquals(1, dtcWrites().size)
            conn.events.onWrite(control, 0x84)
            scheduler.advance(120_000)
            assertEquals("no retry loop on a gate 0x84", 1, dtcWrites().size)
            assertTrue("no adapter-busy text", busy.isEmpty())
            assertNull(link.issue.value)
        }
    }

    @Test
    fun aBusyRetryOfAnOlderSelectionIsDroppedWhenAnotherUnitWasSelected() {
        completeSetup(info = devInfoDtc)
        collectBusy { busy ->
            link.requestDtc(1)
            conn.events.onWrite(control, 0x84)
            link.requestDtc(2) // before the retry of Cluster
            scheduler.advance(10_000)
            conn.events.onWrite(control, 0x84)
            scheduler.advance(10_000)
            conn.events.onWrite(control, 0)
            val w = dtcWrites().map { it.lowercase() }
            assertEquals("Cluster is not asked again, Battery is the retried one", "write:0005:0401", w.first())
            assertTrue(w.drop(1).all { it == "write:0005:0402" })
            assertTrue(busy.none { it == 1 })
        }
    }

    @Test
    fun twoBatchRequestsAreSpacedByMoreThanTheAdapterOneSecond() {
        completeSetup()
        link.send(ControlCommand.SetPollProfile(PollProfile.DASHBOARD))
        conn.events.onWrite(control, 0)
        scheduler.advance(100)
        link.send(ControlCommand.SetPollProfile(PollProfile.CHARGING))
        scheduler.advance(1_000)
        assertEquals("1.1 s after the first is still too early (the adapter wants 1 s, the app keeps 1.3 s)", 1, conn.ops.count { it.startsWith("write:0005:01") })
        scheduler.advance(300)
        assertEquals(2, conn.ops.count { it.startsWith("write:0005:01") })
    }

    // ---- poll profile: a normal control write, never repeated by the link itself (the switching link asks again) ----

    private fun profileWrites() = conn.ops.count { it == "write:0005:0101" }

    @Test
    fun pollProfileIsJustAControlWriteAndNeverRepeatedByTheLink() {
        completeSetup()
        assertEquals(0, profileWrites())                                   // nothing is asked on its own
        link.send(ControlCommand.SetPollProfile(PollProfile.DASHBOARD))
        assertEquals(1, profileWrites())
        conn.events.onWrite(control, 0)
        scheduler.advance(10 * 60_000L)                                    // the status keeps saying OFF: still no retry here
        assertEquals(1, profileWrites())
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
    }

    // ---- ReconnectPolicy ----

    @Test
    fun backoffDoublesUpToTheLimitAndResetsAfterAStableLink() {
        val p = ReconnectPolicy(baseMs = 1_000, maxMs = 60_000, stableMs = 30_000)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L), List(8) { p.nextDelayMs() })
        assertEquals(1_000L, p.nextDelayMs(connectedForMs = 30_000))
        assertEquals(2_000L, p.nextDelayMs(connectedForMs = 29_999))
        p.reset()
        assertEquals(1_000L, p.nextDelayMs())
        // very many failures never overflow
        repeat(500) { p.nextDelayMs() }
        assertEquals(60_000L, p.nextDelayMs())
    }

    // ---- silence (2026-12-14): focus lost -> nothing asks the car any more ----

    private fun controlWrites() = conn.ops.filter { it.startsWith("write:0005") }.map { it.removePrefix("write:0005:") }

    @Test
    fun silencePurgesQueuedRequestsAndWritesOffThenStopJobFirst() {
        completeSetup(info = devInfoDtc)
        link.send(ControlCommand.SetPollProfile(PollProfile.DASHBOARD)) // on its way
        link.requestDtc(1)                                              // queued behind it
        link.silence()
        conn.events.onWrite(control, 0)
        assertEquals(listOf("0101", "0100"), controlWrites())            // OFF before anything else, the fault code read is gone
        conn.events.onWrite(control, 0)
        assertEquals(listOf("0101", "0100", "05"), controlWrites())
        conn.events.onWrite(control, 0)
        scheduler.advance(60_000)
        assertEquals(0, dtcWrites().size)
    }

    @Test
    fun offIsWrittenAtOnceWithoutBatchSpacing() {
        completeSetup()
        link.send(ControlCommand.SetPollProfile(PollProfile.DASHBOARD))
        conn.events.onWrite(control, 0)
        scheduler.advance(100)                                           // far inside the 2.3 s batch spacing
        link.silence()
        assertEquals(listOf("0101", "0100"), controlWrites())
    }

    @Test
    fun anOffRefusedOnceIsRetriedOnceAndNeverInALoop() {
        completeSetup()
        link.silence()
        assertEquals(listOf("0100"), controlWrites())
        conn.events.onWrite(control, AdapterWire.ERR_RATE_LIMITED)       // refused
        scheduler.advance(BleVehicleLink.OFF_RETRY_DELAY_MS)             // the retry does not wait for the refusal hold
        assertEquals(listOf("0100", "0100"), controlWrites())
        conn.events.onWrite(control, AdapterWire.ERR_RATE_LIMITED)       // refused again: no further try
        scheduler.advance(3_000)
        conn.events.onWrite(control, 0)                                  // the STOP_JOB behind them
        scheduler.advance(60_000)
        assertEquals("exactly two OFF writes, never a loop", 2, controlWrites().count { it == "0100" })
    }

    @Test
    fun aPendingFaultCodeRetryIsCancelledBySilence() {
        completeSetup(info = devInfoDtc)
        link.requestDtc(0)
        conn.events.onWrite(control, AdapterWire.ERR_NOT_ALLOWED_NOW)     // busy: a retry is timed
        assertEquals(1, dtcWrites().size)
        link.silence()
        conn.events.onWrite(control, 0)                                   // OFF
        scheduler.advance(3_000)                                          // the STOP_JOB waits for the refusal hold
        conn.events.onWrite(control, 0)
        scheduler.advance(60_000)
        assertEquals("no retry after the silence", 1, dtcWrites().size)
    }

    @Test
    fun whileGatedNothingThatAsksTheCarIsWritten() {
        completeSetup(info = devInfoDtc)
        link.setCanAllowed(false)
        val before = controlWrites().size
        link.requestDtc(0)
        link.requestCellBlock()
        link.send(ControlCommand.SetPollProfile(PollProfile.DASHBOARD))
        link.send(ControlCommand.RequestSnapshot)
        link.send(ControlCommand.RequestDtc(1))
        assertEquals(before, controlWrites().size)
        link.send(ControlCommand.SetPollProfile(PollProfile.OFF))        // OFF always passes
        assertEquals(listOf("0100"), controlWrites().drop(before))
        conn.events.onWrite(control, 0)
        link.setCanAllowed(true)                                          // an explicit resume opens the gate again
        scheduler.advance(3_000)
        link.send(ControlCommand.SetPollProfile(PollProfile.DASHBOARD))
        assertEquals("0101", controlWrites().last())
    }

    @Test
    fun disconnectWaitsForTheOffAndGivesUpAfterTwoSeconds() {
        completeSetup()
        val c = conn
        link.disconnect()
        assertEquals(0, c.disconnected)
        c.events.onWrite(control, 0)                                     // OFF written
        assertEquals(0, c.disconnected)
        c.events.onWrite(control, 0)                                     // STOP_JOB written: down now
        assertEquals(1, c.disconnected)
        assertEquals(LinkState.DISCONNECTED, link.connectionState.value)
        // a link whose write never completes still goes down
        link.connect()
        val c2 = conn
        c2.events.onConnectionChange(true, 0)
        c2.events.onMtu(247, 0)
        c2.events.onServicesDiscovered(true, true)
        c2.events.onRead(infoChar, bytes(devInfo), 0)
        c2.events.onNotifyEnabled(statusChar, 0)
        c2.events.onNotifyEnabled(vehicleData, 0)
        c2.events.onNotifyEnabled(cellChar, 0)
        c2.events.onRead(statusChar, bytes(statusBytes), 0)
        link.disconnect()
        assertEquals(0, c2.disconnected)
        scheduler.advance(BleVehicleLink.DISCONNECT_WAIT_MS)
        assertEquals(1, c2.disconnected)
    }

    @Test
    fun aReadInProgressKeepsTheAdapterLeaseAliveOnlyWhileFocused() {
        link = newLink(keepAliveMs = BleVehicleLink.KEEP_ALIVE_MS)
        completeSetup(info = devInfoDtc)
        link.requestDtc(0)
        conn.events.onWrite(control, 0)
        scheduler.advance(BleVehicleLink.KEEP_ALIVE_MS)
        assertEquals("02", controlWrites().last())                        // REQUEST_SNAPSHOT keep-alive
        conn.events.onWrite(control, 0)
        link.silence()                                                    // unfocused: no more keep-alive
        conn.events.onWrite(control, 0)
        conn.events.onWrite(control, 0)
        val n = controlWrites().size
        scheduler.advance(60_000)
        assertEquals(n, controlWrites().size)
    }

    @Test
    fun noKeepAliveWithoutAnOutstandingRead() {
        completeSetup(info = devInfoDtc)
        scheduler.advance(60_000)
        assertEquals(emptyList<String>(), controlWrites())
    }

    private fun cellWrites() = conn.ops.count { it.lowercase().startsWith("write:0005:03") }

    // 10w (car test 10v): the cell check start (0x03) refused 0x84 / 0x83 is asked again for a while, the check stays Loading meanwhile
    @Test
    fun aRefusedCellCheckStartIsAskedAgainAndStaysLoading() {
        completeSetup()
        link.requestCellBlock()
        assertEquals(1, cellWrites())
        conn.events.onWrite(control, 0x84)
        assertTrue(link.cellBlock.value is CellBlockState.Loading)
        scheduler.advance(3_000)
        assertEquals("asked again", 2, cellWrites())
        assertTrue(link.cellBlock.value is CellBlockState.Loading)
        assertEquals(0, link.cellBusyCount)
        assertNull(link.issue.value)
    }

    @Test
    fun aCellStartRefusedAsWrongMomentGivesUpAfterAFewSecondsAsBusy() {
        completeSetup()
        link.requestCellBlock()
        var guard = 0
        while (link.cellBlock.value is CellBlockState.Loading && guard++ < 20) {
            conn.events.onWrite(control, 0x84)
            scheduler.advance(3_000)
        }
        assertEquals(CellBlockState.Failed, link.cellBlock.value)
        assertEquals(1, link.cellBusyCount)
        val n = cellWrites()
        assertTrue(n in 3..5)
        scheduler.advance(60_000)
        assertEquals("no more retries", n, cellWrites())
    }

    @Test
    fun aCellStartRefusedForTheSpacingIsRetriedLongerThanAWrongMoment() {
        completeSetup()
        link.requestCellBlock()
        repeat(4) {
            conn.events.onWrite(control, 0x83)
            scheduler.advance(3_000)
        }
        assertTrue("still retried after 12 s", link.cellBlock.value is CellBlockState.Loading)
        assertTrue(cellWrites() >= 4)
    }

    @Test
    fun aCellStartRefusedByTheLockGateIsNotRetried() {
        completeSetup()
        link.requestCellBlock()
        conn.events.onNotification(statusChar, bytes("04 03 04 21 78 37 10 0E 00 00 00 00 03 20 01 00")) // LOCK_GATE
        conn.events.onWrite(control, 0x84)
        scheduler.advance(60_000)
        assertEquals(1, cellWrites())
        assertEquals(CellBlockState.Failed, link.cellBlock.value)
    }

    @Test
    fun aCellStartRetryIsDroppedByASilence() {
        completeSetup()
        link.requestCellBlock()
        conn.events.onWrite(control, 0x84)
        link.setCanAllowed(false)
        scheduler.advance(60_000)
        assertEquals(1, cellWrites())
    }

    // 10x (car test 10w): Gateway, 1 s later Battery, 2 s later Cluster while the adapter is BETWEEN batches (state 2, not "polling"): the old guard dropped the
    // taps silently and the screen ended on "adapter busy". Now every tap is written or visibly held / replaced (diag lines), the last selection runs after the first read
    private val betweenBatches = "02 03 03 21 78 37 10 0E 00 00 00 00 01 20 00 00"

    @Test
    fun threeFastSelectionsBetweenBatchesAreNeverDroppedSilently() {
        val lines = ArrayList<String>()
        link = BleVehicleLink(transport, env, scheduler, scheduler.clock, { address }, ReconnectPolicy(), diag = { lines += it }, keepAliveMs = Long.MAX_VALUE / 4)
        completeSetup(info = devInfoDtc)
        collectBusy { busy ->
            conn.events.onNotification(statusChar, bytes(betweenBatches))
            link.requestDtc(0) // Gateway
            assertEquals("the batch start goes first, never the cached state", 0, dtcWrites().size)
            conn.events.onWrite(control, 0)
            scheduler.advance(BleVehicleLink.DTC_START_SETTLE_MS)
            assertEquals(1, dtcWrites().size)
            conn.events.onWrite(control, 0)
            scheduler.advance(1_000)
            conn.events.onNotification(statusChar, bytes("03 03 03 21 78 37 10 0E 00 00 00 00 01 20 00 00")) // a batch runs
            link.requestDtc(2) // Battery
            scheduler.advance(2_000)
            conn.events.onNotification(statusChar, bytes(betweenBatches))
            link.requestDtc(1) // Cluster
            assertTrue(lines.any { it.contains("unit 2") && it.contains("held") })
            assertTrue(lines.any { it.contains("replaced by unit 1") })
            scheduler.advance(2_000)
            answer(0) // Gateway result arrives
            assertEquals(0, link.dtc.value!!.ecu)
            assertTrue("busy is not shown for a request that is only waiting", busy.isEmpty())
            scheduler.advance(6_100)
            assertEquals("write:0005:0101", conn.ops.last().lowercase()) // the released request starts its batch first
            conn.events.onWrite(control, 0)
            scheduler.advance(BleVehicleLink.DTC_START_SETTLE_MS)
            assertEquals(listOf("write:0005:0400", "write:0005:0401"), jobWrites())
            assertTrue(lines.any { it.contains("unit 1") && it.contains("released") && it.contains("answer of unit 0") })
            conn.events.onWrite(control, 0)
            answer(1)
            assertEquals(1, link.dtc.value!!.ecu)
            assertTrue(busy.isEmpty())
        }
    }

    // ---- 10t (WIRE.md 0u.2): a 0x04 is only accepted while a batch runs; against a resting adapter (state 1) the link starts a batch first ----

    private val resting = "01 03 03 21 78 37 10 0E 00 00 00 00 01 20 00 00"
    private val polling = "03 03 03 21 78 37 10 0E 00 00 00 00 01 20 00 00"
    private val restingGate = "01 03 04 21 78 37 10 0E 00 00 00 00 03 20 01 00"
    private fun batchStarts() = conn.ops.count { it.lowercase().startsWith("write:0005:01") && it.lowercase() != "write:0005:0100" }

    // Completes the writes the link makes and plays the adapter: a batch start is followed by the polling Status after [batchDelayMs], a 0x04 by its answer. Returns true when the read was answered
    private fun playRead(ecu: Int, maxMs: Long = 20_000, batchDelayMs: Long = 300, lastWritePending: Boolean = true): Boolean {
        var acked = conn.ops.size - (if (lastWritePending && conn.ops.lastOrNull()?.startsWith("write:") == true) 1 else 0)
        var startedAt: Long? = null
        var simPolling = false
        var t = 0L
        while (t < maxMs) {
            if (conn.ops.size > acked && conn.ops.last() == "read:0003") {
                conn.events.onRead(statusChar, bytes(if (simPolling) polling else resting), 0)
                acked = conn.ops.size
            }
            if (conn.ops.size > acked && conn.ops.last().startsWith("write:")) {
                val w = conn.ops.last().lowercase()
                conn.events.onWrite(control, 0)
                acked = conn.ops.size
                if (w.startsWith("write:0005:01") && w != "write:0005:0100") startedAt = t
                if (w == "write:0005:04" + "%02x".format(ecu)) { answer(ecu); conn.events.onNotification(statusChar, bytes(resting)); return true }
            }
            if (startedAt != null && t - startedAt >= batchDelayMs) { startedAt = null; simPolling = true; conn.events.onNotification(statusChar, bytes(polling)) }
            scheduler.advance(100); t += 100
        }
        return false
    }

    // (a) state 1: the batch start goes first; 17d: the 0x04 follows DTC_START_SETTLE_MS after the start's ACK (WIRE.md 0s.3 item 1, back to back), no Status read
    @Test
    fun aFaultCodeRequestInStateOneStartsABatchFirstAndWritesTheRequestOnceItRuns() {
        completeSetup(info = devInfoDtc)
        conn.events.onNotification(statusChar, bytes(resting))
        link.requestDtc(1)
        assertEquals("write:0005:0101", conn.ops.last().lowercase())
        assertEquals("no 0x04 against a resting adapter", 0, dtcWrites().size)
        scheduler.advance(2_000)
        assertEquals("never before the start is acknowledged", 0, dtcWrites().size)
        val reads = conn.ops.count { it == "read:0003" }
        conn.events.onWrite(control, 0)
        scheduler.advance(BleVehicleLink.DTC_START_SETTLE_MS - 1)
        assertEquals("the adapter needs its owner round and two ticks", 0, dtcWrites().size)
        scheduler.advance(1)
        assertEquals(listOf("write:0005:0401"), dtcWrites().map { it.lowercase() })
        assertEquals(1, batchStarts())
        assertEquals("no Status read in between (a GATT round trip of up to 1 s on the idle link)", reads, conn.ops.count { it == "read:0003" })
    }

    // 17d: a notified polling Status after the start sends the 0x04 at once (no settle wait); one before the start does not count
    @Test
    fun aPollingStatusNotifiedAfterTheStartSendsTheRequestAtOnce() {
        completeSetup(info = devInfoDtc)
        conn.events.onNotification(statusChar, bytes(resting))
        link.requestDtc(2)
        conn.events.onWrite(control, 0)
        scheduler.advance(100)
        conn.events.onNotification(statusChar, bytes(polling))
        assertEquals(listOf("write:0005:0402"), dtcWrites().map { it.lowercase() })
        conn.events.onWrite(control, 0)
        scheduler.advance(1_000)
        assertEquals("the settle timer does not write it twice", 1, dtcWrites().size)
    }

    // the profile of the earlier batch requests is reused
    @Test
    fun theBatchStartUsesTheProfileOfTheLastBatchRequest() {
        completeSetup(info = devInfoDtc)
        link.send(ControlCommand.SetPollProfile(PollProfile.DRIVING))
        conn.events.onWrite(control, 0)
        conn.events.onNotification(statusChar, bytes(resting))
        scheduler.advance(2_000)
        link.requestDtc(0)
        assertEquals("write:0005:0102", conn.ops.last().lowercase())
    }

    // (b) a 0x84 with the gate bit 0 and no batch: the batch is started and the request asked again once, never the 0x04 alone
    @Test
    fun aRefusalAsNoSessionStartsABatchAndRetriesOnceNeverTheRequestAlone() {
        completeSetup(info = devInfoDtc)
        collectBusy { busy ->
            conn.events.onNotification(statusChar, bytes(polling))
            link.requestDtc(2)
            assertEquals(1, dtcWrites().size)
            conn.events.onNotification(statusChar, bytes(resting)) // the batch ended meanwhile
            conn.events.onWrite(control, 0x84)
            assertEquals(0, batchStarts())
            scheduler.advance(2_700) // retry delay and the adapter hold after a refusal
            assertEquals("the retry is a batch start", 1, batchStarts())
            assertEquals("no second 0x04 yet", 1, dtcWrites().size)
            conn.events.onWrite(control, 0)
            conn.events.onNotification(statusChar, bytes(polling))
            assertEquals(2, dtcWrites().size)
            assertTrue(busy.isEmpty())
        }
    }

    // 17d: the 0x04 after an accepted start is refused 0x84 every time (no batch came up): every retry is a new batch start first, never the 0x04 alone; bounded, then the screen is told
    @Test
    fun withoutAPollingStatusTheRequestIsNeverRepeatedAloneAndTheScreenIsToldInTheWindow() {
        completeSetup(info = devInfoDtc)
        collectBusy { busy ->
            conn.events.onNotification(statusChar, bytes(resting))
            link.requestDtc(2)
            var acked = conn.ops.size - 1
            var t = 0L
            var lastWasStart = false
            while (t < 40_000) {
                if (conn.ops.size > acked && conn.ops.last().startsWith("write:")) {
                    val w = conn.ops.last().lowercase(); acked = conn.ops.size
                    if (w == "write:0005:0402") {
                        assertTrue("every 0x04 follows its own batch start", lastWasStart)
                        lastWasStart = false
                        conn.events.onWrite(control, 0x84)
                    } else { lastWasStart = w.startsWith("write:0005:01"); conn.events.onWrite(control, 0) }
                }
                scheduler.advance(100); t += 100
            }
            assertEquals("first 0x04 plus two retries", 3, dtcWrites().size)
            assertEquals(3, batchStarts())
            assertEquals(listOf(2), busy)
        }
    }

    // (c) the lock gate bit is set: nothing is started or written
    @Test
    fun aFaultCodeRequestWithTheLockGateBitSetStartsNothingInStateOne() {
        completeSetup(info = devInfoDtc)
        collectBusy { busy ->
            conn.events.onNotification(statusChar, bytes(restingGate))
            assertTrue(link.status.value!!.lockGate)
            link.requestDtc(1)
            scheduler.advance(60_000)
            assertEquals(emptyList<String>(), controlWrites())
            assertTrue(busy.isEmpty())
        }
    }

    // (d) a batch already runs: the 0x04 goes out directly
    @Test
    fun aFaultCodeRequestWhileABatchRunsIsWrittenDirectly() {
        completeSetup(info = devInfoDtc)
        conn.events.onNotification(statusChar, bytes(polling))
        link.requestDtc(0)
        assertEquals(listOf("write:0005:0400"), controlWrites().map { "write:0005:$it".lowercase() })
        assertEquals(0, batchStarts())
    }

    // The start of the batch is refused by the gate: nothing follows
    @Test
    fun aBatchStartRefusedByTheGateEndsTheFaultCodeRequest() {
        completeSetup(info = devInfoDtc)
        collectBusy { busy ->
            conn.events.onNotification(statusChar, bytes(resting))
            link.requestDtc(1)
            conn.events.onNotification(statusChar, bytes(restingGate))
            conn.events.onWrite(control, 0x84)
            scheduler.advance(60_000)
            assertEquals(0, dtcWrites().size)
            assertEquals(1, batchStarts())
            assertTrue(busy.isEmpty())
        }
    }

    // (e) Gateway, Cluster, Battery in a row (5 s apart as in the car test of 2026-12-16): every read gets its batch and is answered
    @Test
    fun fastGatewayClusterBatterySequenceGivesThreeSuccessfulReads() {
        completeSetup(info = devInfoDtc)
        collectBusy { busy ->
            conn.events.onNotification(statusChar, bytes(resting))
            for (ecu in intArrayOf(0, 1, 2)) {
                link.requestDtc(ecu)
                assertTrue("unit $ecu answered", playRead(ecu))
                assertEquals(ecu, link.dtc.value!!.ecu)
                scheduler.advance(5_000 - 100)
            }
            assertEquals(listOf("write:0005:0400", "write:0005:0401", "write:0005:0402"), dtcWrites().map { it.lowercase() })
            assertEquals("one batch start per read", 3, batchStarts())
            assertTrue(busy.isEmpty())
            assertNull(link.issue.value)
        }
    }

    // Real car 2026-12-16: the cached Status still said "polling" while the adapter rested. 0x04 must not go first; the batch start does, then the 0x04 after a new Status
    @Test
    fun aStalePollingStatusIsTreatedAsRestingAndTheBatchStartGoesFirst() {
        link = newLink(statusFreshMs = BleVehicleLink.DTC_STATUS_FRESH_MS)
        completeSetup(info = devInfoDtc)
        conn.events.onNotification(statusChar, bytes(polling))
        scheduler.advance(5_000) // no Status since: the batch ended unseen
        link.requestDtc(2)
        assertEquals(0, dtcWrites().size)
        assertEquals("write:0005:0101", conn.ops.last().lowercase())
        assertEquals("the old polling Status is no proof", 0, dtcWrites().size)
        conn.events.onWrite(control, 0)
        scheduler.advance(BleVehicleLink.DTC_START_SETTLE_MS)
        assertEquals(1, dtcWrites().size)
    }

    // Real car 2026-12-16 (repeat): the adapter's batch ended silently after the answer, the cached Status still said "polling", the next tap 3 s later. The batch start
    // goes first, then (17d) the 0x04 after the settle time. A tap while a batch really runs is harmless (the 0x01 is accepted, it only renews the lease)
    @Test
    fun aTapAfterABatchThatEndedSilentlyStartsABatchFirstAndReadsTheStatus() {
        val lines = ArrayList<String>()
        link = BleVehicleLink(transport, env, scheduler, scheduler.clock, { address }, ReconnectPolicy(), diag = { lines += it }, keepAliveMs = Long.MAX_VALUE / 4)
        completeSetup(info = devInfoDtc)
        conn.events.onNotification(statusChar, bytes(polling))
        link.requestDtc(0) // direct is not possible: the cached Status is no proof
        assertEquals(0, dtcWrites().size)
        assertEquals("write:0005:0101", conn.ops.last().lowercase())
        conn.events.onWrite(control, 0)
        scheduler.advance(BleVehicleLink.DTC_START_SETTLE_MS)
        assertEquals(listOf("write:0005:0400"), dtcWrites().map { it.lowercase() })
        conn.events.onWrite(control, 0)
        scheduler.advance(700)
        answer(0) // the batch ends silently, the Status stays "polling"
        scheduler.advance(3_000)
        link.requestDtc(1)
        scheduler.advance(3_500) // the adapter's 5 s spacing of fault code requests, then the start
        assertEquals("not a direct 0x04 on the old Status", 1, dtcWrites().size)
        assertEquals(2, batchStarts())
        assertTrue(lines.any { it.contains("unit 0 answered") })
    }

    @Test
    fun aTapWhileABatchReallyRunsGetsItsRequestAfterTheFirstStatusRead() {
        completeSetup(info = devInfoDtc)
        conn.events.onNotification(statusChar, bytes(polling))
        link.requestDtc(2)
        conn.events.onWrite(control, 0)
        scheduler.advance(BleVehicleLink.DTC_START_SETTLE_MS)
        assertEquals(1, dtcWrites().size)
    }

    // (f) the cell check start keeps its own retry path (a refused 0x03 start is asked again, no batch start by the link)
    @Test
    fun aRefusedCellCheckStartIsStillOnlyRetriedAsBefore() {
        completeSetup()
        conn.events.onNotification(statusChar, bytes(polling))
        link.requestCellBlock()
        assertEquals(1, cellWrites())
        conn.events.onWrite(control, 0x84)
        scheduler.advance(2_700)
        assertEquals(2, cellWrites())
        assertEquals("the link never starts a batch for a cell request", 0, batchStarts())
    }

    @Test
    fun aRequestWhileTheAdapterIsInFaultIsToldToTheScreenAtOnceNotDroppedSilently() {
        val lines = ArrayList<String>()
        link = BleVehicleLink(transport, env, scheduler, scheduler.clock, { address }, ReconnectPolicy(), diag = { lines += it }, keepAliveMs = Long.MAX_VALUE / 4)
        completeSetup(info = devInfoDtc)
        collectBusy { busy ->
            conn.events.onNotification(statusChar, bytes("06 03 03 21 78 37 10 0E 00 00 00 00 01 20 00 00"))
            link.requestDtc(2)
            assertEquals(0, dtcWrites().size)
            assertEquals(listOf(2), busy)
            assertTrue(lines.any { it.contains("not sent") })
        }
    }

    // 16f (car test 16e): the 0x04 must not wait behind queued Status reads and keep-alives; they are dropped ahead of it, the decision-to-write delay is logged
    @Test
    fun theFaultCodeRequestOvertakesQueuedStatusReadsAndKeepAlivesAndLogsTheQueueDelay() {
        val lines = ArrayList<String>()
        link = BleVehicleLink(transport, env, scheduler, scheduler.clock, { address }, ReconnectPolicy(), diag = { lines += it }, keepAliveMs = Long.MAX_VALUE / 4)
        completeSetup(info = devInfoDtc)
        conn.events.onNotification(statusChar, bytes(resting))
        link.requestDtc(1)
        assertEquals("write:0005:0101", conn.ops.last().lowercase())
        link.send(ControlCommand.SetWeb(1)) // another write queued behind the start
        conn.events.onWrite(control, 0) // start accepted; the queued write goes out and is in flight at the decision
        assertEquals("write:0005:2401", conn.ops.last().lowercase())
        link.send(ControlCommand.RequestSnapshot) // queued behind it
        scheduler.advance(BleVehicleLink.DTC_START_SETTLE_MS) // the 0x04 is decided
        val before = conn.ops.size
        scheduler.advance(10)
        conn.events.onWrite(control, 0)
        assertEquals("the queued keep-alive is dropped, the 0x04 is next", "write:0005:0401", conn.ops.last().lowercase())
        assertEquals(before + 1, conn.ops.size)
        assertTrue(conn.ops.none { it.lowercase() == "write:0005:02" })
        assertTrue(lines.any { it.contains("0x04 of unit 1 written 10 ms after the decision") && it.contains("ms after the batch start write") })
        assertTrue(lines.any { it.contains("dropped ahead of the 0x04") })
    }

    // 16f: 0x84 of the rest state: a batch start, wait for state 3, the 0x04 at once; bounded (2 retries), then given up and told; the starts are at least 1 s apart
    @Test
    fun aRestStateRefusalIsRetriedWithABatchStartAtMostTwiceAndTheStartsAreOneSecondApart() {
        val lines = ArrayList<String>()
        link = BleVehicleLink(transport, env, scheduler, scheduler.clock, { address }, ReconnectPolicy(), diag = { lines += it }, keepAliveMs = Long.MAX_VALUE / 4)
        completeSetup(info = devInfoDtc)
        collectBusy { busy ->
            conn.events.onNotification(statusChar, bytes(polling))
            link.requestDtc(2)
            val startTimes = ArrayList<Long>()
            var acked = conn.ops.size - 1
            var t = 0L
            var polledAt: Long? = null
            while (t < 40_000) {
                if (conn.ops.size > acked && conn.ops.last() == "read:0003") {
                    conn.events.onRead(statusChar, bytes(if (polledAt != null) polling else resting), 0); acked = conn.ops.size
                }
                if (conn.ops.size > acked && conn.ops.last().startsWith("write:")) {
                    val w = conn.ops.last().lowercase(); acked = conn.ops.size
                    if (w == "write:0005:0402") { polledAt = null; conn.events.onNotification(statusChar, bytes(resting)); conn.events.onWrite(control, 0x84) }
                    else { conn.events.onWrite(control, 0); if (w.startsWith("write:0005:01")) { startTimes += scheduler.clock.nowMs(); polledAt = scheduler.clock.nowMs() + 200 } }
                }
                if (polledAt != null && scheduler.clock.nowMs() >= polledAt!!) { conn.events.onNotification(statusChar, bytes(polling)); polledAt = polledAt }
                scheduler.advance(100); t += 100
            }
            assertEquals("first 0x04 plus two retries, no loop", 3, dtcWrites().size)
            assertEquals(listOf(2), busy)
            for (i in 1 until startTimes.size) assertTrue("starts >= 1 s apart", startTimes[i] - startTimes[i - 1] >= 1_000)
            assertTrue(lines.any { it.contains("given up") })
        }
    }

    // ---- 17d (car test 17c: 17 x 0x83 on batch starts, 3 LATE 0x04, 2 x 0x84 of the rest state) ----

    private fun linkWithLog(lines: ArrayList<String>) =
        BleVehicleLink(transport, env, scheduler, scheduler.clock, { address }, ReconnectPolicy(), keepAliveMs = Long.MAX_VALUE / 4,
            statusFreshMs = BleVehicleLink.DTC_STATUS_FRESH_MS, diag = { lines += it })

    // A 0x83 of another opcode right after the start (here a keep-alive) does not hold the 0x04 for 2.5 s: it goes out at the settle time
    @Test
    fun aSpacingRefusalOfAnotherWriteDoesNotDelayTheFaultCodeRequest() {
        val lines = ArrayList<String>()
        link = linkWithLog(lines)
        completeSetup(info = devInfoDtc)
        conn.events.onNotification(statusChar, bytes(resting))
        link.requestDtc(1)
        conn.events.onWrite(control, 0) // start accepted
        link.send(ControlCommand.RequestSnapshot)
        assertEquals("write:0005:02", conn.ops.last().lowercase())
        scheduler.advance(100)
        conn.events.onWrite(control, AdapterWire.ERR_RATE_LIMITED)
        scheduler.advance(BleVehicleLink.DTC_START_SETTLE_MS - 100)
        assertEquals(listOf("write:0005:0401"), dtcWrites().map { it.lowercase() })
        assertTrue(lines.none { it.contains("LATE") })
    }

    // A second tap while the start of the first is on its way takes that start over: one batch start, one 0x04 (of the latest unit)
    @Test
    fun aTapWhileTheBatchStartIsOnItsWayTakesItOverWithoutASecondStart() {
        val lines = ArrayList<String>()
        link = linkWithLog(lines)
        completeSetup(info = devInfoDtc)
        collectBusy { busy ->
            conn.events.onNotification(statusChar, bytes(resting))
            link.requestDtc(0)
            assertEquals("write:0005:0101", conn.ops.last().lowercase())
            link.requestDtc(2)
            link.requestDtc(1)
            conn.events.onWrite(control, 0)
            scheduler.advance(BleVehicleLink.DTC_START_SETTLE_MS)
            assertEquals(listOf("write:0005:0401"), dtcWrites().map { it.lowercase() })
            assertEquals(1, batchStarts())
            assertTrue(lines.any { it.contains("unit 1 takes over the batch start of unit 2") })
            conn.events.onWrite(control, 0)
            answer(1)
            assertEquals(1, link.dtc.value!!.ecu)
            assertTrue(busy.isEmpty())
        }
    }

    // A ticker batch request already in flight when the tap comes is the start: our queued start goes, the 0x04 follows its ack
    @Test
    fun aTickerBatchRequestInFlightServesAsTheStart() {
        val lines = ArrayList<String>()
        link = linkWithLog(lines)
        completeSetup(info = devInfoDtc)
        conn.events.onNotification(statusChar, bytes(resting))
        link.send(ControlCommand.SetPollProfile(PollProfile.DASHBOARD))
        assertEquals("write:0005:0101", conn.ops.last().lowercase())
        link.requestDtc(2)
        conn.events.onWrite(control, 0) // the ticker's request is accepted
        scheduler.advance(BleVehicleLink.DTC_START_SETTLE_MS)
        assertEquals(listOf("write:0005:0402"), dtcWrites().map { it.lowercase() })
        assertEquals("no second batch request within 1 s", 1, batchStarts())
        assertTrue(lines.any { it.contains("serves as the start for unit 2") })
    }

    // The start of a tap inside the 5 s spacing is scheduled so that its 0x04 is allowed on arrival; a ticker request shortly before it is absorbed, an earlier one that is
    // refused 0x83 does not touch the fault code request; the 0x04 is never LATE and nothing is retried
    @Test
    fun aTickerRequestBeforeTheScheduledStartIsAbsorbedAndItsRefusalDoesNotDisturbTheRequest() {
        val lines = ArrayList<String>()
        link = linkWithLog(lines)
        completeSetup(info = devInfoDtc)
        collectBusy { busy ->
            conn.events.onNotification(statusChar, bytes(resting))
            link.requestDtc(0)
            conn.events.onWrite(control, 0)
            scheduler.advance(BleVehicleLink.DTC_START_SETTLE_MS)
            assertEquals(1, dtcWrites().size)
            conn.events.onWrite(control, 0) // 0x04 of unit 0 acknowledged at t0
            val t0 = scheduler.clock.nowMs()
            answer(0)
            scheduler.advance(1_000)
            link.requestDtc(1) // inside the 5 s spacing: the start waits
            assertEquals(1, batchStarts())
            scheduler.advance(700)
            link.send(ControlCommand.SetPollProfile(PollProfile.DASHBOARD)) // the ticker, start still far away: it goes out
            assertEquals(2, batchStarts())
            conn.events.onWrite(control, AdapterWire.ERR_RATE_LIMITED) // and is refused
            assertTrue("the fault code request is not retried for a ticker refusal", lines.none { it.contains("retry") })
            scheduler.advance(1_800)
            link.send(ControlCommand.SetPollProfile(PollProfile.DASHBOARD)) // the ticker again, shortly before the start: absorbed
            assertEquals(2, batchStarts())
            assertTrue(lines.any { it.contains("absorbed into the start for unit 1") })
            var t = 0L
            while (dtcWrites().size < 2 && t < 10_000) {
                if (conn.ops.last().lowercase() == "write:0005:0101" && batchStarts() == 3) { conn.events.onWrite(control, 0); }
                scheduler.advance(50); t += 50
            }
            assertEquals(listOf("write:0005:0400", "write:0005:0401"), dtcWrites().map { it.lowercase() })
            assertEquals(3, batchStarts())
            assertTrue("the adapter's 5 s are kept (counted from the ack of the first)", scheduler.clock.nowMs() - t0 >= 5_000)
            assertTrue(lines.none { it.contains("LATE") })
            assertTrue(busy.isEmpty())
        }
    }
}
