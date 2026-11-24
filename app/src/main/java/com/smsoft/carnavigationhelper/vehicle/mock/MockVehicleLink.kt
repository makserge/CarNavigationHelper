package com.smsoft.carnavigationhelper.vehicle.mock

import com.smsoft.carnavigationhelper.vehicle.AdapterChoice
import com.smsoft.carnavigationhelper.vehicle.AdapterState
import com.smsoft.carnavigationhelper.vehicle.AdapterStatus
import com.smsoft.carnavigationhelper.vehicle.CellBlockCodec
import com.smsoft.carnavigationhelper.vehicle.CellBlockState
import com.smsoft.carnavigationhelper.vehicle.ControlCommand
import com.smsoft.carnavigationhelper.vehicle.ControlErrors
import com.smsoft.carnavigationhelper.vehicle.DeviceInfo
import com.smsoft.carnavigationhelper.vehicle.DeviceInfoCodec
import com.smsoft.carnavigationhelper.vehicle.ErrorCodes
import com.smsoft.carnavigationhelper.vehicle.FrameHeader
import com.smsoft.carnavigationhelper.vehicle.VehicleFrameCodec
import com.smsoft.carnavigationhelper.vehicle.LinkIssue
import com.smsoft.carnavigationhelper.vehicle.LinkProblem
import com.smsoft.carnavigationhelper.vehicle.LinkState
import com.smsoft.carnavigationhelper.vehicle.MockControl
import com.smsoft.carnavigationhelper.vehicle.MockSelection
import com.smsoft.carnavigationhelper.vehicle.PollProfile
import com.smsoft.carnavigationhelper.vehicle.QualitySource
import com.smsoft.carnavigationhelper.vehicle.QualityState
import com.smsoft.carnavigationhelper.vehicle.ScenarioInfo
import com.smsoft.carnavigationhelper.vehicle.SignalCatalogue
import com.smsoft.carnavigationhelper.vehicle.SignalIds
import com.smsoft.carnavigationhelper.vehicle.SignalRecord
import com.smsoft.carnavigationhelper.vehicle.StatusCodec
import com.smsoft.carnavigationhelper.vehicle.VehicleClock
import com.smsoft.carnavigationhelper.vehicle.VehicleDataStore
import com.smsoft.carnavigationhelper.vehicle.VehicleLink
import com.smsoft.carnavigationhelper.vehicle.VehicleProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

fun interface ScenarioSource {
    fun load(): List<Scenario>
}

