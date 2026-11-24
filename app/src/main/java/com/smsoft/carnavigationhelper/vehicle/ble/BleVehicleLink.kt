package com.smsoft.carnavigationhelper.vehicle.ble

import com.smsoft.carnavigationhelper.vehicle.AdapterChoice
import com.smsoft.carnavigationhelper.vehicle.CellBlockState
import com.smsoft.carnavigationhelper.vehicle.Compat
import com.smsoft.carnavigationhelper.vehicle.ControlCommand
import com.smsoft.carnavigationhelper.vehicle.FrameParseResult
import com.smsoft.carnavigationhelper.vehicle.LinkIssue
import com.smsoft.carnavigationhelper.vehicle.LinkProblem
import com.smsoft.carnavigationhelper.vehicle.LinkState
import com.smsoft.carnavigationhelper.vehicle.MockControl
import com.smsoft.carnavigationhelper.vehicle.PollProfile
import com.smsoft.carnavigationhelper.vehicle.ProtocolCompat
import com.smsoft.carnavigationhelper.vehicle.RejectReason
import com.smsoft.carnavigationhelper.vehicle.VehicleClock
import com.smsoft.carnavigationhelper.vehicle.VehicleDataStore
import com.smsoft.carnavigationhelper.vehicle.VehicleLink
import com.smsoft.carnavigationhelper.vehicle.VehicleProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

