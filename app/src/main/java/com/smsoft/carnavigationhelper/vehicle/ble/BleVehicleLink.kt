package com.smsoft.carnavigationhelper.vehicle.ble

import com.smsoft.carnavigationhelper.vehicle.AdapterChoice
import com.smsoft.carnavigationhelper.vehicle.AdapterState
import com.smsoft.carnavigationhelper.vehicle.CellBlockState
import com.smsoft.carnavigationhelper.vehicle.Compat
import com.smsoft.carnavigationhelper.vehicle.ControlCommand
import com.smsoft.carnavigationhelper.vehicle.DtcCodec
import com.smsoft.carnavigationhelper.vehicle.DtcResult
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
    /** Period of the lease keep-alive (REQUEST_SNAPSHOT) while a fault code / cell read is outstanding; injectable for the tests. */
    private val keepAliveMs: Long = KEEP_ALIVE_MS,
    private val statusFreshMs: Long = DTC_STATUS_FRESH_MS,
    /** One line per failed attempt (with the GATT status and the next delay) for the diagnostics log. */
    private val diag: (String) -> Unit = {},
    // UART when the transport is the wired one (UartGattTransport)
    choice: AdapterChoice = AdapterChoice.REAL,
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

    override val source: StateFlow<AdapterChoice> = MutableStateFlow(choice).asStateFlow()
    override val dataIsMock = store.mockSeen
    override val connectionState: StateFlow<LinkState> = _state.asStateFlow()
    override val issue: StateFlow<LinkIssue?> = _issue.asStateFlow()
    override val status = store.status
    override val deviceInfo = store.deviceInfo
    override val signals = store.signals
    override val cellBlock = store.cellBlock
    override val mock: MockControl? = null

    private val _dtc = MutableStateFlow<DtcResult?>(null)
    private var dtcSeq = 0L
    override val dtc: StateFlow<DtcResult?> = _dtc.asStateFlow()

    private val _controlResults = kotlinx.coroutines.flow.MutableSharedFlow<com.smsoft.carnavigationhelper.vehicle.ControlResult>(extraBufferCapacity = 16)
    override val controlResults: kotlinx.coroutines.flow.SharedFlow<com.smsoft.carnavigationhelper.vehicle.ControlResult> = _controlResults

    private val _dtcBusy = kotlinx.coroutines.flow.MutableSharedFlow<Int>(extraBufferCapacity = 4)
    override val dtcBusy: kotlinx.coroutines.flow.SharedFlow<Int> = _dtcBusy

    // Fault code read bookkeeping: a 0x04 was started on the adapter and not answered / stopped yet; the ECU the user wants now and how often
    // its request was refused as busy (0x84) and retried
    private var dtcJobMayRun = false
    private var dtcWanted: Int? = null
    private var dtcRetries = 0
    private var dtcSentAtMs: Long? = null
    private var dtcRetryTimer: Cancelable? = null
    // 10v: fault code reads are serialised. A request for another unit while a read of ours still runs on the adapter is HELD (the adapter refuses a request
    // that would supersede a running read: 0x83 / 0x84, car test 10t G1/G2) and written when that read ends (answer, marker, refusal) or after DTC_JOB_MAX_MS
    private var dtcHeld = false
    private var dtcHeldTimer: Cancelable? = null
    // When the wanted request was made (the 0x83 retries stop DTC_SPACING_RETRY_WINDOW_MS later) and when its first 0x84 came (those stop DTC_STATE_RETRY_WINDOW_MS later)
    private var dtcAskedAtMs = 0L
    private var dtcStateRefusedSinceMs: Long? = null
    // 10t (WIRE.md 0u.2): a 0x04 is only accepted while a batch runs. For a request against a resting adapter (state 1) the link first starts a batch ([0x01, p], p = the profile
    // of the last batch request, DASHBOARD before any), writes the 0x04 DTC_START_SETTLE_MS after the start was ACKED (17d; or at once on a polling Status after the start).
    // [dtcAwaitEcu] = the unit this start is for; never a 0x04 alone against a resting adapter
    private var dtcAwaitEcu: Int? = null
    private var dtcStartTimer: Cancelable? = null
    private var dtcAwaitTimer: Cancelable? = null
    // 17d: when the delayed batch start of [dtcAwaitEcu] is due (a batch request of the ticker that would come shortly before it is absorbed into it)
    private var dtcStartDueMs = 0L
    private var lastBatchProfile = PollProfile.DASHBOARD
    // The Status is not necessarily refreshed between batches: "polling" counts as proof of a running batch only while it was SEEN polling less than DTC_STATUS_FRESH_MS ago
    private var pollingSeenAtMs: Long? = null
    private var dtcAwaitSent = false
    // 10v / 16f: when the 0x04 was decided (queued) and when the batch start of this request was written; the difference to the actual 0x04 write is logged (queue delay).
    // The adapter accepts the 0x04 only until about 3.7 s after the batch start (WIRE.md 0s.3), so the 0x04 goes to the FRONT of the queue (enqueuePriority)
    private var dtcDecidedAtMs = 0L
    private var dtcStartWrittenAtMs: Long? = null
    // 10v: a refused keep-alive (0x02 / 0x83) is asked again after SNAPSHOT_RETRY_DELAY_MS, this many times in a row at most
    // 10w: a refused cell request start (0x03: 0x83 spacing / 0x84 wrong moment) is asked again like a fault code request; Loading stays meanwhile
    private var cellAskedAtMs = 0L
    private var cellStateRefusedSinceMs: Long? = null
    private var cellRetryTimer: Cancelable? = null
    @Volatile private var cellBusy = 0
    override val cellBusyCount: Int get() = cellBusy
    override val readActive: Boolean get() = dtcWanted != null || dtcJobMayRun || store.cellBlock.value is CellBlockState.Loading
    private var snapshotRetries = 0
    private var snapshotRetryTimer: Cancelable? = null

    // Silence (2026-12-14): while false no CAN-causing write is queued or written; OFF and STOP_JOB always are
    private var canAllowed = true
    // A disconnect that waits (at most DISCONNECT_WAIT_MS) until the OFF / STOP_JOB of the silence have been written
    private var disconnecting = false
    private var disconnectTimer: Cancelable? = null
    // The OFF of a silence was refused: asked once more (never a loop), reset by the next silence
    private var offRetried = false
    // A CAN-causing write went out after the last silence: a late OFF retry must not cut that newer request
    private var askedSinceSilence = false
    private var offRetryTimer: Cancelable? = null
    // Lease keep-alive of the adapter (5 s): while a fault code / cell read is outstanding and the app is in focus a REQUEST_SNAPSHOT goes out every KEEP_ALIVE_MS
    private var keepAliveTimer: Cancelable? = null

    private var wanted = false
    private var conn: GattConnection? = null
    private var phase = Phase.IDLE
    private var readOnly = false
    private var mtu = 23
    private var connectedAtMs = -1L
    private val queue = ArrayDeque<Op>()
    private val limiter = ControlRateLimiter()
    private val refusals = ControlRefusals()
    private var inflight: Op? = null
    private var connectTimer: Cancelable? = null
    private var opTimer: Cancelable? = null
    private var retryTimer: Cancelable? = null
    private var cellTimer: Cancelable? = null
    // Per connection attempt series: early 0x05 drops (the adapter's 1 s encryption guard), 0x3E drops (no answer), one GATT refresh
    private var earlyAuthDrops = 0
    private var noAnswerDrops = 0
    private var refreshed = false

    val negotiatedMtu: Int get() = mtu

    // ---- VehicleLink: callable from any thread, the work is moved onto the logic thread ----

    override fun connect() = scheduler.post {
        wanted = true
        if (_state.value == LinkState.DISCONNECTED || _state.value == LinkState.FAILED) {
            policy.reset()
            earlyAuthDrops = 0
            noAnswerDrops = 0
            attempt()
        }
    }

    override fun disconnect() = scheduler.post {
        wanted = false
        retryTimer?.cancel()
        retryTimer = null
        // An up link first writes its OFF (teardown would drop it from the queue) and goes down when it is written or after DISCONNECT_WAIT_MS
        if (conn != null && _state.value == LinkState.CONNECTED && !readOnly && !disconnecting) {
            silenceNow()
            if (inflight != null || queue.isNotEmpty()) {
                disconnecting = true
                disconnectTimer?.cancel()
                disconnectTimer = scheduler.postDelayed(DISCONNECT_WAIT_MS) { disconnectTimer = null; finishDisconnect() }
                return@post
            }
        }
        finishDisconnect()
    }

    private fun finishDisconnect() {
        val wasUp = conn != null || _state.value == LinkState.CONNECTED
        teardown()
        if (wasUp) store.markLinkLost()
        _state.value = LinkState.DISCONNECTED
        _issue.value = null
        policy.reset()
    }

    override fun setCanAllowed(allowed: Boolean) = scheduler.post {
        if (canAllowed == allowed) return@post
        canAllowed = allowed
        // Nothing that asks the car stays queued or timed (the OFF / STOP_JOB come from silence())
        if (!allowed) purgeCanWork()
    }

    // Everything of the app that would make the adapter ask the car again: queued requests, fault code retries, cell timer, keep-alive
    private fun purgeCanWork() {
        queue.removeAll { q -> opcodeOf(q)?.let { it in 0x01..0x04 || it == 0x22 } == true }
        cancelDtcRetry()
        dtcWanted = null
        cellTimer?.cancel()
        cellTimer = null
        keepAliveTimer?.cancel()
        keepAliveTimer = null
        snapshotRetryTimer?.cancel()
        snapshotRetryTimer = null
        cellRetryTimer?.cancel()
        cellRetryTimer = null
        if (store.cellBlock.value is CellBlockState.Loading) store.abortCellRequest()
    }

    override fun silence() = scheduler.post { silenceNow() }

    // Purges, then OFF and STOP_JOB at the head of the queue (OFF first), no spacing. Safe when down (nothing is written)
    private fun silenceNow() {
        purgeCanWork()
        offRetryTimer?.cancel()
        offRetryTimer = null
        offRetried = false
        askedSinceSilence = false
        if (_state.value != LinkState.CONNECTED || readOnly || conn == null) return
        dtcJobMayRun = false
        queue.addFirst(Op.Write(UUID_CONTROL, ControlCommand.StopJob.toBytes()))
        queue.addFirst(Op.Write(UUID_CONTROL, OFF_BYTES))
        pump()
    }

    private fun isOffWrite(op: Op): Boolean =
        op is Op.Write && op.uuid == UUID_CONTROL && op.data.size == 2 && op.data[0].toInt() == 0x01 && op.data[1].toInt() == 0

    private fun causesCan(op: Op): Boolean {
        val code = opcodeOf(op) ?: return false
        return when (code) {
            0x01 -> !isOffWrite(op)
            0x02, 0x03, 0x04, 0x22 -> true
            else -> false
        }
    }

    // The keep-alive of the adapter lease while a read is outstanding (see keepAliveTimer)
    private fun armKeepAlive() {
        if (keepAliveTimer != null) return
        keepAliveTimer = scheduler.postDelayed(keepAliveMs) {
            keepAliveTimer = null
            if (!canAllowed || _state.value != LinkState.CONNECTED || readOnly) return@postDelayed
            if (dtcWanted == null && store.cellBlock.value !is CellBlockState.Loading) return@postDelayed
            // 17d: while a fault code batch start / its 0x04 is pending no keep-alive is queued: the start and the 0x04 renew the lease themselves, and a keep-alive
            // in flight on the slow link (up to ~1 s per write) is exactly what made the 0x04 wait (car test 17c)
            if (dtcAwaitEcu == null || store.cellBlock.value is CellBlockState.Loading) enqueue(Op.Write(UUID_CONTROL, ControlCommand.RequestSnapshot.toBytes()))
            armKeepAlive()
        }
    }

    override fun requestCellBlock() = scheduler.post {
        if (!canAllowed) return@post
        if (_state.value != LinkState.CONNECTED || readOnly) return@post
        if (store.deviceInfo.value?.hasCellBlock != true) {
            _issue.value = LinkIssue(LinkProblem.CELL_BLOCK_UNSUPPORTED)
            return@post
        }
        if (store.cellBlock.value is CellBlockState.Loading) return@post
        // The adapter answers 0x84 to a cell request outside its polling states (batch over, car asleep): not sent then
        if (!pollingNow()) {
            diagOnce("cell request not sent: adapter not polling")
            store.beginCellRequest()
            store.failCellRequest()
            return@post
        }
        clearCellTimeoutIssue()
        store.beginCellRequest()
        cellAskedAtMs = clock.nowMs()
        cellStateRefusedSinceMs = null
        cellRetryTimer?.cancel()
        cellRetryTimer = null
        cellTimer?.cancel()
        cellTimer = scheduler.postDelayed(cellTimeoutMs) {
            cellTimer = null
            if (store.cellBlock.value is CellBlockState.Loading) {
                store.failCellRequest()
                _issue.value = LinkIssue(LinkProblem.CELL_BLOCK_TIMEOUT)
            }
        }
        enqueue(Op.Write(UUID_CONTROL, ControlCommand.RequestCellBlock.toBytes()))
        armKeepAlive()
    }

    // The user stopped a check: a cell request that is queued is dropped, one that is on its way is given up without a timeout line;
    // the cells received so far stay in the store
    override fun abortCellRequest() = scheduler.post {
        cellRetryTimer?.cancel()
        cellRetryTimer = null
        cellTimer?.cancel()
        cellTimer = null
        queue.removeAll { q -> opcodeOf(q) == 0x03 }
        store.abortCellRequest()
        clearCellTimeoutIssue()
        // The adapter's own job is stopped too (its cells stay as a partial result there, the state is "stopped", not "failed")
        enqueueStop()
    }

    // Stops whatever the adapter reads for the app (cell check, fault codes): one STOP_JOB, never retried
    override fun stopAdapterJob() = scheduler.post {
        cancelDtcRetry()
        dtcWanted = null
        queue.removeAll { q -> opcodeOf(q) == 0x04 }
        enqueueStop()
    }

    private fun enqueueStop() {
        if (_state.value != LinkState.CONNECTED || readOnly) return
        dtcJobMayRun = false
        // The stop cancels a read too (the adapter's STOP_JOB stops every job): no retry of the cancelled read, whatever marker comes back for it
        cancelDtcRetry()
        dtcWanted = null
        enqueue(Op.Write(UUID_CONTROL, ControlCommand.StopJob.toBytes()))
    }

    private fun cancelDtcRetry() {
        dtcRetryTimer?.cancel()
        dtcRetryTimer = null
        dtcRetries = 0
        dtcHeld = false
        dtcHeldTimer?.cancel()
        dtcHeldTimer = null
        dtcStateRefusedSinceMs = null
        clearDtcAwait()
    }

    private fun clearDtcAwait() {
        dtcAwaitEcu = null
        dtcAwaitSent = false
        dtcStartTimer?.cancel()
        dtcStartTimer = null
        dtcAwaitTimer?.cancel()
        dtcAwaitTimer = null
    }

    // Writes the 0x04 of [ecu]. Against a resting adapter (state 1; after a 0x84 also state 2) a batch is started first and the 0x04 follows its polling Status.
    // Gate bit set: nothing is started or written. Status unknown / polling: the 0x04 goes out directly (the write decides, as before)
    private fun issueDtc(ecu: Int, afterRefusal: Boolean = false) {
        val st = status.value?.adapterState
        val fresh = st?.isPolling == true && pollingSeenAtMs?.let { clock.nowMs() - it < statusFreshMs } == true
        // Direct ONLY while a read of ours is outstanding on the adapter (it supersedes it). The cached Status is never trusted (real car 2026-12-16, twice: a batch ends silently
        // after every answered read): [0x01, p] first, which the adapter accepts while a batch runs too (WIRE.md 0y item 3: renews the lease, does not extend the batch)
        val resting = !dtcJobMayRun && st != null && st != AdapterState.BOOT && st != AdapterState.ADAPTER_SLEEP && st != AdapterState.FAULT && !fresh
        if (!resting) {
            enqueuePriority(Op.Write(UUID_CONTROL, ControlCommand.RequestDtc(ecu).toBytes()))
            return
        }
        if (gateClosed()) {
            diag("fault codes: unit $ecu not asked, lock gate closed (no batch started)")
            dtcWanted = null
            cancelDtcRetry()
            return
        }
        if (dtcAwaitEcu != null) { dtcAwaitEcu = ecu; return } // a start is already on its way: it serves the latest selection
        dtcAwaitEcu = ecu
        dtcAwaitSent = false
        // The batch is started so that its 0x04 (DTC_START_SETTLE_MS after the start's ack) is allowed by the adapter's 5 s spacing of fault code requests: the batch
        // is not spent waiting for it (car test 17c: 0x04 written 3.1 / 3.8 s after the start, LATE, one 0x84)
        val wait = maxOf(0L, limiter.delayMs(0x04, clock.nowMs()) - DTC_START_SETTLE_MS)
        dtcStartDueMs = clock.nowMs() + wait
        diag("fault codes: adapter resting, batch (profile ${lastBatchProfile.value}) started first for unit $ecu${if (wait > 0) " in $wait ms" else ""}")
        val start = {
            dtcStartTimer = null
            if (dtcAwaitEcu == null || dtcWanted != dtcAwaitEcu || !canAllowed || _state.value != LinkState.CONNECTED || readOnly || gateClosed()) {
                clearDtcAwait()
            } else {
                enqueuePriority(Op.Write(UUID_CONTROL, ControlCommand.SetPollProfile(lastBatchProfile).toBytes()))
            }
        }
        if (wait > 0) dtcStartTimer = scheduler.postDelayed(wait) { start() } else start()
    }

    // A Status after our start says a batch runs: the 0x04 the start was for goes out now (no need to wait for the settle time)
    private fun onStatusChanged() {
        val polling = status.value?.adapterState?.isPolling == true
        pollingSeenAtMs = if (polling) clock.nowMs() else null
        if (dtcAwaitEcu == null) return
        if (!polling || !dtcAwaitSent) return // only a Status after our own start counts
        sendAwaitedDtc("batch runs")
    }

    private fun sendAwaitedDtc(why: String) {
        val ecu = dtcAwaitEcu ?: return
        clearDtcAwait()
        if (dtcWanted != ecu || !canAllowed || _state.value != LinkState.CONNECTED || readOnly || gateClosed()) return
        if (queue.any { opcodeOf(it) == 0x04 }) return
        diag("fault codes: $why, unit $ecu asked")
        enqueuePriority(Op.Write(UUID_CONTROL, ControlCommand.RequestDtc(ecu).toBytes()))
    }

    // 17d (WIRE.md 0s.3 item 1: "send the batch start and the 0x04 back to back"): the start was ACCEPTED, so the adapter has it (its arrival was before this ack);
    // it takes the batch up within one 100 ms owner round and is in state 2 / 3 two ticks later. The 0x04 is written DTC_START_SETTLE_MS after the ack, without
    // reading the Status first: the 250 ms Status reads cost one or two GATT round trips of up to 1 s each on the idle link and the 0x04 then met the end of the
    // batch (17c: polling seen 0.4 .. 2.9 s after the start, once never within 2 s). A 0x84 for it (no batch after all) still gets the bounded batch-start retry
    private fun onDtcBatchStartAccepted() {
        if (dtcAwaitEcu == null || !dtcAwaitSent) return
        dtcAwaitTimer?.cancel()
        dtcAwaitTimer = scheduler.postDelayed(DTC_START_SETTLE_MS) {
            dtcAwaitTimer = null
            sendAwaitedDtc("batch start accepted ${DTC_START_SETTLE_MS} ms ago")
        }
    }

    // The adapter's lock gate bit is set: nothing is retried or released (the polling guard silences on the same bit)
    private fun gateClosed(): Boolean = store.status.value?.lockGate == true

    // The running read ended (answer, marker, refusal, timeout): a held request of another unit is written now (the limiter keeps the adapter's spacing)
    private fun onDtcJobEnded(reason: String = "read ended") {
        dtcJobMayRun = false
        if (!dtcHeld) return
        dtcHeld = false
        dtcHeldTimer?.cancel()
        dtcHeldTimer = null
        val ecu = dtcWanted ?: return
        if (!canAllowed || _state.value != LinkState.CONNECTED || readOnly || gateClosed()) {
            diag("fault codes: held request of unit $ecu dropped ($reason; silenced, gate closed or link down)")
            dtcWanted = null
            return
        }
        if (queue.any { opcodeOf(it) == 0x04 }) return
        diag("fault codes: held request of unit $ecu released ($reason, ${clock.nowMs() - dtcAskedAtMs} ms after the tap)")
        issueDtc(ecu)
    }

    private fun clearCellTimeoutIssue() {
        if (_issue.value?.problem == LinkProblem.CELL_BLOCK_TIMEOUT) _issue.value = null
    }

    // The adapter's state from its last Status; unknown counts as polling (the write then decides)
    private fun pollingNow(): Boolean = status.value?.adapterState?.isPolling ?: true

    private val onceLogged = HashSet<String>()
    private fun diagOnce(text: String) {
        if (onceLogged.add(text)) diag(text)
    }

    // One-shot DTC read of ECU 0..2; the answer arrives on [dtc]. Refused silently without the capability bit (older image)
    // 10o: the LAST selection always runs. A read of ours that is still outstanding on the adapter is SUPERSEDED by the new 0x04 (the adapter cancels it itself and has
    // no spacing for that), so nothing is stopped first and nothing waits: a STOP_JOB before the request only made the adapter drop its own batch (state 1) and a spacing
    // counted from the cancelled read made the request wait into a 0x83 / 0x84 (10n car test F2 / F3). Only after a read that ended does the 5 s spacing hold.
    override fun requestDtc(ecu: Int) = scheduler.post {
        if (!canAllowed) return@post
        if (_state.value != LinkState.CONNECTED || readOnly) return@post
        if (ecu !in 0 until VehicleProtocol.DTC_ECU_COUNT) return@post
        if (store.deviceInfo.value?.hasDtcRead != true) return@post
        // 10x (car test 10w): the old "adapter not polling" guard dropped the tap silently in state 2 (awake, between batches) and state 1 although the adapter accepts a
        // 0x04 there (it asks for its own batch / needs UDS evidence in state 1 and answers 0x84 otherwise, retried below). Only boot, adapter sleep and fault always refuse:
        // those are told to the screen at once, never silently
        status.value?.adapterState?.let { st ->
            if (st == AdapterState.BOOT || st == AdapterState.ADAPTER_SLEEP || st == AdapterState.FAULT) {
                diag("fault codes: request of unit $ecu not sent, adapter state $st")
                dtcWanted = null
                cancelDtcRetry()
                _dtcBusy.tryEmit(ecu)
                return@post
            }
        }
        if (dtcWanted == ecu) return@post // already asked (queued, on its way or being retried): the same unit is not asked twice while it waits
        // 17d: a batch start of ours is scheduled or on its way (no 0x04 written yet): the new selection takes it over. No second start (a superseded tap never
        // starts a batch of its own; two starts within 1 s were the 0x83 of car test 17c)
        val awaiting = dtcAwaitEcu
        if (awaiting != null && !dtcJobMayRun && !dtcHeld) {
            queue.removeAll { q -> opcodeOf(q) == 0x04 }
            dtcRetryTimer?.cancel()
            dtcRetryTimer = null
            dtcRetries = 0
            dtcStateRefusedSinceMs = null
            clearCellTimeoutIssue()
            dtcAwaitEcu = ecu
            dtcWanted = ecu
            dtcAskedAtMs = clock.nowMs()
            diag("fault codes: request of unit $ecu takes over the batch start of unit $awaiting")
            armKeepAlive()
            return@post
        }
        // Selecting another unit supersedes a read that is still queued (not yet written); the new request is never dropped, it waits for the
        // adapter's spacing in the queue. A read already written is cancelled by the adapter when the new request arrives, its answer is ignored by the screen
        val replaced = if (dtcHeld) dtcWanted else null
        queue.removeAll { q -> opcodeOf(q) == 0x04 }
        cancelDtcRetry()
        clearCellTimeoutIssue()
        dtcWanted = ecu
        dtcAskedAtMs = clock.nowMs()
        dtcStateRefusedSinceMs = null
        if (replaced != null) diag("fault codes: held request of unit $replaced replaced by unit $ecu (last selection wins)")
        if (dtcJobMayRun) {
            diag("fault codes: request of unit $ecu held behind the running read")
            // A read of ours is still outstanding: this one waits for its end (never written over it)
            dtcHeld = true
            dtcHeldTimer?.cancel()
            dtcHeldTimer = scheduler.postDelayed(DTC_JOB_MAX_MS) { dtcHeldTimer = null; onDtcJobEnded("running read gave no end within ${DTC_JOB_MAX_MS} ms") }
            armKeepAlive()
            return@post
        }
        diag("fault codes: request of unit $ecu queued")
        issueDtc(ecu)
        armKeepAlive()
    }

    // The adapter refused the request of [ecu] (0x84 wrong moment, 0x83 spacing) or did not start it in time: asked again after a short delay, twice at most, then the
    // screen is told. Only the LATEST selection is retried (an older one is gone, the newer request is queued or on its way)
    private fun onDtcBusy(ecu: Int, status: Int) {
        if (dtcWanted != ecu) return // an older selection: nothing to retry
        val now = clock.nowMs()
        // 0x83 (spacing / busy): asked again until DTC_SPACING_RETRY_WINDOW_MS after the request. 0x84 (resting, no UDS-awake evidence): only for DTC_STATE_RETRY_WINDOW_MS after the first one
        val giveUp = gateClosed() || if (status == AdapterWire.ERR_RATE_LIMITED) {
            now - dtcAskedAtMs >= DTC_SPACING_RETRY_WINDOW_MS
        } else {
            val since = dtcStateRefusedSinceMs ?: now.also { dtcStateRefusedSinceMs = it }
            now - since >= DTC_STATE_RETRY_WINDOW_MS || dtcRetries >= DTC_STATE_RETRIES
        }
        val why = if (status == AdapterWire.ERR_RATE_LIMITED) "0x83" else "0x84/no session"
        if (giveUp) {
            diag("fault codes: unit $ecu given up after $why, ${now - dtcAskedAtMs} ms, $dtcRetries retries${if (gateClosed()) " (lock gate)" else ""}")
            dtcWanted = null
            cancelDtcRetry()
            if (!gateClosed()) _dtcBusy.tryEmit(ecu)
            return
        }
        if (status != AdapterWire.ERR_RATE_LIMITED) diag("fault codes: unit $ecu refused 0x84 in the rest state (adapter state ${this.status.value?.adapterState}, gate byte 0): batch start, wait for state 3, then the 0x04")
        diag("fault codes: unit $ecu refused ($why), retry ${dtcRetries + 1} in ${DTC_BUSY_RETRY_DELAY_MS} ms (${now - dtcAskedAtMs} ms after the tap)")
        dtcRetries++
        dtcRetryTimer?.cancel()
        dtcRetryTimer = scheduler.postDelayed(DTC_BUSY_RETRY_DELAY_MS) {
            dtcRetryTimer = null
            if (!canAllowed || dtcWanted != ecu || _state.value != LinkState.CONNECTED || readOnly || gateClosed()) return@postDelayed
            if (queue.any { opcodeOf(it) == 0x04 }) return@postDelayed
            issueDtc(ecu, afterRefusal = true)
        }
    }

    // 10w: true = the refused cell request start is asked again later; false = given up (the caller fails the request; [cellBusy] counts a busy give-up)
    private fun onCellStartRefused(status: Int): Boolean {
        if (!canAllowed || _state.value != LinkState.CONNECTED || readOnly || gateClosed()) return false
        if (LockGateRefusal.isGate(status, store.status.value)) return false
        val now = clock.nowMs()
        val giveUp = if (status == AdapterWire.ERR_RATE_LIMITED) {
            now - cellAskedAtMs >= DTC_SPACING_RETRY_WINDOW_MS
        } else {
            val since = cellStateRefusedSinceMs ?: now.also { cellStateRefusedSinceMs = it }
            now - since >= DTC_STATE_RETRY_WINDOW_MS
        }
        if (giveUp) { cellBusy++; return false }
        cellRetryTimer?.cancel()
        cellRetryTimer = scheduler.postDelayed(DTC_BUSY_RETRY_DELAY_MS) {
            cellRetryTimer = null
            if (store.cellBlock.value !is CellBlockState.Loading) return@postDelayed
            if (!canAllowed || _state.value != LinkState.CONNECTED || readOnly || gateClosed()) {
                cellTimer?.cancel(); cellTimer = null
                store.failCellRequest()
                return@postDelayed
            }
            if (queue.any { opcodeOf(it) == 0x03 }) return@postDelayed
            enqueue(Op.Write(UUID_CONTROL, ControlCommand.RequestCellBlock.toBytes()))
        }
        return true
    }

    // 10v: a refused keep-alive (0x02, ATT 0x83) would let the adapter's 5 s lease run out and end the read / cell check: asked again soon, a few times at most.
    // Never while silenced or while the lock gate is closed, and only while a read still needs the lease.
    private fun onSnapshotRefused() {
        if (snapshotRetries >= SNAPSHOT_RETRIES) return
        if (snapshotRetryTimer != null) return
        snapshotRetries++
        snapshotRetryTimer = scheduler.postDelayed(SNAPSHOT_RETRY_DELAY_MS) {
            snapshotRetryTimer = null
            if (!canAllowed || _state.value != LinkState.CONNECTED || readOnly || gateClosed()) return@postDelayed
            if (dtcWanted == null && !dtcJobMayRun && store.cellBlock.value !is CellBlockState.Loading) return@postDelayed
            enqueue(Op.Write(UUID_CONTROL, ControlCommand.RequestSnapshot.toBytes()))
        }
    }

    // 10v: the Resume button: a link that waits for its backoff connects now (hard failures such as a missing bond stay)
    override fun reconnectNow() = scheduler.post {
        if (!wanted) return@post
        if (_state.value == LinkState.WAITING_RETRY) {
            retryTimer?.cancel()
            retryTimer = null
            policy.reset()
            earlyAuthDrops = 0
            noAnswerDrops = 0
            attempt()
        } else if (_state.value == LinkState.DISCONNECTED) {
            policy.reset()
            attempt()
        }
    }

    // The paired device releases its own bond (opcode 0x23): the adapter forgets it, drops the link and opens its pairing window for 10 minutes
    override fun releaseBond() = scheduler.post {
        if (_state.value != LinkState.CONNECTED || readOnly) return@post
        if (store.deviceInfo.value?.hasBondRelease != true) return@post
        enqueue(Op.Write(UUID_CONTROL, ControlCommand.ReleaseBond.toBytes()))
    }

    override fun send(command: ControlCommand) = scheduler.post {
        if (_state.value != LinkState.CONNECTED || readOnly) return@post
        if (!canAllowed && command.causesCan) return@post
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
        refreshed = false
        limiter.reset()
        refusals.reset()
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
        limiterTimer?.cancel()
        limiterTimer = null
        disconnectTimer?.cancel()
        disconnectTimer = null
        disconnecting = false
        offRetryTimer?.cancel()
        offRetryTimer = null
        keepAliveTimer?.cancel()
        keepAliveTimer = null
        snapshotRetryTimer?.cancel()
        snapshotRetryTimer = null
        snapshotRetries = 0
        cellRetryTimer?.cancel()
        cellRetryTimer = null
        queue.clear()
        inflight = null
        cancelDtcRetry()
        dtcWanted = null
        dtcJobMayRun = false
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
        val delay = policy.nextDelayMs(connectedForMs)
        diag("ble link failed: ${issue.problem} status=${issue.code} (0x${issue.code.toString(16)}), retry in ${delay / 1000}s")
        retryTimer = scheduler.postDelayed(delay) { attempt() }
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
            if (GattStatus.isLinkKeyLoss(status)) return failHard(LinkProblem.AUTH_FAILED)
            if (status == GattStatus.HCI_AUTH_FAILURE) {
                // The adapter drops a link that is not encrypted within a second of connecting: once before READY is a
                // timing problem (retry), twice in a row means the keys really do not match
                if (wasUp || ++earlyAuthDrops >= EARLY_AUTH_LIMIT) return failHard(LinkProblem.AUTH_FAILED)
                return fail(LinkProblem.GATT_ERROR, status)
            }
            if (!wasUp && status == GattStatus.LINK_NO_ANSWER) {
                // The link comes up and the adapter never answers: it ignores a central that is not its bond
                noAnswerDrops++
                return fail(if (noAnswerDrops >= NO_ANSWER_LIMIT) LinkProblem.ADAPTER_NO_ANSWER else LinkProblem.GATT_ERROR, status)
            }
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
        if (!complete) {
            // A stale cached table of the phone: drop it and discover again, once
            if (!refreshed) {
                refreshed = true
                armOpTimer()
                if (conn?.refreshAndDiscover() == true) return
            }
            return fail(LinkProblem.SERVICE_MISSING, 0)
        }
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
                // The adapter says it has the DTC characteristic and the cached table does not: stale, refresh once
                if (info.hasDtcRead && conn?.hasCharacteristic(UUID_DTC) == false && !refreshed) {
                    refreshed = true
                    inflight = null
                    queue.clear()
                    phase = Phase.DISCOVER
                    armOpTimer()
                    if (conn?.refreshAndDiscover() == true) return
                    return fail(LinkProblem.GATT_ERROR, 0)
                }
                when (ProtocolCompat.check(info)) {
                    Compat.MAJOR_MISMATCH -> return failHard(LinkProblem.PROTOCOL_MISMATCH)
                    Compat.APP_UPDATE_REQUIRED -> {
                        readOnly = true
                        _issue.value = LinkIssue(LinkProblem.APP_UPDATE_REQUIRED)
                        queue.add(Op.Notify(UUID_STATUS))
                    }
                    // An older adapter: no polling, no commands, only its status (the firmware update still works)
                    Compat.ADAPTER_UPDATE_REQUIRED -> {
                        readOnly = true
                        _issue.value = LinkIssue(LinkProblem.ADAPTER_UPDATE_REQUIRED)
                        queue.add(Op.Notify(UUID_STATUS))
                    }
                    Compat.OK -> {
                        queue.add(Op.Notify(UUID_STATUS))
                        queue.add(Op.Notify(UUID_VEHICLE_DATA))
                        if (info.hasCellBlock) queue.add(Op.Notify(UUID_CELL_BLOCK))
                        if (info.hasDtcRead) queue.add(Op.Notify(UUID_DTC))
                    }
                }
                queue.add(Op.Read(UUID_STATUS))
                // No poll profile is sent here any more: the adapter polls the car only when a screen or a trip asks (wantPolling)
            }
            UUID_STATUS -> { store.onStatus(data); onStatusChanged() }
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
        var startAccepted = false
        val op = inflight
        if (op !is Op.Write || op.uuid != uuid) return
        if (uuid == UUID_CONTROL) {
            _controlResults.tryEmit(
                com.smsoft.carnavigationhelper.vehicle.ControlResult(
                    op.data.firstOrNull()?.toInt()?.and(0xFF) ?: -1,
                    if (status == GattStatus.SUCCESS) 0 else status,
                ),
            )
        }
        if (status != GattStatus.SUCCESS) {
            if (GattStatus.isAuthFailure(status)) return onGattError(status)
            // The adapter refused a command (ATT 0x80..0x84): shown, the link stays up
            if (op.data.firstOrNull()?.toInt() == 0x03) {
                // 10w: a refusal of the start (0x83 / 0x84) is asked again for a while (never against the gate, a silence or a dead link); the check stays "Loading" meanwhile
                if (uuid == UUID_CONTROL && (status == AdapterWire.ERR_RATE_LIMITED || status == AdapterWire.ERR_NOT_ALLOWED_NOW) &&
                    store.cellBlock.value is CellBlockState.Loading && onCellStartRefused(status)) {
                    // retry scheduled
                } else {
                    cellRetryTimer?.cancel()
                    cellRetryTimer = null
                    cellTimer?.cancel()
                    cellTimer = null
                    // (a request the user already stopped is not turned into an error)
                    if (store.cellBlock.value is CellBlockState.Loading) store.failCellRequest()
                }
            }
            // Not retried (a refused write is gone; the next wish writes again, after the hold and a wider batch spacing)
            val code = op.data.firstOrNull()?.toInt()?.and(0xFF) ?: 0
            if (isOffWrite(op) && !offRetried) {
                // The OFF itself was refused: once more after the adapter spacing, never in a loop (the flag is reset by the next silence)
                offRetried = true
                offRetryTimer?.cancel()
                offRetryTimer = scheduler.postDelayed(OFF_RETRY_DELAY_MS) {
                    offRetryTimer = null
                    if (_state.value != LinkState.CONNECTED || readOnly || conn == null) return@postDelayed
                    if (askedSinceSilence && !disconnecting) return@postDelayed // the app asked anew since: no OFF over it
                    queue.removeAll { q -> isOffWrite(q) }
                    queue.addFirst(Op.Write(UUID_CONTROL, OFF_BYTES))
                    pump()
                }
            }
            // (17d: only OUR start; a ticker batch request refused while our start is still scheduled does not end or delay the fault code request)
            if (uuid == UUID_CONTROL && code == 0x01 && dtcAwaitEcu != null && dtcAwaitSent && op.data.getOrNull(1)?.toInt() != 0) {
                // The batch start for a fault code request was refused: the gate ends it, 0x83 / 0x84 are retried inside their windows (the start again, never the 0x04 alone)
                val ecu = dtcAwaitEcu!!
                clearDtcAwait()
                if (LockGateRefusal.isGate(status, store.status.value) || gateClosed()) {
                    dtcWanted = null
                    cancelDtcRetry()
                } else if (status == AdapterWire.ERR_NOT_ALLOWED_NOW || status == AdapterWire.ERR_RATE_LIMITED) onDtcBusy(ecu, status)
                else if (dtcWanted == ecu) { dtcWanted = null; cancelDtcRetry(); _dtcBusy.tryEmit(ecu) }
            }
            if (uuid == UUID_CONTROL && code == 0x04) {
                onDtcJobEnded("write of unit ${op.data.getOrNull(1)} refused 0x${status.toString(16)}")
                if (LockGateRefusal.isGate(status, store.status.value)) {
                    // The adapter's lock gate (firmware 0.3.0-10r): the car is locked or asleep. Never retried (every reject counts to its ten-rejects rule), no "busy" line;
                    // the polling guard silences on the Status bit
                    dtcWanted = null
                    cancelDtcRetry()
                } else if (status == AdapterWire.ERR_NOT_ALLOWED_NOW || status == AdapterWire.ERR_RATE_LIMITED) op.data.getOrNull(1)?.toInt()?.let { onDtcBusy(it and 0xFF, status) }
            }
            if (uuid == UUID_CONTROL && code == ControlRateLimiter.OP_SNAPSHOT && status == AdapterWire.ERR_RATE_LIMITED) onSnapshotRefused()
            if (uuid == UUID_CONTROL) {
                limiter.recordRefused(clock.nowMs(), code, status)
                val v = refusals.onRefused(code, status, clock.nowMs())
                v.logLine?.let(diag)
                if (v.showIssue) _issue.value = LinkIssue(LinkProblem.CONTROL_REJECTED, status)
            }
        } else if (uuid == UUID_CONTROL) {
            if (op.data.firstOrNull()?.toInt() == ControlRateLimiter.OP_SNAPSHOT) snapshotRetries = 0
            if (op.data.firstOrNull()?.toInt() == 0x01 && op.data.getOrNull(1)?.toInt() != 0) startAccepted = true
            limiter.recordAccepted(op.data.firstOrNull()?.toInt()?.and(0xFF) ?: -1, clock.nowMs(), isOffWrite(op))
            // 17d: a batch request of the ticker that was already in flight when our start was queued was accepted: it serves as the start (our queued one goes),
            // which saves the 1.1 s batch spacing our own start would have to wait for
            if (startAccepted && dtcAwaitEcu != null && !dtcAwaitSent && dtcStartTimer == null && queue.any { opcodeOf(it) == 0x01 && !isOffWrite(it) }) {
                queue.removeAll { opcodeOf(it) == 0x01 && !isOffWrite(it) }
                dtcAwaitSent = true
                dtcStartWrittenAtMs = clock.nowMs()
                diag("fault codes: the batch request just accepted serves as the start for unit $dtcAwaitEcu")
            }
            refusals.onAccepted()
            refusals.summaryIfDue(clock.nowMs())?.let(diag)
            if (_issue.value?.problem == LinkProblem.CONTROL_REJECTED) _issue.value = null
            if (startAccepted) onDtcBatchStartAccepted()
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
            UUID_STATUS -> { store.onStatus(data); onStatusChanged() }
            UUID_DTC -> DtcCodec.parse(data)?.let {
                // [ecu, 0x01, 0x00]: the read was cancelled by our STOP_JOB (no UDS negative response has NRC 0): neither an answer nor "no answer"
                if (!it.ok && it.nrc == 0) {
                    onDtcJobEnded("cancel marker of unit ${it.ecu}")
                    // The adapter also sends it when it could not start the read of the LATEST request (no polling session within its 3 s): that one is asked again.
                    // A marker for a read that this request superseded comes within a moment of the write, this one 3 s after it
                    if (it.ecu == dtcWanted && dtcSentAtMs?.let { t -> clock.nowMs() - t >= DTC_NONE_AFTER_MS } == true) onDtcBusy(it.ecu, AdapterWire.ERR_NOT_ALLOWED_NOW)
                    return
                }
                _dtc.value = it.copy(seq = ++dtcSeq)
                diag("fault codes: unit ${it.ecu} answered ${clock.nowMs() - dtcAskedAtMs} ms after the tap${if (it.ecu == dtcWanted) "" else " (older selection)"}")
                if (it.ecu == dtcWanted) {
                    dtcWanted = null
                    cancelDtcRetry()
                }
                onDtcJobEnded("answer of unit ${it.ecu}")
            }
            UUID_CELL_BLOCK -> {
                store.onCellBlock(data)
                if (store.cellBlock.value is CellBlockState.Ready) {
                    clearCellTimeoutIssue()
                    cellTimer?.cancel()
                    cellTimer = null
                }
            }
        }
    }

    // ---- one GATT operation at a time ----

    private fun opcodeOf(op: Op): Int? =
        if (op is Op.Write && op.uuid == UUID_CONTROL) op.data.firstOrNull()?.toInt()?.and(0xFF) else null

    private fun enqueue(op: Op) {
        if (!canAllowed && causesCan(op)) return // hard gate: nothing asks the car while silenced
        // Coalesce: a queued Control write that only sets a state (poll profile, web switch, mock) is replaced by the newer one;
        // an identical queued one is not queued twice. Nothing is dropped that a newer write would not replace
        val code = opcodeOf(op)
        // 17d: a batch request (the ticker's, every 2 s) shortly before our scheduled fault code batch start is absorbed into that start (its profile is used): two
        // batch requests within ~1 s were the 0x83 of car test 17c, and the refusal hold then delayed the 0x04
        if (code == 0x01 && !isOffWrite(op) && dtcAwaitEcu != null && dtcStartTimer != null && dtcStartDueMs - clock.nowMs() <= DTC_START_ABSORB_MS) {
            (op as Op.Write).data.getOrNull(1)?.toInt()?.let { v -> PollProfile.fromValue(v)?.let { lastBatchProfile = it } }
            diag("fault codes: batch request absorbed into the start for unit $dtcAwaitEcu (due in ${dtcStartDueMs - clock.nowMs()} ms)")
            return
        }
        if (code != null) {
            val setsState = code == 0x01 || code == AdapterWire.OP_SET_WEB || code == 0x10
            // 17d: a newer state write takes the place of the queued one (a fault code batch start at the front keeps its place)
            val at = if (setsState) queue.indexOfFirst { q -> opcodeOf(q) == code } else -1
            queue.removeAll { q -> opcodeOf(q) == code && (setsState || (q as Op.Write).data.contentEquals((op as Op.Write).data)) }
            if (at >= 0) {
                queue.add(minOf(at, queue.size), op)
                pump()
                return
            }
        }
        queue.add(op)
        pump()
    }

    // 16f (car test 16e: 5 of 20 taps got 0x84 because the 0x04 left 3 to 5 s after "batch runs, unit N asked", behind Status reads and keep-alives): the batch start and the 0x04
    // of a fault code request go to the FRONT of the queue; the queued low-priority operations (Status reads, 0x02 keep-alives) are dropped (the 0x04 renews the lease itself,
    // the Status read timer queues the next read). Only an operation already in flight cannot be taken back. OFF / STOP_JOB at the head stay ahead.
    private fun isLowPriority(op: Op): Boolean =
        (op is Op.Read && op.uuid == UUID_STATUS) || opcodeOf(op) == ControlRateLimiter.OP_SNAPSHOT

    private fun enqueuePriority(op: Op) {
        if (!canAllowed && causesCan(op)) return
        val code = opcodeOf(op)
        if (code != null) {
            val setsState = code == 0x01
            queue.removeAll { q -> opcodeOf(q) == code && (setsState || (q as Op.Write).data.contentEquals((op as Op.Write).data)) }
        }
        val flushed = queue.count { isLowPriority(it) }
        if (flushed > 0) queue.removeAll { isLowPriority(it) }
        var at = 0
        while (at < queue.size && (isOffWrite(queue[at]) || opcodeOf(queue[at]) == 0x05)) at++
        queue.add(at, op)
        if (code == 0x04) dtcDecidedAtMs = clock.nowMs()
        if (flushed > 0) diag("fault codes: $flushed queued status read / keep-alive operations dropped ahead of the ${if (code == 0x04) "0x04" else "batch start"}")
        pump()
    }

    private var limiterTimer: Cancelable? = null

    private fun pump() {
        val c = conn ?: return
        if (inflight != null) return
        val next = queue.firstOrNull() ?: return afterQueueEmpty()
        // The Control write rate stays under the adapter's limit (0x83): a write that is too early waits, in order
        opcodeOf(next)?.let { code ->
            val wait = limiter.delayMs(code, clock.nowMs(), isOffWrite(next))
            if (wait > 0) {
                if (limiterTimer == null) limiterTimer = scheduler.postDelayed(wait) { limiterTimer = null; pump() }
                return
            }
            limiter.recordSent(code, clock.nowMs())
            if (causesCan(next)) askedSinceSilence = true
            if (code == 0x04) {
                val now = clock.nowMs()
                dtcJobMayRun = true
                dtcSentAtMs = now
                val sinceStart = dtcStartWrittenAtMs?.let { now - it }
                dtcStartWrittenAtMs = null
                diag("fault codes: 0x04 of unit ${(next as? Op.Write)?.data?.getOrNull(1)?.toInt()?.and(0xFF)} written ${now - dtcDecidedAtMs} ms after the decision (queue delay)" +
                    (sinceStart?.let { ", $it ms after the batch start write${if (it > DTC_WINDOW_WARN_MS) " (LATE: the adapter takes it until about 3.7 s)" else ""}" } ?: ""))
            }
            // (17d: only while no delayed start is scheduled: a ticker request before it would not let the 0x04 go out in time, the 5 s spacing still runs)
            if (code == 0x01 && dtcAwaitEcu != null && dtcStartTimer == null && !isOffWrite(next)) { dtcAwaitSent = true; dtcStartWrittenAtMs = clock.nowMs() }
            if (code == 0x01 && !isOffWrite(next)) (next as? Op.Write)?.data?.getOrNull(1)?.toInt()?.let { v -> PollProfile.fromValue(v)?.let { lastBatchProfile = it } }
        }
        val op = queue.removeFirst()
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
        if (disconnecting && inflight == null && queue.isEmpty()) finishDisconnect()
    }

    private fun afterQueueEmpty() {
        opTimer?.cancel()
        opTimer = null
        if (phase == Phase.SETUP) {
            phase = Phase.READY
            earlyAuthDrops = 0
            noAnswerDrops = 0
            connectedAtMs = clock.nowMs()
            _state.value = LinkState.CONNECTED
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
        const val DISCONNECT_WAIT_MS = 2_000L
        const val OFF_RETRY_DELAY_MS = 1_100L
        const val KEEP_ALIVE_MS = 3_000L // lease is 5 s; above the limiter spacing of 0x02 (2.6 s) so the timer itself never waits
        private val OFF_BYTES = ControlCommand.SetPollProfile(PollProfile.OFF).toBytes()

        /** Early 0x05 drops in a row (before the link is ready) that count as lost keys. */
        const val EARLY_AUTH_LIMIT = 2

        /** 0x3E drops in a row before the issue says "adapter does not answer". */
        const val NO_ANSWER_LIMIT = 3

        /** A fault code request refused as busy (0x84) is asked again after this delay (the limiter's hold may add to it), this many times at most. */
        const val DTC_BUSY_RETRY_DELAY_MS = 1_000L
        const val DTC_BUSY_RETRIES = 2

        /** 10v: a held request goes out when the running read ends, at the latest after this (the adapter's batch bound is 15 s). */
        const val DTC_JOB_MAX_MS = 12_000L

        /** 10v: a refusal for the spacing / busy (0x83) is retried for this long after the request; a refusal of the wrong moment (0x84) for this long after its first one. */
        const val DTC_SPACING_RETRY_WINDOW_MS = 14_000L
        const val DTC_STATE_RETRY_WINDOW_MS = 6_000L

        /** 10v: a refused keep-alive is asked again after this delay, this many times in a row at most. */
        const val SNAPSHOT_RETRY_DELAY_MS = 1_100L
        const val SNAPSHOT_RETRIES = 3

        /** A [ecu, 1, 0] marker this long after the last 0x04 write means the adapter gave up starting that read (its wait is 3 s); a shorter one belongs to a superseded read. */
        /** 17d: the 0x04 follows the ACK of its accepted batch start after this time (adapter: owner round 100 ms + two ticks to state 3, counted from the arrival, which is before the ack). */
        const val DTC_START_SETTLE_MS = 300L
        /** 17d: a ticker batch request this close before a scheduled fault code batch start is absorbed into it. */
        const val DTC_START_ABSORB_MS = 1_500L
        /** A polling Status seen this recently proves a running batch; an older one is treated as a resting adapter. */
        const val DTC_STATUS_FRESH_MS = 0L // 0 = a cached Status is never proof (production); tests that model a running batch pass a longer time
        const val DTC_NONE_AFTER_MS = 2_500L
        /** 16f: the adapter takes a 0x04 until about 3.7 s after the batch start write (WIRE.md 0s.3); a later write is logged as LATE. */
        const val DTC_WINDOW_WARN_MS = 3_000L
        /** 16f: a 0x84 of the rest state (Status byte 14 = 0) is answered with a new batch start at most this many times per request, then given up (logged). */
        const val DTC_STATE_RETRIES = 2
        val UUID_DEVICE_INFO: UUID = UUID.fromString(VehicleProtocol.DEVICE_INFO_UUID)
        val UUID_STATUS: UUID = UUID.fromString(VehicleProtocol.STATUS_UUID)
        val UUID_VEHICLE_DATA: UUID = UUID.fromString(VehicleProtocol.VEHICLE_DATA_UUID)
        val UUID_CONTROL: UUID = UUID.fromString(VehicleProtocol.CONTROL_UUID)
        val UUID_CELL_BLOCK: UUID = UUID.fromString(VehicleProtocol.CELL_BLOCK_UUID)
        val UUID_DTC: UUID = UUID.fromString(VehicleProtocol.DTC_UUID)
        val UUID_SERVICE: UUID = UUID.fromString(VehicleProtocol.SERVICE_UUID)
    }
}