// The mock adapter (section 5.4). Plays a scenario table against an injected clock and produces the exact bytes the
// real adapter would send (Device Info, Status, Vehicle Data frames, Cell Block pages, encoded with the app's codec),
// which go through the same decoder as the BLE bytes (VehicleDataStore). It also models the adapter's rules that
// matter for the app: signals are only refreshed while the state is a polling state, in other states the cached
// values are sent as STALE, a value older than 3 x its interval is STALE, a dropped BLE link stops everything.
//
// Deterministic: all output is a function of (scenario, clock readings, commands). tick() can be called by hand
// (tests, with a fake clock); with a scope it ticks by itself every tickMs while connected.
// Scenario time = (clock - start) x speed. Ages in frames are in scenario time (the app sees them 1:1 at speed 1).
class MockVehicleLink(
    private val clock: VehicleClock,
    scenarioSource: ScenarioSource,
    private val scope: CoroutineScope? = null,
    private val tickMs: Long = 1_000,
    defaultScenarioId: Int = DEFAULT_SCENARIO_ID,
) : VehicleLink, MockControl {

    private class CacheEntry(val value: Double, val atMs: Long?)

    val store = VehicleDataStore(clock)

    private val scenarioList: List<Scenario> = scenarioSource.load().sortedBy { it.id }
    private var scenario: Scenario = scenarioList.firstOrNull { it.id == defaultScenarioId } ?: scenarioList.first()
    private var speed = 1
    private var startedAtMs = 0L
    private var wanted = false
    private var profile = PollProfile.DASHBOARD
    private var seq = 0
    private var clearedRow = -1
    private val cache = HashMap<Int, CacheEntry>()
    private var job: Job? = null

    // The last state the adapter model was in, for commands that depend on it
    private var lastState = AdapterState.BOOT
    private var lastSampleTMs = 0L
    private var lastSample: ScenarioSample? = null

    private val _connection = MutableStateFlow(LinkState.DISCONNECTED)
    private val _issue = MutableStateFlow<LinkIssue?>(null)
    private val _selection = MutableStateFlow(MockSelection(scenario.id, 1))

    override val source: StateFlow<AdapterChoice> = MutableStateFlow(AdapterChoice.MOCK)
    override val dataIsMock: StateFlow<Boolean> = MutableStateFlow(true)
    override val connectionState: StateFlow<LinkState> = _connection.asStateFlow()
    override val issue: StateFlow<LinkIssue?> = _issue.asStateFlow()
    override val status = store.status
    override val deviceInfo = store.deviceInfo
    override val signals = store.signals
    override val cellBlock = store.cellBlock
    override val mock: MockControl get() = this

    override val scenarios: List<ScenarioInfo> = scenarioList.map { ScenarioInfo(it.id, it.name) }
    override val selection: StateFlow<MockSelection> = _selection.asStateFlow()

    @Synchronized
    override fun select(scenarioId: Int, speed: Int) {
        val sc = scenarioList.firstOrNull { it.id == scenarioId } ?: return
        if (speed !in ControlCommand.VALID_SPEEDS) return
        scenario = sc
        this.speed = speed
        restart()
        _selection.value = MockSelection(sc.id, speed)
        if (wanted) tick()
    }

    private fun restart() {
        startedAtMs = clock.nowMs()
        cache.clear()
        clearedRow = -1
        seq = 0
        lastSample = null
        store.reset()
        _issue.value = null
    }

    @Synchronized
    override fun connect() {
        if (wanted) return
        wanted = true
        profile = PollProfile.DASHBOARD
        restart()
        _connection.value = LinkState.CONNECTING
        tick()
        val s = scope
        if (s != null) {
            job = s.launch {
                while (isActive) {
                    delay(tickMs)
                    tick()
                }
            }
        }
    }

    @Synchronized
    override fun disconnect() {
        wanted = false
        job?.cancel()
        job = null
        if (_connection.value != LinkState.DISCONNECTED) store.markLinkLost()
        _connection.value = LinkState.DISCONNECTED
        _issue.value = null
    }

    @Synchronized
    override fun send(command: ControlCommand) {
        writeControl(command.toBytes())
    }

    @Synchronized
    override fun requestCellBlock() {
        writeControl(ControlCommand.RequestCellBlock.toBytes())
    }

    // The Control characteristic of the mock adapter: returns 0 or the ATT error. Any byte string may be thrown at it
    @Synchronized
    fun writeControl(bytes: ByteArray): Int {
        val rc = handleControl(bytes)
        _issue.value = if (rc == 0) null else LinkIssue(LinkProblem.CONTROL_REJECTED, rc)
        if (bytes.isNotEmpty() && bytes[0].toInt() == 0x03 && rc != 0) store.failCellRequest()
        return rc
    }

    private fun handleControl(bytes: ByteArray): Int {
        val cmd = ControlCommand.parse(bytes) ?: return ControlCommand.errorFor(bytes)
        if (!wanted || _connection.value != LinkState.CONNECTED) return ControlErrors.NOT_ALLOWED_NOW
        when (cmd) {
            is ControlCommand.SetPollProfile -> {
                profile = cmd.profile
                tick()
            }
            ControlCommand.RequestSnapshot -> emit(FrameHeader.FLAG_SNAPSHOT)
            ControlCommand.RequestCellBlock -> {
                if (!lastState.isPolling) return ControlErrors.NOT_ALLOWED_NOW
                store.beginCellRequest()
                for (page in CellBlockCodec.buildPages(buildCells(), lastSampleTMs)) store.onCellBlock(page)
            }
            is ControlCommand.SetMockScenario -> {
                if (scenarioList.none { it.id == cmd.scenario }) return ControlErrors.BAD_ARGUMENT
                select(cmd.scenario, cmd.speed)
            }
            ControlCommand.RequestDisconnect -> disconnect()
            ControlCommand.RequestAdapterSleep -> {
                val car = carState(lastState, lastSample)
                if (car != CAR_ASLEEP && car != CAR_UNKNOWN) return ControlErrors.NOT_ALLOWED_NOW
            }
            ControlCommand.ClearFault -> {
                val s = lastSample ?: return ControlErrors.NOT_ALLOWED_NOW
                if (lastState != AdapterState.FAULT || s.busErr) return ControlErrors.NOT_ALLOWED_NOW
                clearedRow = s.rowIndex
                tick()
            }
        }
        return 0
    }

    // One step of the adapter model at the current clock reading
    @Synchronized
    fun tick() {
        if (!wanted) return
        val t = (clock.nowMs() - startedAtMs) * speed
        val s = scenario.sampleAt(t)
        lastSample = s
        lastSampleTMs = t
        var state = s.expectState
        if (state == AdapterState.FAULT && faultCleared(s)) state = AdapterState.LISTEN_ONLY_ASLEEP
        if (state.isPolling && profile == PollProfile.OFF) state = AdapterState.CAR_AWAKE_PASSIVE
        lastState = state

        val up = s.bleUp && state != AdapterState.ADAPTER_SLEEP
        if (!up) {
            // BLE gone (scenario drop, or the adapter sleeps and BLE is off): nothing is delivered, nothing is polled
            if (_connection.value == LinkState.CONNECTED) store.markLinkLost()
            _connection.value = LinkState.WAITING_RETRY
            _issue.value = if (state == AdapterState.ADAPTER_SLEEP) LinkIssue(LinkProblem.ADAPTER_ASLEEP) else null
            return
        }
        if (_connection.value != LinkState.CONNECTED) {
            _connection.value = LinkState.CONNECTED
            _issue.value = null
            store.onDeviceInfo(DeviceInfoCodec.build(DEVICE_INFO))
        }

        val polling = state.isPolling && s.uds == UdsMode.OK && !s.busErr
        val charging = state == AdapterState.CHARGING_POLLING || profile == PollProfile.CHARGING
        for ((name, value) in s.signals) {
            val def = SignalCatalogue.byName(name) ?: continue
            val entry = cache[def.id]
            val at = entry?.atMs
            if (polling) {
                val interval = if (charging) def.chargingIntervalMs else def.intervalMs
                if (at == null || t - at >= interval) cache[def.id] = CacheEntry(value, t)
            } else if (entry == null) {
                // A value first seen while nothing is polled is a cached one of unknown age (never shown as live)
                cache[def.id] = CacheEntry(value, null)
            }
        }

        val lastError = when {
            state == AdapterState.FAULT -> ErrorCodes.BUS_OFF
            state.isPolling && s.busErr -> ErrorCodes.ERROR_PASSIVE
            state.isPolling && s.uds == UdsMode.TIMEOUT -> ErrorCodes.UDS_TIMEOUT_BACKOFF
            state.isPolling && s.uds != UdsMode.OK -> ErrorCodes.NRC_BACKOFF
            s.v12mV < UNDERVOLTAGE_MV && !state.isPolling -> ErrorCodes.UNDERVOLTAGE_GUARD
            else -> ErrorCodes.NONE
        }
        val car = carState(state, s)
        val canLink = when {
            state == AdapterState.BOOT || state == AdapterState.ADAPTER_SLEEP -> 0
            state.isPolling -> 3
            state == AdapterState.FAULT && s.busErr -> 5
            s.busErr -> 4
            s.busFps > 0 -> 2
            else -> 1
        }
        val flags = (if (state.isPolling) AdapterStatus.FLAG_TX_GATE or AdapterStatus.FLAG_AWAKE_QUALIFIED else 0) or
            (if (lastError == ErrorCodes.UNDERVOLTAGE_GUARD) AdapterStatus.FLAG_UNDERVOLTAGE else 0) or
            (if (state == AdapterState.FAULT) AdapterStatus.FLAG_FAULT else 0) or
            AdapterStatus.FLAG_MOCK
        val qualify = awakeSinceMs(s.rowIndex)?.let { ((t - it) / 1000).coerceIn(0, 255).toInt() } ?: 0
        store.onStatus(
            StatusCodec.build(
                AdapterStatus(
                    adapterStateRaw = state.value, canLinkRaw = canLink, carStateRaw = car, flags = flags,
                    v12mV = Math.round(s.v12mV).toInt(), uptimeS = t / 1000, lastError = lastError,
                    pollProfileRaw = profile.value, qualifyS = qualify,
                ),
            ),
        )
        emit(0)
    }

    // CLEAR_FAULT counts for the rest of the fault episode: as long as the rows since the clear still say FAULT
    private fun faultCleared(s: ScenarioSample): Boolean {
        if (clearedRow < 0 || s.rowIndex < clearedRow) return false
        return (clearedRow..s.rowIndex).all { scenario.rows[it].expectState == AdapterState.FAULT }
    }

    // Start of the unbroken awake stretch the row belongs to (scenario time), null when the car is not awake
    private fun awakeSinceMs(rowIndex: Int): Long? {
        fun awake(i: Int) = scenario.rows[i].expectState.let {
            it == AdapterState.CAR_AWAKE_PASSIVE || it.isPolling
        }
        if (!awake(rowIndex)) return null
        var i = rowIndex
        while (i > 0 && awake(i - 1)) i--
        return scenario.rows[i].tMs
    }

    private fun carState(state: AdapterState, s: ScenarioSample?): Int {
        if (state == AdapterState.LISTEN_ONLY_ASLEEP || state == AdapterState.ADAPTER_SLEEP) return CAR_ASLEEP
        if (state == AdapterState.BOOT) return CAR_UNKNOWN
        val charge = (s?.signals?.get("CHARGE_STATE") ?: cache[SignalIds.CHARGE_STATE]?.value)?.toInt()
        val drive = (s?.signals?.get("DRIVE_STATE") ?: cache[SignalIds.DRIVE_STATE]?.value)?.toInt()
        return when {
            charge == 2 -> 4
            charge == 3 -> 5
            drive == 2 -> 3
            state == AdapterState.FAULT && charge == null && drive == null -> CAR_UNKNOWN
            else -> 2
        }
    }

    // Records from the cache with the quality the adapter would give them, then the frames through the decoder
    private fun emit(extraFlags: Int) {
        val t = lastSampleTMs
        val s = lastSample ?: return
        val polling = lastState.isPolling
        val records = ArrayList<SignalRecord>()
        for ((id, entry) in cache.entries.sortedBy { it.key }) {
            val def = SignalCatalogue.byId(id) ?: continue
            val age = entry.atMs?.let { t - it }
            val state = when {
                !polling || age == null -> QualityState.STALE
                age > def.staleAfterMs(profile) -> QualityState.STALE
                else -> QualityState.VALID
            }
            records += SignalRecord.of(def, entry.value, state, QualitySource.MOCK, age)
        }
        // The adapter measures its own 12 V input: always available (V12_ADAPTER)
        records += SignalRecord.of(
            SignalCatalogue.byId(SignalIds.V12_ADAPTER)!!, s.v12mV / 1000.0, QualityState.VALID, QualitySource.MOCK, 0,
        )
        records.sortBy { it.id }
        val frames = VehicleFrameCodec.buildBatch(seq, t and 0xFFFFFFFFL, FrameHeader.FLAG_MOCK or extraFlags, records)
        seq = (seq + frames.size) and 0xFFFF
        for (f in frames) store.onVehicleData(f)
    }

    // 96 deterministic cells between the current min and max (cache, else a healthy default), the first cell is the
    // minimum and the last one the maximum
    private fun buildCells(): List<Int?> {
        val min = cache[SignalIds.CELL_V_MIN]?.value?.let { Math.round(it).toInt() } ?: 3700
        val max = cache[SignalIds.CELL_V_MAX]?.value?.let { Math.round(it).toInt() } ?: (min + 20)
        val count = cache[SignalIds.CELL_COUNT]?.value?.toInt() ?: DEFAULT_CELL_COUNT
        val span = max - min
        return (0 until count).map { i ->
            when (i) {
                0 -> min
                count - 1 -> max
                else -> min + (i * 37) % (span + 1)
            }
        }
    }

    companion object {
        const val DEFAULT_SCENARIO_ID = 3
        const val DEFAULT_CELL_COUNT = 96
        private const val UNDERVOLTAGE_MV = 12_000.0
        private const val CAR_UNKNOWN = 0
        private const val CAR_ASLEEP = 1

        // Firmware 0.1.0+1 on a board with the id "MOCK" 00 01, mock CAN, capabilities b0..b3
        val DEVICE_INFO = DeviceInfo(
            protoMajor = VehicleProtocol.MAJOR, protoMinor = 0, minAppProtoMinor = 0,
            fwMajor = 0, fwMinor = 1, fwPatch = 0, fwBuild = 1,
            hwId = "4D4F434B0001", hwRev = 1, mock = true,
            capabilities = VehicleProtocol.CAP_CELL_BLOCK or VehicleProtocol.CAP_PASSIVE_DECODE or
                VehicleProtocol.CAP_UDS_POLLING or VehicleProtocol.CAP_V12_MEASUREMENT,
        )
    }
}
