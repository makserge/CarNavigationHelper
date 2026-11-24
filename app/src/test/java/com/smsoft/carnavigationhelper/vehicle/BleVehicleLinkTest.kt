package com.smsoft.carnavigationhelper.vehicle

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
import org.junit.Assert.assertTrue
import org.junit.Test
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

    private fun newLink(policy: ReconnectPolicy = ReconnectPolicy()) =
        BleVehicleLink(transport, env, scheduler, scheduler.clock, { address }, policy)

    private val link = newLink()
    private val conn: FakeConn get() = transport.opened.last().second

    private val devInfo = "01 00 00  00 01 00  01 00  01 02 03 04 05 06  01  00  0F 00 00 00"
    private val devInfoNoCells = "01 00 00  00 01 00  01 00  01 02 03 04 05 06  01  00  0E 00 00 00"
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
        }
        assertEquals("read:0003", conn.ops.last())
        assertEquals(LinkState.CONNECTING, link.connectionState.value)
        conn.events.onRead(statusChar, bytes(statusBytes), 0)
        assertEquals("write:0005:0101", conn.ops.last()) // SET_POLL_PROFILE(DASHBOARD)
        conn.events.onWrite(control, 0)
    }

    // ---- connect sequence ----

    @Test
    fun fullSetupSequenceEndsConnectedWithDecodedData() {
        completeSetup()
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
        assertEquals("AA:BB:CC:DD:EE:01", transport.opened.single().first)
        assertEquals(8, conn.ops.size)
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
    fun mockFlagFromTheAdapterShowsAsMockData() {
        completeSetup("01 00 00  00 01 00  01 00  01 02 03 04 05 06  01  01  0F 00 00 00")
        assertTrue(link.dataIsMock.value)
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
        // and the next command goes out
        link.send(ControlCommand.RequestSnapshot)
        assertEquals("write:0005:02", conn.ops.last())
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
        // min_app_proto_minor = 1 > the app's 0
        conn.events.onRead(infoChar, bytes("01 01 01  00 02 00  01 00  01 02 03 04 05 06  01  00  0F 00 00 00"), 0)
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

    // ---- poll profile after an adapter update (L7) ----

    private val statusProfileOff = "03 03 03 21 78 37 10 0E 00 00 00 00 00 20 00 00"

    private fun completeSetupWithStatus(status: String) {
        connectUntilDeviceInfoRead()
        conn.events.onRead(infoChar, bytes(devInfo), 0)
        conn.events.onNotifyEnabled(statusChar, 0)
        conn.events.onNotifyEnabled(vehicleData, 0)
        conn.events.onNotifyEnabled(cellChar, 0)
        conn.events.onRead(statusChar, bytes(status), 0)
        assertEquals("write:0005:0101", conn.ops.last())
        conn.events.onWrite(control, 0)
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
    }

    private fun profileWrites() = conn.ops.count { it == "write:0005:0101" }

    @Test
    fun pollProfileIsAskedAgainWhileTheAdapterReportsItOff() {
        // a new firmware on trial refuses SET_POLL_PROFILE without an error: Status keeps profile OFF
        completeSetupWithStatus(statusProfileOff)
        assertEquals(1, profileWrites())
        scheduler.advance(BleVehicleLink.PROFILE_RETRY_MS)
        assertEquals(2, profileWrites())
        conn.events.onWrite(control, 0)
        scheduler.advance(BleVehicleLink.PROFILE_RETRY_MS)
        assertEquals(3, profileWrites())
        conn.events.onWrite(control, 0)
        // the image has confirmed itself, polling runs: no more requests
        conn.events.onNotification(statusChar, bytes(statusBytes))
        scheduler.advance(10 * BleVehicleLink.PROFILE_RETRY_MS)
        assertEquals(3, profileWrites())
    }

    @Test
    fun pollProfileRetriesAreLimitedPerConnection() {
        completeSetupWithStatus(statusProfileOff)
        repeat(BleVehicleLink.PROFILE_RETRIES + 5) {
            scheduler.advance(BleVehicleLink.PROFILE_RETRY_MS)
            conn.events.onWrite(control, 0)
        }
        assertEquals(1 + BleVehicleLink.PROFILE_RETRIES, profileWrites())
        assertEquals(LinkState.CONNECTED, link.connectionState.value)
    }

    @Test
    fun noPollProfileRetryWhenItRuns() {
        completeSetup()
        scheduler.advance(10 * BleVehicleLink.PROFILE_RETRY_MS)
        assertEquals(1, profileWrites())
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
}