// The real adapter over BLE (design sections 1, 3, 6). All Android parts sit behind GattTransport / BleEnvironment /
// Scheduler, so the logic here (connect sequence, one GATT operation at a time, reassembly, reconnect backoff, error
// handling, teardown) runs against fakes in the unit tests.
//
// Sequence after connect(): connect -> MTU 247 -> discover services -> read Device Info -> version check ->
// enable notifications (Status, Vehicle Data, Cell Block when the capability bit is set) -> read Status ->
// SET_POLL_PROFILE(DASHBOARD) -> CONNECTED. Bonding is done beforehand by the pairing flow (PairingController): the
// link only connects to an address the phone has bonded. Every characteristic needs an encrypted MITM link, so an
// authentication failure at any step means the bond is gone on the adapter side (button reset): no retry, the user
// must pair again.
//
// Decisions where the spec is silent:
// - connects directly by the stored address (connectGatt) with a 20 s attempt timeout and backoff (1 s .. 60 s), no
//   scan first: a scan is only used to find the device when pairing;
// - Bluetooth off is retried with the same backoff (the user may switch it on), a missing permission or pairing is
//   not (the screen asks, then calls connect() again);
// - a Device Info with a newer min_app_proto_minor keeps the link up but read-only: Status only, no Vehicle Data
//   (design section 6: "update the app" and stays read-only on Status).
class BleVehicleLink(
    private val transport: GattTransport,
    private val env: BleEnvironment,
    private val scheduler: Scheduler,
    private val clock: VehicleClock,
    private val targetAddress: () -> String?,
    private val policy: ReconnectPolicy = ReconnectPolicy(),
    private val connectTimeoutMs: Long = 20_000,
    private val opTimeoutMs: Long = 10_000,
    private val cellTimeoutMs: Long = 20_000,
) : VehicleLink, GattEvents {

    private sealed interface Op {
        data class Read(val uuid: UUID) : Op
        data class Notify(val uuid: UUID) : Op
        data class Write(val uuid: UUID, val data: ByteArray) : Op
    }

    private enum class Phase { IDLE, CONNECTING, MTU, DISCOVER, SETUP, READY }

    val store = VehicleDataStore(clock)

    private val _state = MutableStateFlow(LinkState.DISCONNECTED)
    private val _issue = MutableStateFlow<LinkIssue?>(null)

    override val source: StateFlow<AdapterChoice> = MutableStateFlow(AdapterChoice.REAL).asStateFlow()
    override val dataIsMock = store.mockSeen
    override val connectionState: StateFlow<LinkState> = _state.asStateFlow()
    override val issue: StateFlow<LinkIssue?> = _issue.asStateFlow()
    override val status = store.status
    override val deviceInfo = store.deviceInfo
    override val signals = store.signals
    override val cellBlock = store.cellBlock
    override val mock: MockControl? = null

    private var wanted = false
    private var conn: GattConnection? = null
    private var phase = Phase.IDLE
    private var readOnly = false
    private var mtu = 23
    private var connectedAtMs = -1L
    private val queue = ArrayDeque<Op>()
    private var inflight: Op? = null
    private var connectTimer: Cancelable? = null
    private var opTimer: Cancelable? = null
    private var retryTimer: Cancelable? = null
    private var cellTimer: Cancelable? = null
    private var profileTimer: Cancelable? = null
    private var profileRetries = 0

    val negotiatedMtu: Int get() = mtu

    // ---- VehicleLink: callable from any thread, the work is moved onto the logic thread ----

    override fun connect() = scheduler.post {
        wanted = true
        if (_state.value == LinkState.DISCONNECTED || _state.value == LinkState.FAILED) {
            policy.reset()
            attempt()
        }
    }

    override fun disconnect() = scheduler.post {
        wanted = false
        retryTimer?.cancel()
        retryTimer = null
        val wasUp = conn != null || _state.value == LinkState.CONNECTED
        teardown()
        if (wasUp) store.markLinkLost()
        _state.value = LinkState.DISCONNECTED
        _issue.value = null
        policy.reset()
    }

    override fun requestCellBlock() = scheduler.post {
        if (_state.value != LinkState.CONNECTED || readOnly) return@post
        if (store.deviceInfo.value?.hasCellBlock != true) {
            _issue.value = LinkIssue(LinkProblem.CELL_BLOCK_UNSUPPORTED)
            return@post
        }
        if (store.cellBlock.value is CellBlockState.Loading) return@post
        store.beginCellRequest()
        cellTimer?.cancel()
        cellTimer = scheduler.postDelayed(cellTimeoutMs) {
            cellTimer = null
            if (store.cellBlock.value is CellBlockState.Loading) {
                store.failCellRequest()
                _issue.value = LinkIssue(LinkProblem.CELL_BLOCK_TIMEOUT)
            }
        }
        enqueue(Op.Write(UUID_CONTROL, ControlCommand.RequestCellBlock.toBytes()))
    }

    override fun send(command: ControlCommand) = scheduler.post {
        if (_state.value != LinkState.CONNECTED || readOnly) return@post
        enqueue(Op.Write(UUID_CONTROL, command.toBytes()))
    }

    // ---- connection management (logic thread) ----

    private fun attempt() {
        retryTimer = null
        if (!wanted) return
        val address = targetAddress()
        when {
            !env.hasPermissions() -> return failHard(LinkProblem.PERMISSION_MISSING)
            address == null -> return failHard(LinkProblem.NOT_PAIRED)
            !env.bluetoothEnabled() -> return scheduleRetry(LinkIssue(LinkProblem.BLUETOOTH_OFF), 0)
            !env.isBonded(address) -> return failHard(LinkProblem.NOT_PAIRED)
        }
        _state.value = LinkState.CONNECTING
        _issue.value = null
        readOnly = false
        phase = Phase.CONNECTING
        val c = transport.open(address!!, this)
        if (c == null) {
            phase = Phase.IDLE
            return scheduleRetry(LinkIssue(LinkProblem.GATT_ERROR), 0)
        }
        conn = c
        connectTimer = scheduler.postDelayed(connectTimeoutMs) {
            connectTimer = null
            fail(LinkProblem.CONNECT_TIMEOUT, 0)
        }
    }

    // Closes everything of the current connection. Safe when nothing is open
    private fun teardown() {
        connectTimer?.cancel()
        connectTimer = null
        opTimer?.cancel()
        opTimer = null
        cellTimer?.cancel()
        cellTimer = null
        profileTimer?.cancel()
        profileTimer = null
        profileRetries = 0
        queue.clear()
        inflight = null
        val c = conn
        conn = null
        phase = Phase.IDLE
        connectedAtMs = -1
        if (c != null) {
            c.disconnect()
            c.close()
        }
    }

    // A problem that needs the user: no automatic retry
    private fun failHard(problem: LinkProblem) {
        teardown()
        store.markLinkLost()
        _state.value = LinkState.FAILED
        _issue.value = LinkIssue(problem)
    }

    // A failed or lost link: tear down and try again after the backoff
    private fun fail(problem: LinkProblem, code: Int) {
        val connectedFor = if (connectedAtMs >= 0) clock.nowMs() - connectedAtMs else 0L
        teardown()
        store.markLinkLost()
        if (!wanted) {
            _state.value = LinkState.DISCONNECTED
            return
        }
        scheduleRetry(LinkIssue(problem, code), connectedFor)
    }

    private fun scheduleRetry(issue: LinkIssue, connectedForMs: Long) {
        _state.value = LinkState.WAITING_RETRY
        _issue.value = issue
        retryTimer?.cancel()
        retryTimer = scheduler.postDelayed(policy.nextDelayMs(connectedForMs)) { attempt() }
    }

    // A GATT status that is an authentication failure means the bond is gone: stop, the user pairs again
    private fun onGattError(status: Int) {
        if (GattStatus.isAuthFailure(status)) failHard(LinkProblem.AUTH_FAILED) else fail(LinkProblem.GATT_ERROR, status)
    }

    // ---- GattEvents (logic thread) ----

    override fun onConnectionChange(connected: Boolean, status: Int) {
        if (conn == null) return
        if (!connected) {
            // A lost link of an established connection keeps no issue text, a failed attempt keeps the status code
            val wasUp = phase == Phase.READY
            if (GattStatus.isAuthFailure(status)) return failHard(LinkProblem.AUTH_FAILED)
            fail(LinkProblem.GATT_ERROR, if (wasUp) 0 else status)
            if (wasUp && _state.value == LinkState.WAITING_RETRY) _issue.value = null
            return
        }
        if (status != GattStatus.SUCCESS) return onGattError(status)
        connectTimer?.cancel()
        connectTimer = null
        phase = Phase.MTU
        armOpTimer()
        if (conn?.requestMtu(VehicleProtocol.REQUESTED_MTU) != true) fail(LinkProblem.GATT_ERROR, 0)
    }

    override fun onMtu(mtu: Int, status: Int) {
        if (phase != Phase.MTU) return
        if (status != GattStatus.SUCCESS) return onGattError(status)
        if (mtu < VehicleProtocol.MIN_MTU) return fail(LinkProblem.MTU_TOO_SMALL, mtu)
        this.mtu = mtu
        phase = Phase.DISCOVER
        armOpTimer()
        if (conn?.discoverServices() != true) fail(LinkProblem.GATT_ERROR, 0)
    }

    override fun onServicesDiscovered(ok: Boolean, complete: Boolean) {
        if (phase != Phase.DISCOVER) return
        if (!ok) return fail(LinkProblem.GATT_ERROR, 0)
        if (!complete) return fail(LinkProblem.SERVICE_MISSING, 0)
        opTimer?.cancel()
        phase = Phase.SETUP
        enqueue(Op.Read(UUID_DEVICE_INFO))
    }

    override fun onRead(uuid: UUID, data: ByteArray, status: Int) {
        val op = inflight
        if (op !is Op.Read || op.uuid != uuid) return
        if (status != GattStatus.SUCCESS) return onGattError(status)
        when (uuid) {
            UUID_DEVICE_INFO -> {
                val info = store.onDeviceInfo(data) ?: return fail(LinkProblem.GATT_ERROR, 0)
                when (ProtocolCompat.check(info)) {
                    Compat.MAJOR_MISMATCH -> return failHard(LinkProblem.PROTOCOL_MISMATCH)
                    Compat.APP_UPDATE_REQUIRED -> {
                        readOnly = true
                        _issue.value = LinkIssue(LinkProblem.APP_UPDATE_REQUIRED)
                        queue.add(Op.Notify(UUID_STATUS))
                    }
                    Compat.OK -> {
                        queue.add(Op.Notify(UUID_STATUS))
                        queue.add(Op.Notify(UUID_VEHICLE_DATA))
                        if (info.hasCellBlock) queue.add(Op.Notify(UUID_CELL_BLOCK))
                    }
                }
                queue.add(Op.Read(UUID_STATUS))
                if (!readOnly) {
                    queue.add(Op.Write(UUID_CONTROL, ControlCommand.SetPollProfile(PollProfile.DASHBOARD).toBytes()))
                }
            }
            UUID_STATUS -> store.onStatus(data)
        }
        completeOp()
    }

    override fun onNotifyEnabled(uuid: UUID, status: Int) {
        val op = inflight
        if (op !is Op.Notify || op.uuid != uuid) return
        if (status != GattStatus.SUCCESS) return onGattError(status)
        completeOp()
    }

    override fun onWrite(uuid: UUID, status: Int) {
        val op = inflight
        if (op !is Op.Write || op.uuid != uuid) return
        if (status != GattStatus.SUCCESS) {
            if (GattStatus.isAuthFailure(status)) return onGattError(status)
            // The adapter refused a command (ATT 0x80..0x84): shown, the link stays up
            if (op.data.firstOrNull()?.toInt() == 0x03) {
                cellTimer?.cancel()
                cellTimer = null
                store.failCellRequest()
            }
            _issue.value = LinkIssue(LinkProblem.CONTROL_REJECTED, status)
        }
        completeOp()
    }

    override fun onNotification(uuid: UUID, data: ByteArray) {
        if (phase != Phase.SETUP && phase != Phase.READY) return
        when (uuid) {
            UUID_VEHICLE_DATA -> {
                if (readOnly) return
                val r = store.onVehicleData(data)
                if (r is FrameParseResult.Rejected && r.reason == RejectReason.MAJOR_MISMATCH) {
                    failHard(LinkProblem.PROTOCOL_MISMATCH)
                }
            }
            UUID_STATUS -> store.onStatus(data)
            UUID_CELL_BLOCK -> {
                store.onCellBlock(data)
                if (store.cellBlock.value is CellBlockState.Ready) {
                    cellTimer?.cancel()
                    cellTimer = null
                }
            }
        }
    }

    // ---- one GATT operation at a time ----

    private fun enqueue(op: Op) {
        queue.add(op)
        pump()
    }

    private fun pump() {
        val c = conn ?: return
        if (inflight != null) return
        val op = queue.removeFirstOrNull() ?: return afterQueueEmpty()
        inflight = op
        armOpTimer()
        val started = when (op) {
            is Op.Read -> c.read(op.uuid)
            is Op.Notify -> c.enableNotifications(op.uuid)
            is Op.Write -> c.write(op.uuid, op.data)
        }
        if (!started) fail(LinkProblem.GATT_ERROR, 0)
    }

    private fun completeOp() {
        inflight = null
        opTimer?.cancel()
        opTimer = null
        pump()
    }

    private fun afterQueueEmpty() {
        opTimer?.cancel()
        opTimer = null
        if (phase == Phase.SETUP) {
            phase = Phase.READY
            connectedAtMs = clock.nowMs()
            _state.value = LinkState.CONNECTED
            if (!readOnly) armProfileCheck()
        }
    }

    // The adapter refuses SET_POLL_PROFILE without an error while an OTA session runs or a new firmware is on trial
    // (it confirms itself within 1 to 3 minutes after an update): the Status then keeps reporting profile OFF and the
    // live data would stay off for the whole connection. Asked again every PROFILE_RETRY_MS while Status says OFF, at
    // most PROFILE_RETRIES times per connection (enough for the self-test, no endless log on an adapter that refuses
    // polling for good, e.g. a real-CAN build without a poller)
    private fun armProfileCheck() {
        profileTimer?.cancel()
        profileTimer = scheduler.postDelayed(PROFILE_RETRY_MS) {
            profileTimer = null
            if (phase != Phase.READY || readOnly || conn == null) return@postDelayed
            if (store.status.value?.pollProfileRaw != PollProfile.OFF.value) return@postDelayed
            if (profileRetries >= PROFILE_RETRIES) return@postDelayed
            profileRetries++
            enqueue(Op.Write(UUID_CONTROL, ControlCommand.SetPollProfile(PollProfile.DASHBOARD).toBytes()))
            armProfileCheck()
        }
    }

    private fun armOpTimer() {
        opTimer?.cancel()
        opTimer = scheduler.postDelayed(opTimeoutMs) {
            opTimer = null
            fail(LinkProblem.GATT_ERROR, 0)
        }
    }

    companion object {
        const val PROFILE_RETRY_MS = 15_000L
        const val PROFILE_RETRIES = 16 // 4 min: the v3 self-test takes up to 3 min
        val UUID_DEVICE_INFO: UUID = UUID.fromString(VehicleProtocol.DEVICE_INFO_UUID)
        val UUID_STATUS: UUID = UUID.fromString(VehicleProtocol.STATUS_UUID)
        val UUID_VEHICLE_DATA: UUID = UUID.fromString(VehicleProtocol.VEHICLE_DATA_UUID)
        val UUID_CONTROL: UUID = UUID.fromString(VehicleProtocol.CONTROL_UUID)
        val UUID_CELL_BLOCK: UUID = UUID.fromString(VehicleProtocol.CELL_BLOCK_UUID)
        val UUID_SERVICE: UUID = UUID.fromString(VehicleProtocol.SERVICE_UUID)
    }
}
