package com.smsoft.carnavigationhelper.vehicle

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Named wishes for an up link; the link is connected while at least one owner holds it. */
interface LinkHolds {
    fun hold(owner: String, wanted: Boolean)
}

// The one VehicleLink the screens inject: follows the "Vehicle adapter" setting and delegates to the mock or the real
// link. Switching disconnects the old link first. Nothing connects before the setting has been read (the screen's
// connect() is remembered and applied then), so a user with the real adapter selected never sees the mock start.
@OptIn(ExperimentalCoroutinesApi::class)
class SwitchingVehicleLink(
    private val scope: CoroutineScope,
    choice: Flow<AdapterChoice?>,
    private val mockLink: VehicleLink,
    private val realLink: VehicleLink,
    // The wait between two batch requests; injectable so the tests can step it
    private val tickerDelay: suspend (Long) -> Unit = { delay(it) },
    // True only while the app has focus (resumed and top-resumed): otherwise nothing may ask the car, navigation or an EV trip included
    pollingAllowed: Flow<Boolean> = kotlinx.coroutines.flow.flowOf(true),
    // Waits and limits of the cell check; injectable so the tests need not wait 20 s
    private val checkTiming: CellCheckTiming = CellCheckTiming(),
    // Monotonic and wall clock of the check (spacing of the chunks, "Checked 12:40")
    private val monoMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val wallMs: () -> Long = { System.currentTimeMillis() },
    // Last, so that the positional arguments above stay as they are
    private val uartLink: VehicleLink = realLink,
) : VehicleLink, LinkHolds {
    private val active = MutableStateFlow(mockLink)
    // Declared first: the init blocks below may run (and read them) before the rest of the constructor
    private var allowed = true
    private var carIsClosed = false
    // Parked dead-man latch (parkSilence): the hard gate stays closed until resumePolling or a focus gain
    private var standstillLatch = false
    @Volatile private var resumeGate: () -> Boolean = { true }
    override fun setResumeGate(gate: () -> Boolean) { resumeGate = gate }
    private val _standstill = MutableStateFlow(false)
    override val standstillParked: StateFlow<Boolean> = _standstill
    // Who wants the link up: the vehicle screen (connect/disconnect) and the app keeper (hold). It stays connected
    // while anyone wants it; the owners are named, so a repeated connect() or a double disconnect() can not unbalance it
    private val owners = HashSet<String>()
    private var loaded = false
    // Paused: the link is down and stays down (an adapter firmware update needs the one BLE connection), whoever wants it up
    private val pausers = HashSet<String>()
    private val paused: Boolean get() = pausers.isNotEmpty()

    init {
        scope.launch {
            choice.filterNotNull().distinctUntilChanged().collect { c ->
                synchronized(this@SwitchingVehicleLink) {
                    val next = when (c) {
                        AdapterChoice.MOCK -> mockLink
                        AdapterChoice.REAL -> realLink
                        AdapterChoice.UART -> uartLink
                    }
                    val old = active.value
                    loaded = true
                    if (old !== next) {
                        old.disconnect()
                        active.value = next
                    }
                    next.setCanAllowed(canAsk)
                    if (owners.isNotEmpty() && !paused) next.connect()
                }
            }
        }
    }

    private fun <T> follow(initial: T, pick: (VehicleLink) -> StateFlow<T>): StateFlow<T> =
        active.flatMapLatest { pick(it) }.stateIn(scope, SharingStarted.Eagerly, initial)

    override val source = follow(mockLink.source.value) { it.source }
    override val dataIsMock = follow(mockLink.dataIsMock.value) { it.dataIsMock }
    override val connectionState = follow(mockLink.connectionState.value) { it.connectionState }
    override val issue = follow(mockLink.issue.value) { it.issue }
    override val status = follow(mockLink.status.value) { it.status }
    override val deviceInfo = follow(mockLink.deviceInfo.value) { it.deviceInfo }
    override val signals = follow(mockLink.signals.value) { it.signals }
    override val cellBlock = follow(mockLink.cellBlock.value) { it.cellBlock }
    override val dtc = follow(mockLink.dtc.value) { it.dtc }
    override val controlResults: kotlinx.coroutines.flow.SharedFlow<ControlResult> =
        active.flatMapLatest { it.controlResults }.shareIn(scope, SharingStarted.Eagerly)
    override fun requestDtc(ecu: Int) {
        if (isPaused || !canAsk) return
        // 10o: a fault code read ends a running cell check for good (the adapter supersedes its chunk): the partial cells stay, the check is NOT started again by itself
        // (only the user's Check does that); the polling wish goes on (no OFF), the read needs the batch
        synchronized(this) { if (cancelCheckLocked(CheckProblem.STOPPED)) reconcilePolling(forceOff = false) }
        active.value.requestDtc(ecu)
    }
    override fun abortCellRequest() = active.value.abortCellRequest()
    override fun stopAdapterJob() {
        if (isPaused) return
        active.value.stopAdapterJob()
    }
    override val dtcBusy: kotlinx.coroutines.flow.SharedFlow<Int> =
        active.flatMapLatest { it.dtcBusy }.shareIn(scope, SharingStarted.Eagerly)
    override fun releaseBond() {
        if (isPaused) return
        active.value.releaseBond()
    }
    override val mock: MockControl? get() = active.value.mock

    override fun connect() = hold(OWNER_SCREEN, true)

    override fun disconnect() = hold(OWNER_SCREEN, false)

    @Synchronized
    override fun hold(owner: String, wanted: Boolean) {
        if (wanted) owners.add(owner) else owners.remove(owner)
        if (!loaded) return
        if (owners.isNotEmpty()) {
            if (wanted && !paused) active.value.connect()
        } else {
            active.value.disconnect()
        }
    }

    // Takes the link down while the adapter firmware is checked or updated, and lets it come back afterwards (when
    // somebody wants it). Idempotent
    // Named, like the owners of the connection: the check and the update can overlap without un-pausing each other
    @Synchronized
    fun setPaused(owner: String, value: Boolean) {
        val before = paused
        if (value) pausers.add(owner) else pausers.remove(owner)
        if (before == paused || !loaded) return
        if (paused) {
            cancelCheckLocked(CheckProblem.STOPPED)
            active.value.disconnect()
        } else if (owners.isNotEmpty()) {
            active.value.connect()
        }
        reconcilePolling(forceOff = false)
    }

    val isPaused: Boolean @Synchronized get() = paused

    // Pauses and waits until the vehicle link has really let the adapter go: the adapter takes exactly one BLE connection
    // (the OTA service is a second service on that same connection), and disconnect() of the link only posts the
    // teardown. Waits for DISCONNECTED (or FAILED) and then [settleMs] more for the controller to drop the link. False
    // when the link did not report down within [timeoutMs] (the caller goes on: its connect retries)
    suspend fun pauseAndWait(owner: String, timeoutMs: Long = PAUSE_TIMEOUT_MS, settleMs: Long = PAUSE_SETTLE_MS): Boolean {
        setPaused(owner, true)
        val down = withTimeoutOrNull(timeoutMs) {
            // the delegate's own state (always current), not the followed copy
            active.value.connectionState.first { it == LinkState.DISCONNECTED || it == LinkState.FAILED }
        } != null
        if (settleMs > 0) delay(settleMs)
        return down
    }

    companion object {
        const val OWNER_SCREEN = "screen"
        const val PAUSE_TIMEOUT_MS = 8_000L
        const val PAUSE_SETTLE_MS = 500L

        /** Time between two batch requests while a car-data screen wants every value (DASHBOARD). */
        const val BATCH_INTERVAL_ALL_MS = 2_000L

        /** Time between two batch requests while only an EV trip wants its set (DRIVING). */
        const val BATCH_INTERVAL_EV_MS = 2_000L

        /** Time between two batch requests while only the Charge tab wants its set (CHARGING). */
        const val BATCH_INTERVAL_CHARGING_MS = 2_000L

        /**
         * Safety bound A9: this many batches in a row without any answer from the car (no valid signal record arrived) stop the polling
         * (the same silence as a focus loss). Only a focus gain or the user's Resume button asks again.
         */
        const val MAX_SILENT_BATCHES = 3

        /** A batch the adapter reports as still running is not counted as unanswered for this long (its own cap is 15 s). */
        const val BATCH_RUNNING_MAX_MS = 20_000L

        /**
         * 10q (H8): the stop needs BOTH [MAX_SILENT_BATCHES] unanswered requests AND this long without any valid signal. The adapter really answers one batch every
         * 7 s (up to 16 s after 0x83 refusals, plus a batch of up to 15 s) while the ticker asks every 2 s, so 3 empty ticks in a row happen on a healthy car.
         */
        const val SILENT_STOP_MS = 45_000L

        /** A Status that says "car asleep" stops only after this long without any valid signal (between batches the adapter often reports ASLEEP while the car answers). */
        const val ASLEEP_GRACE_MS = 30_000L

        /** The wish set that counts for a set of wishes: DASHBOARD > DRIVING > CHARGING, null for none. Pure, tested. */
        fun wantedSet(wishes: Collection<PollProfile>): PollProfile? = when {
            wishes.isEmpty() -> null
            wishes.any { it == PollProfile.DASHBOARD } -> PollProfile.DASHBOARD
            wishes.any { it == PollProfile.DRIVING } -> PollProfile.DRIVING
            else -> PollProfile.CHARGING
        }
    }

    // ---- polling wishes (screens, EV trip). The adapter reads ONE batch per SetPollProfile and stops by itself, so while any wish
    // exists a ticker asks again every BATCH_INTERVAL_*; the wanted set is DASHBOARD (covers the EV set) if any wish is
    // DASHBOARD, else DRIVING if any is DRIVING, else CHARGING (the Charge tab: its own set, not the whole dashboard). When the
    // last wish goes (or the car closes) the ticker stops and one OFF cancels a batch in progress. Nothing is asked while the
    // link is down or paused (the adapter stops by itself on disconnect); a link that comes back with a standing wish is asked
    // at once. A running cell check pauses the ticker (the check asks for its own batches).
    private val pollWishes = LinkedHashMap<String, PollProfile>()
    private var tickerJob: Job? = null
    private var tickerWant: PollProfile? = null

    @Synchronized
    override fun wantPolling(owner: String, profile: PollProfile?) {
        if (profile == null || profile == PollProfile.OFF) pollWishes.remove(owner) else {
            pollWishes[owner] = profile
        }
        if (owner == OWNER_SCREEN) {
            parkedScreen = null
            // The screen was entered or a tab changed: the end of an earlier check (failed, stopped, done) is old news
            if (profile != null && !checking && _cellCheck.value != CellCheckState.Idle) _cellCheck.value = CellCheckState.Idle
        }
        reconcilePolling(forceOff = false)
    }

    // A latch: only a real focus gain (setPollingAllowed false -> true) clears it, never a wish, a touch or a restart
    @Synchronized
    override fun carClosed() {
        pollWishes.clear()
        parkedScreen = null
        carIsClosed = true
        applyGate()
        cancelCheckLocked(CheckProblem.STOPPED)
        silenceLocked()
    }

    private val canAsk: Boolean get() = allowed && !carIsClosed && !standstillLatch

    private fun applyGate() {
        active.value.setCanAllowed(canAsk)
    }

    // Immediate silence: ticker and check stop, everything queued or timed in the link is purged, OFF then STOP_JOB go first
    private fun silenceLocked() {
        tickerJob?.cancel(); tickerJob = null; tickerWant = null
        cancelCheckLocked(CheckProblem.STOPPED)
        if (!isPaused && active.value.connectionState.value == LinkState.CONNECTED) active.value.silence()
    }

    // ---- A9: no answer from the car. A "batch" is one run of the ticker's request that the adapter really started: while the adapter's
    // Status says a batch is still running (up to BATCH_RUNNING_MAX_MS) the repeated request is the same batch. A batch is answered
    // when any VALID signal record arrived since it was requested. MAX_SILENT_BATCHES unanswered ones in a row, or a car the adapter
    // reports ASLEEP while nothing answers, stop the polling like a focus loss (screen wish parked, the rest dropped, OFF). Nothing
    // restarts it by itself: only a focus gain or [resumePolling] (the user's Resume button) asks again. Misses must be consecutive:
    // any answer resets the count, so a healthy car with an occasional empty batch never trips it.
    //
    // 10q (H8 false stops): the ticker asks every 2 s, but the adapter answers one batch per ~7 s (16 s after 0x83 refusals, batch up to 15 s)
    // and its Status alternates ACTIVE / listen-only-asleep between batches. Counting ticks (3 empty ones = 6 s) and trusting the
    // between-batches ASLEEP status stopped a healthy car twice. Now both rules also need real quiet time: no valid signal for
    // SILENT_STOP_MS (3 misses) or ASLEEP_GRACE_MS (ASLEEP status). Any valid signal restarts the quiet clock.
    private var batchOpen = false
    private var batchStamp = Long.MIN_VALUE
    private var batchSentMono = 0L
    private var silentBatches = 0
    private var lastAnswerMono = 0L
    private var seenStamp = Long.MIN_VALUE
    private var seenMono = Long.MIN_VALUE

    // A valid signal arrived within [ms] while the ticker asks (old values of an earlier session never count): the car is awake whatever the Status says between batches
    private fun answeredWithin(ms: Long): Boolean {
        if (tickerJob?.isActive != true) return false
        val s = answerStamp()
        if (s > seenStamp) { seenStamp = s; seenMono = monoMs() }
        return seenMono != Long.MIN_VALUE && monoMs() - seenMono <= ms
    }

    private fun answerStamp(): Long =
        active.value.signals.value.values.filter { it.state == QualityState.VALID && !it.linkLost }.maxOfOrNull { it.receivedAtMs } ?: Long.MIN_VALUE

    private fun resetBatchTracking() {
        batchOpen = false; batchStamp = Long.MIN_VALUE; silentBatches = 0; lastAnswerMono = monoMs(); seenStamp = answerStamp(); seenMono = Long.MIN_VALUE
    }

    /** Called before every poll request of a run. False = stop now (A9); the request must not be sent. */
    private fun batchGate(): Boolean {
        val now = monoMs()
        if (batchOpen) {
            val stamp = answerStamp()
            if (stamp > batchStamp) {
                silentBatches = 0
                lastAnswerMono = now
                seenStamp = stamp; seenMono = now
            } else {
                val quietMs = now - lastAnswerMono
                val st = active.value.status.value
                if (st?.carState == CarState.ASLEEP && quietMs >= ASLEEP_GRACE_MS) return false
                val running = st?.pollProfile?.let { it != PollProfile.OFF } == true && now - batchSentMono < BATCH_RUNNING_MAX_MS
                if (running) return true
                silentBatches++
                if (silentBatches >= MAX_SILENT_BATCHES && quietMs >= SILENT_STOP_MS) return false
            }
        }
        batchOpen = true
        batchStamp = answerStamp()
        batchSentMono = now
        return true
    }

    // Same path as a focus loss, but the focus stays: the gate is not closed, so a later focus gain (false -> true) or the Resume button asks again
    private fun silentStopLocked() {
        pollWishes.remove(OWNER_SCREEN)?.let { parkedScreen = it }
        pollWishes.clear()
        resetBatchTracking()
        silenceLocked()
    }

    // The screen's wish while polling is suspended; a touch of the user gives it back
    private var parkedScreen: PollProfile? = null
        set(v) { field = v; _parked.value = v != null }
    private val _parked = MutableStateFlow(false)
    override val pollingParked: StateFlow<Boolean> = _parked

    @Synchronized
    override fun suspendPolling() {
        val hadWishes = pollWishes.isNotEmpty()
        pollWishes.remove(OWNER_SCREEN)?.let { parkedScreen = it }
        pollWishes.clear()
        val wasChecking = cancelCheckLocked(CheckProblem.STOPPED)
        reconcilePolling(forceOff = hadWishes || wasChecking)
    }

    // Focus lost: the screen wish is parked, the rest dropped, everything silenced at once. Focus gained (an explicit event): the
    // latch of a closed car is cleared and the parked screen wish and the wishes made meanwhile ask again from a clean state
    @Synchronized
    override fun setPollingAllowed(allowed: Boolean) {
        if (this.allowed == allowed) return
        this.allowed = allowed
        if (!allowed) {
            applyGate()
            pollWishes.remove(OWNER_SCREEN)?.let { parkedScreen = it }
            pollWishes.clear()
            silenceLocked()
            reconcilePolling(forceOff = false)
        } else {
            carIsClosed = false
            // A latch the guard does not let go of (12 V silence) stays: the focus alone is no reason to ask a car that may be locked
            if (standstillLatch && resumeGate()) {
                standstillLatch = false
                _standstill.value = false
            }
            applyGate()
            parkedScreen?.let { p ->
                parkedScreen = null
                if (!pollWishes.containsKey(OWNER_SCREEN)) pollWishes[OWNER_SCREEN] = p
            }
            reconcilePolling(forceOff = false)
        }
    }

    // Parked dead-man (2026-12-14, H3 car lock: the box sends no focus / pause / screen-off event on lock): silences exactly like a focus loss
    // (hard gate closed first, screen wish parked, the rest dropped, purge, OFF + STOP_JOB). Idempotent. Lifted by [resumePolling] or a focus gain.
    @Synchronized
    override fun parkSilence() {
        if (standstillLatch) return
        standstillLatch = true
        _standstill.value = true
        applyGate()
        pollWishes.remove(OWNER_SCREEN)?.let { parkedScreen = it }
        pollWishes.clear()
        resetBatchTracking()
        silenceLocked()
        reconcilePolling(forceOff = false)
    }

    // The Resume button, a touch, or moving: lifts the parked latch (and the parked screen wish comes back). With the focus lost nothing is asked
    @Synchronized
    override fun resumePolling() {
        if (standstillLatch) {
            if (!resumeGate()) return
            standstillLatch = false
            _standstill.value = false
            applyGate()
        }
        // 10v: the link may wait for its backoff (it went down while parked): connect now; the standing wish asks at once when it is up
        if (!isPaused && owners.isNotEmpty() && active.value.connectionState.value != LinkState.CONNECTED) active.value.reconnectNow()
        val p = parkedScreen ?: run { reconcilePolling(forceOff = false); return }
        parkedScreen = null
        if (!pollWishes.containsKey(OWNER_SCREEN)) pollWishes[OWNER_SCREEN] = p
        resetBatchTracking()
        reconcilePolling(forceOff = false)
    }

    @Synchronized
    private fun reconcilePolling(forceOff: Boolean) {
        val want = if (canAsk) wantedSet(pollWishes.values) else null
        val up = !isPaused && active.value.connectionState.value == LinkState.CONNECTED
        val running = tickerJob?.isActive == true
        if (!up) {
            tickerJob?.cancel(); tickerJob = null; tickerWant = null
            cancelCheckLocked(CheckProblem.FAILED)
            return
        }
        if (want == null) {
            tickerJob?.cancel(); tickerJob = null; tickerWant = null
            val wasChecking = cancelCheckLocked(CheckProblem.STOPPED)
            if (running || forceOff || wasChecking) active.value.silence()
            return
        }
        // The check asks for its own batches; the ticker starts again when it ends
        if (checking) return
        if (running && tickerWant == want) return
        tickerJob?.cancel()
        tickerWant = want
        if (!running) {
            resetBatchTracking()
            batchGate()
        }
        active.value.send(ControlCommand.SetPollProfile(want))
        val interval = when (want) {
            PollProfile.DASHBOARD -> BATCH_INTERVAL_ALL_MS
            PollProfile.CHARGING -> BATCH_INTERVAL_CHARGING_MS
            else -> BATCH_INTERVAL_EV_MS
        }
        tickerJob = scope.launch {
            // The adapter reads ONE batch per request: when its Status reports the batch over, ask for the next one at once instead of waiting for the
            // rest of the tick (up to 2 s of dead time per batch); the link's limiter keeps the adapter's spacing. Edge only (a refusal does not loop).
            launch {
                active.value.status.map { it?.pollProfile == PollProfile.OFF }.distinctUntilChanged().drop(1).collect { ended ->
                    if (!ended) return@collect
                    synchronized(this@SwitchingVehicleLink) {
                        if (!isActive || tickerWant != want) return@collect
                        if (isPaused || active.value.connectionState.value != LinkState.CONNECTED) return@collect
                        active.value.send(ControlCommand.SetPollProfile(want))
                    }
                }
            }
            while (true) {
                tickerDelay(interval)
                synchronized(this@SwitchingVehicleLink) {
                    if (!isActive || tickerWant != want) return@launch
                    if (isPaused || active.value.connectionState.value != LinkState.CONNECTED) return@launch
                    if (!batchGate()) {
                        silentStopLocked()
                        return@launch
                    }
                    active.value.send(ControlCommand.SetPollProfile(want))
                }
            }
        }
    }

    init {
        scope.launch {
            pollingAllowed.distinctUntilChanged().collect { setPollingAllowed(it) }
        }
        scope.launch {
            connectionState.collect { reconcilePolling(forceOff = false) }
        }
    }

    // ---- the cell check: one tap, several chunks. The adapter reads about 20 cells per batch (15 s cap) and every cell request
    // needs a running batch, so the loop asks for a batch (SetPollProfile DASHBOARD), waits for the polling Status, asks for a
    // chunk (RequestCellBlock) and waits for its block; the trailer says how far the pass is. The normal ticker is paused meanwhile.
    // Any guard event (suspend, car closed, link down, paused, leaving the screen) cancels it and sends OFF once. A check is never
    // repeated by itself: a failure ends it until the next tap. ----
    private val _cellCheck = MutableStateFlow<CellCheckState>(CellCheckState.Idle)
    override val cellCheck: StateFlow<CellCheckState> = _cellCheck
    private var checkJob: Job? = null
    private var checkGen = 0
    private val checking: Boolean get() = checkJob?.isActive == true

    @Synchronized
    override fun checkCells() {
        if (checking) return
        val link = active.value
        val st = link.status.value
        val ready = link.connectionState.value == LinkState.CONNECTED && !isPaused && canAsk &&
            link.deviceInfo.value?.hasCellBlock == true && st != null &&
            (st.carState != CarState.ASLEEP || answeredWithin(ASLEEP_GRACE_MS)) && st.adapterState != AdapterState.ADAPTER_SLEEP && st.adapterState != AdapterState.FAULT
        if (!ready) {
            _cellCheck.value = CellCheckState.Failed(CheckProblem.NOT_READY)
            return
        }
        tickerJob?.cancel(); tickerJob = null; tickerWant = null
        val gen = ++checkGen
        _cellCheck.value = CellCheckState.Running(0, VehicleProtocol.CELL_TOTAL)
        checkJob = scope.launch {
            val end = runCheck(link, gen)
            synchronized(this@SwitchingVehicleLink) {
                if (checkGen != gen) return@launch // cancelled meanwhile: the canceller has set the state
                _cellCheck.value = end
                checkJob = null
                reconcilePolling(forceOff = false)
            }
        }
    }

    @Synchronized
    override fun cancelCheck() {
        if (!cancelCheckLocked(CheckProblem.STOPPED)) return
        if (!isPaused && active.value.connectionState.value == LinkState.CONNECTED) {
            active.value.send(ControlCommand.SetPollProfile(PollProfile.OFF))
        }
        reconcilePolling(forceOff = false)
    }

    // True when a check was running. The caller sends the OFF (or the link is down)
    private fun cancelCheckLocked(problem: CheckProblem): Boolean {
        if (!checking) return false
        checkGen++
        checkJob?.cancel()
        checkJob = null
        _cellCheck.value = CellCheckState.Failed(problem)
        // A cell request still on its way is dropped quietly: no timeout line, the cells read so far stay
        active.value.abortCellRequest()
        return true
    }

    // One write of the check, only while this very check still runs (a cancel between two steps writes nothing)
    private fun checkSend(link: VehicleLink, gen: Int, action: (VehicleLink) -> Unit): Boolean = synchronized(this) {
        if (checkGen != gen || isPaused || link.connectionState.value != LinkState.CONNECTED) return false
        action(link)
        true
    }

    private suspend fun runCheck(link: VehicleLink, gen: Int): CellCheckState {
        val t = checkTiming
        val t0 = monoMs()
        var lastAttempted = 0
        var lastRequestAt = Long.MIN_VALUE / 4
        repeat(t.maxChunks) {
            if (monoMs() - t0 > t.maxTotalMs) return CellCheckState.Failed(CheckProblem.FAILED)
            // A cell request that meets a batch that has just ended is lost silently (or refused with ATT 0x84): the first chunk
            // is asked once more, after the adapter's 2 s limit, with a new batch request
            val tries = if (it == 0) 2 else 1
            var after: CellBlockState? = null
            var notAllowed = false
            var busyRefused = false
            for (attempt in 1..tries) {
                if (attempt > 1) {
                    val wait = lastRequestAt + t.minSpacingMs - monoMs()
                    if (wait > 0) delay(wait)
                }
                if (!checkSend(link, gen) { l -> l.send(ControlCommand.SetPollProfile(PollProfile.DASHBOARD)) }) return CellCheckState.Failed(CheckProblem.FAILED)
                val polling = withTimeoutOrNull(t.statusWaitMs) { link.status.first { s -> s?.adapterState?.isPolling == true } }
                if (polling == null) return CellCheckState.Failed(CheckProblem.NOT_READY)
                val before = link.cellBlock.value
                val rejectedBefore = link.issue.value
                val busyBefore = link.cellBusyCount
                if (!checkSend(link, gen) { l -> l.requestCellBlock() }) return CellCheckState.Failed(CheckProblem.FAILED)
                var sawLoading = false
                after = withTimeoutOrNull(t.chunkWaitMs) {
                    link.cellBlock.first { s ->
                        when (s) {
                            is CellBlockState.Ready -> s.block !== (before as? CellBlockState.Ready)?.block
                            CellBlockState.Failed -> sawLoading || before !is CellBlockState.Failed
                            is CellBlockState.Loading -> { sawLoading = true; false }
                            CellBlockState.Idle -> false
                        }
                    }
                }
                lastRequestAt = monoMs()
                if (after is CellBlockState.Ready) break
                if (link.cellBusyCount > busyBefore) busyRefused = true
                val issue = link.issue.value
                notAllowed = (attempt > 1 && notAllowed && issue === rejectedBefore) || issue !== rejectedBefore && issue?.problem == LinkProblem.CONTROL_REJECTED && issue.code == ControlErrors.NOT_ALLOWED_NOW
                // A refusal other than "not allowed now" (rate limit, bad argument) is final
                if (after == CellBlockState.Failed && !notAllowed) break
            }
            if (after !is CellBlockState.Ready) {
                return CellCheckState.Failed(if (notAllowed) CheckProblem.NOT_READY else if (busyRefused) CheckProblem.BUSY else CheckProblem.FAILED)
            }
            val block = (after as CellBlockState.Ready).block
            val chunked = link.deviceInfo.value?.hasCellChunks == true && block.attempted != null
            // Without the trailer (old or mock firmware) the first complete block is the whole result, the app does not loop
            if (!chunked) return CellCheckState.Done(wallMs())
            val attempted = block.attempted!!
            if (attempted <= lastAttempted && !block.complete) return CellCheckState.Failed(CheckProblem.FAILED) // no progress
            lastAttempted = attempted
            synchronized(this) { if (checkGen == gen) _cellCheck.value = CellCheckState.Running(attempted, VehicleProtocol.CELL_TOTAL) }
            if (block.complete) return CellCheckState.Done(wallMs())
            // The next chunk needs a new batch: wait until this one is over and the adapter's 2 s request limit has passed
            withTimeoutOrNull(t.chunkWaitMs) { link.status.first { it?.adapterState?.isPolling != true } }
                ?: return CellCheckState.Failed(CheckProblem.FAILED)
            val gap = lastRequestAt + t.minSpacingMs - monoMs()
            if (gap > 0) delay(gap)
        }
        return CellCheckState.Failed(CheckProblem.FAILED)
    }

    override val readActive: Boolean get() = checking || active.value.readActive

    override fun requestCellBlock() {
        if (isPaused || !canAsk) return
        active.value.requestCellBlock()
    }
    // Nothing reaches the adapter while an OTA check or update holds the pause (e.g. no REQUEST_ADAPTER_SLEEP during a
    // session; the v3.1 firmware would only run it after the session anyway)
    override fun send(command: ControlCommand) {
        if (isPaused) return
        if (command.causesCan && !canAsk) return // hard gate: nothing asks the car while unfocused or closed
        active.value.send(command)
    }
}

// Waits and limits of the cell check (section C.2): a polling Status within 3 s of the batch request, a block within 20 s of a
// chunk request, at least 2.1 s between two cell requests (the adapter allows one per 2 s), at most 12 chunks and 150 s in all
data class CellCheckTiming(
    val statusWaitMs: Long = 3_000,
    val chunkWaitMs: Long = 20_000,
    val minSpacingMs: Long = 2_100,
    val maxChunks: Int = 12,
    val maxTotalMs: Long = 150_000,
)
