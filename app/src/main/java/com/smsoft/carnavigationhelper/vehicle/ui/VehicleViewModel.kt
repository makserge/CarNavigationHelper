package com.smsoft.carnavigationhelper.vehicle.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.smsoft.carnavigationhelper.nav.ev.data.EvPreferencesRepository
import com.smsoft.carnavigationhelper.vehicle.AdapterChoice
import com.smsoft.carnavigationhelper.vehicle.AdapterState
import com.smsoft.carnavigationhelper.vehicle.AdapterStatus
import com.smsoft.carnavigationhelper.vehicle.CableModel
import com.smsoft.carnavigationhelper.vehicle.CableState
import com.smsoft.carnavigationhelper.vehicle.CarState
import com.smsoft.carnavigationhelper.vehicle.CellBlockState
import com.smsoft.carnavigationhelper.vehicle.CellCheckState
import com.smsoft.carnavigationhelper.vehicle.CellStats
import com.smsoft.carnavigationhelper.vehicle.ChargePowerAverager
import com.smsoft.carnavigationhelper.vehicle.ChargerOutputModel
import com.smsoft.carnavigationhelper.vehicle.ChargingModel
import com.smsoft.carnavigationhelper.vehicle.DeviceInfo
import com.smsoft.carnavigationhelper.vehicle.LinkIssue
import com.smsoft.carnavigationhelper.vehicle.LinkState
import com.smsoft.carnavigationhelper.vehicle.MockSelection
import com.smsoft.carnavigationhelper.vehicle.PollProfile
import com.smsoft.carnavigationhelper.vehicle.ScenarioInfo
import com.smsoft.carnavigationhelper.vehicle.SignalCatalogue
import com.smsoft.carnavigationhelper.vehicle.SignalDisplay
import com.smsoft.carnavigationhelper.vehicle.SignalFormat
import com.smsoft.carnavigationhelper.vehicle.SignalIds
import com.smsoft.carnavigationhelper.vehicle.SignalState
import com.smsoft.carnavigationhelper.vehicle.TimeToFullModel
import com.smsoft.carnavigationhelper.vehicle.VehicleClock
import com.smsoft.carnavigationhelper.vehicle.VehicleLink
import com.smsoft.carnavigationhelper.vehicle.VehiclePollingGuard
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

data class MockPanel(val scenarios: List<ScenarioInfo>, val selection: MockSelection)

enum class VehicleTab { CAR, CHARGE, BATTERY }

// A page inside the Battery tab (the rail stays, Battery stays selected)
enum class VehiclePage { MAIN, CELLS, FAULTS }

// What the Charge tab computes from the signals (pure models in VehicleModels.kt)
data class ChargeUi(
    val charging: Boolean = false,
    val powerKw: Double? = null,
    val timeToFullMin: Int? = null,
    val chargerKw: Double? = null,
    val cable: CableState = CableState.UNKNOWN,
)

// The check as the Battery tab and the Cells page show it
data class CheckUi(
    val state: CellCheckState = CellCheckState.Idle,
    // Wall clock of the last complete block, null = none
    val checkedAtWallMs: Long? = null,
    // The Check button is usable (C.2.1 holds as far as the screen can see)
    val canCheck: Boolean = false,
    // The adapter has no cell block at all (firmware without the capability): "needs a newer adapter firmware"
    val unsupported: Boolean = false,
    // Cells read of a stopped or failed check that did not finish (null = nothing partial): shown as "Partial result"
    val partialCells: Int? = null,
)

data class VehicleUiState(
    val source: AdapterChoice = AdapterChoice.MOCK,
    // The MOCK banner and watermark: mock source, or a real adapter that reports mock CAN
    val showMock: Boolean = true,
    val connection: LinkState = LinkState.DISCONNECTED,
    val issue: LinkIssue? = null,
    val status: AdapterStatus? = null,
    val deviceInfo: DeviceInfo? = null,
    val signals: Map<Int, SignalDisplay> = emptyMap(),
    val cellBlock: CellBlockState = CellBlockState.Idle,
    val dtc: com.smsoft.carnavigationhelper.vehicle.DtcResult? = null,
    val mockPanel: MockPanel? = null,
    val tab: VehicleTab = VehicleTab.CAR,
    val page: VehiclePage = VehiclePage.MAIN,
    val check: CheckUi = CheckUi(),
    val cells: CellStats? = null,
    // The 108 cell values the grid shows: the last block read, held between the chunks of a check (null = nothing read)
    val cellMv: List<Int?>? = null,
    // The fault code list: selected unit, wait, answer of that unit
    val dtcUi: DtcUi = DtcUi(),
    val charge: ChargeUi = ChargeUi(),
    val paused: Boolean = false,
    // Polling silenced by the parked dead-man (standing still, untouched): "paused (parked)" and Resume
    val parkedIdle: Boolean = false,
    // A valid signal arrived within VehicleUiModel.DATA_FRESH_MS: the car is awake whatever the adapter Status (it lags between batches) says
    val awakeByData: Boolean = false,
) {
    /** Silenced and the adapter says (lock gate bit) or the 12 V says (below 13.7 V) the car is locked or asleep: the paused line names it. */
    val lockedOrAsleep: Boolean get() = VehicleUiModel.lockedOrAsleep(status, parkedIdle)

    /** The adapter's last error as the screen shows it (0 = none): see [VehicleUiModel.shownLastError]. */
    val shownLastError: Int get() = VehicleUiModel.shownLastError(connection, status?.lastError ?: 0, signals)
}

// Pure: the display model of every catalogue signal at one moment (unit-tested)
object VehicleUiModel {
    /**
     * The "Last error" line is the adapter's sticky error code (e.g. BLE authentication failed from an earlier pairing). Once the link
     * is established and data flows (some signal was received) it is history: not shown any more (it stays in the diag log).
     */
    fun shownLastError(connection: LinkState, lastError: Int, signals: Map<Int, SignalDisplay>): Int =
        if (lastError != 0 && connection == LinkState.CONNECTED && signals.values.any { it.received }) 0 else lastError

    // The display of one signal. The very first frame of the screen uses the empty initial state (the view model has not
    // combined its sources yet), so a missing id is "no value", never an exception (it crashed the dashboard on open)
    fun display(signals: Map<Int, SignalDisplay>, id: Int): SignalDisplay =
        signals[id] ?: SignalDisplay(id, null, "", com.smsoft.carnavigationhelper.vehicle.Freshness.UNAVAILABLE,
            com.smsoft.carnavigationhelper.vehicle.AgeText.Unknown, false, received = false)

    fun displays(signals: Map<Int, SignalState>, status: AdapterStatus?, nowMs: Long): Map<Int, SignalDisplay> {
        val profile = status?.pollProfile
        return SignalCatalogue.all.associate { def ->
            def.id to SignalFormat.display(def, signals[def.id], nowMs, profile)
        }
    }

    /** The poll wish of a tab: the Charge tab asks for its own set, the others for the whole dashboard set. */
    fun wishFor(tab: VehicleTab): PollProfile = if (tab == VehicleTab.CHARGE) PollProfile.CHARGING else PollProfile.DASHBOARD

    /** A valid signal this young means the car answers: it is awake, whatever the adapter Status says between two batches. */
    const val DATA_FRESH_MS = 20_000L

    /** The reason line of a silence: lock gate bit of the Status, or a valid 12 V under the app rule's limit. */
    fun lockedOrAsleep(status: AdapterStatus?, silenced: Boolean): Boolean =
        silenced && status != null && (status.lockGate || (com.smsoft.carnavigationhelper.vehicle.TwelveVoltRule.valid(status.v12mV) && status.v12mV < com.smsoft.carnavigationhelper.vehicle.TwelveVoltRule.LOW_MV))

    fun carAwakeByData(signals: Map<Int, SignalState>, nowMs: Long): Boolean =
        signals.values.any { it.state == com.smsoft.carnavigationhelper.vehicle.QualityState.VALID && !it.linkLost && nowMs - it.receivedAtMs in 0..DATA_FRESH_MS }

    private fun statusSaysAwake(s: AdapterStatus): Boolean = when (s.carState) {
        CarState.AWAKE_PARKED, CarState.READY_DRIVING, CarState.CHARGING_AC, CarState.CHARGING_DC -> true
        else -> false
    }

    /** The car state the header shows (raw value): "no bus activity" / unknown is replaced by "awake" while the car answers. */
    fun shownCarState(s: AdapterStatus, awakeByData: Boolean): Int =
        if (awakeByData && (s.carState == CarState.ASLEEP || s.carState == CarState.UNKNOWN)) CarState.AWAKE_PARKED.value else s.carStateRaw

    /** The adapter state the header shows: never "listening, car asleep" next to an awake car (the adapter says it between two batches). */
    fun shownAdapterState(s: AdapterStatus, awakeByData: Boolean): Int =
        if ((awakeByData || statusSaysAwake(s)) && s.adapterState == AdapterState.LISTEN_ONLY_ASLEEP) AdapterState.CAR_AWAKE_PASSIVE.value else s.adapterStateRaw

    /** The Check button is usable: connected, the adapter has the cell block, the car is not asleep, no check runs. */
    fun canCheck(connection: LinkState, info: DeviceInfo?, status: AdapterStatus?, check: CellCheckState, awakeByData: Boolean = false): Boolean =
        connection == LinkState.CONNECTED && info?.hasCellBlock == true && status != null &&
            (status.carState != CarState.ASLEEP || awakeByData) && status.adapterState != AdapterState.ADAPTER_SLEEP &&
            status.adapterState != AdapterState.FAULT && check !is CellCheckState.Running

    /** The Charge tab values from the display values (all optional: an older adapter sends none of the new ids). */
    fun charge(d: Map<Int, SignalDisplay>, meanKw: Double?, presetKwh: Double): ChargeUi {
        fun v(id: Int) = d[id]?.value
        val soc = v(SignalIds.SOC_DISPLAY)
        val charging = ChargingModel.isCharging(v(SignalIds.HV_CURRENT), v(SignalIds.SPEED))
        val cap = TimeToFullModel.capacityKwh(v(SignalIds.ENERGY_NOW), soc, presetKwh)
        val power = v(SignalIds.CHARGE_POWER) ?: v(SignalIds.HV_POWER)?.let { maxOf(0.0, -it) }
        return ChargeUi(
            charging = charging,
            powerKw = power, // read value also while not charging (0.0 kW), the tile says "Not charging"
            timeToFullMin = if (charging) {
                TimeToFullModel.minutes(soc, cap, meanKw, v(SignalIds.CHG_LIMIT_A), v(SignalIds.HV_VOLTAGE))
            } else {
                null
            },
            chargerKw = ChargerOutputModel.kw(v(SignalIds.OBC_DC_CURRENT), v(SignalIds.OBC_OUT_VOLTAGE)),
            cable = CableModel.state(v(SignalIds.CABLE_PROX)),
        )
    }
}

@HiltViewModel
class VehicleViewModel @Inject constructor(
    private val link: VehicleLink,
    private val clock: VehicleClock,
    private val evPreferences: EvPreferencesRepository,
) : ViewModel() {

    // One redraw per second keeps the ages ticking; selecting a scenario redraws at once
    private val nudge = MutableStateFlow(0)
    private val redraw = merge(
        flow { while (true) { emit(Unit); delay(1000) } },
        flow { nudge.collect { emit(Unit) } },
    )

    private data class Head(
        val source: AdapterChoice,
        val showMock: Boolean,
        val connection: LinkState,
        val issue: LinkIssue?,
        val status: AdapterStatus?,
    )

    private val head = combine(
        link.source, link.dataIsMock, link.connectionState, link.issue, link.status,
    ) { source, mock, connection, issue, status ->
        Head(source, mock, connection, issue, status)
    }

    private val tab = MutableStateFlow(VehicleTab.CAR)
    private val hold = CellHold()

    // One fault code read at a time; the answer is taken from link.dtc only while it is the awaited one
    private val dtcSession = DtcSession { ecu -> link.requestDtc(ecu) }
    private val dtcUi = MutableStateFlow(DtcUi())
    private var dtcTimeout: kotlinx.coroutines.Job? = null
    private var lastDtcSendMs: Long? = null

    init {
        dtcSession.seed(link.dtc.value?.seq ?: 0L)
        viewModelScope.launch {
            link.dtcBusy.collect { ecu ->
                dtcSession.onBusy(ecu)
                dtcUi.value = dtcSession.ui
            }
        }
        viewModelScope.launch {
            link.dtc.collect { r ->
                dtcSession.onAnswer(r)
                dtcUi.value = dtcSession.ui
            }
        }
    }
    private val page = MutableStateFlow(VehiclePage.MAIN)
    private var started = false
    private val power = ChargePowerAverager()

    private data class Extra(
        val cells: CellBlockState,
        val dtc: com.smsoft.carnavigationhelper.vehicle.DtcResult?,
        val check: CellCheckState,
        val tab: VehicleTab,
        val page: VehiclePage,
        val paused: Boolean,
        val parkedIdle: Boolean,
        val dtcUi: DtcUi,
    )

    private val extra = combine(
        combine(link.cellBlock, link.dtc, link.cellCheck) { c, d, k -> Triple(c, d, k) },
        combine(tab, page, link.pollingParked, link.standstillParked, dtcUi) { t, p, z, s, u -> listOf(t, p, z, s, u) },
    ) { a, b -> Extra(a.first, a.second, a.third, b[0] as VehicleTab, b[1] as VehiclePage, b[2] as Boolean, b[3] as Boolean, b[4] as DtcUi) }

    val state: StateFlow<VehicleUiState> = combine(
        head, link.deviceInfo, link.signals, extra, redraw,
    ) { h, info, signals, x, _ ->
        val control = link.mock
        val now = clock.nowMs()
        val displays = VehicleUiModel.displays(signals, h.status, now)
        val awakeByData = VehicleUiModel.carAwakeByData(signals, now)
        // The block of the last chunk, kept while the next one is on its way (no blanking between chunks)
        val block = hold.update(x.cells, x.check)
        power.add(now, displays[SignalIds.CHARGE_POWER]?.value)
        val charge = VehicleUiModel.charge(displays, power.mean(now), evPreferences.batteryKwh.value)
        // The time of the last complete check, from the clock stamp of its block (it survives leaving the screen)
        val checkedAt = block?.takeIf { it.complete }?.let { System.currentTimeMillis() - (now - it.receivedAtMs) }
        VehicleUiState(
            source = h.source,
            showMock = h.showMock,
            connection = h.connection,
            issue = h.issue,
            status = h.status,
            deviceInfo = info,
            signals = displays,
            cellBlock = x.cells,
            dtc = x.dtc,
            mockPanel = control?.let { MockPanel(it.scenarios, it.selection.value) },
            tab = x.tab,
            page = x.page,
            check = CheckUi(
                state = x.check,
                checkedAtWallMs = checkedAt,
                canCheck = VehicleUiModel.canCheck(h.connection, info, h.status, x.check, awakeByData),
                unsupported = h.connection == LinkState.CONNECTED && info != null && !info.hasCellBlock,
                partialCells = CellCheckView.partialCells(block, x.check),
            ),
            cells = block?.let { CellStats.of(it.cellMv) },
            cellMv = block?.cellMv,
            dtcUi = x.dtcUi,
            charge = charge,
            paused = x.paused,
            parkedIdle = x.parkedIdle,
            awakeByData = awakeByData,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), VehicleUiState())

    // The screen shows live data only while it is in front (no foreground service yet)
    // Entering the screen asks the adapter to poll the car, leaving it (or closing the car) withdraws the wish
    fun start() {
        started = true
        link.connect()
        link.wantPolling(VehiclePollingGuard.OWNER_SCREEN, VehicleUiModel.wishFor(tab.value))
    }

    fun stop() {
        started = false
        link.cancelCheck()
        stopDtcRead()
        link.wantPolling(VehiclePollingGuard.OWNER_SCREEN, null)
        link.disconnect()
    }

    fun selectTab(t: VehicleTab) {
        if (tab.value != t && t != VehicleTab.BATTERY) link.cancelCheck()
        tab.value = t
        page.value = VehiclePage.MAIN
        if (started) link.wantPolling(VehiclePollingGuard.OWNER_SCREEN, VehicleUiModel.wishFor(t))
    }

    fun openPage(p: VehiclePage) {
        page.value = p
    }

    /**
     * Back inside the Battery tab (the arrow of a page, the back key): a running cell check is stopped first (no further chunk is
     * asked, the cells read so far stay as a partial result); true when a page was closed.
     */
    fun closePage(): Boolean {
        if (CellCheckView.backStopsCheck(link.cellCheck.value)) link.cancelCheck()
        if (page.value == VehiclePage.MAIN) return false
        page.value = VehiclePage.MAIN
        return true
    }

    fun checkCells() = link.checkCells()
    fun resume() = link.resumePolling()
    /**
     * Reads the fault codes of control unit [ecu]. A read of another unit that is still waiting is stopped (its answer is ignored),
     * the same unit is not asked twice while it waits.
     */
    fun requestDtc(ecu: Int) {
        val superseding = dtcSession.ui.waiting
        val id = dtcSession.request(ecu) ?: return
        dtcUi.value = dtcSession.ui
        // The link queues the request until the adapter's spacing after the last one that ended has passed: the wait for the answer starts then. A request that
        // supersedes a read that still waits goes at once (the adapter cancels the old one itself)
        val now = clock.nowMs()
        val sendAt = DtcSession.sendAt(lastDtcSendMs, now, superseding)
        lastDtcSendMs = sendAt
        dtcTimeout?.cancel()
        dtcTimeout = viewModelScope.launch {
            delay(DtcSession.TIMEOUT_MS + (sendAt - now))
            dtcSession.onTimeout(id)
            dtcUi.value = dtcSession.ui
        }
    }

    private fun stopDtcRead() {
        dtcTimeout?.cancel()
        dtcTimeout = null
        // A read that is still waiting runs on the adapter: it is stopped there too
        if (dtcSession.ui.waiting) link.stopAdapterJob()
        dtcSession.abandon()
        dtcUi.value = dtcSession.ui
    }

    fun selectScenario(id: Int, speed: Int) {
        link.mock?.select(id, speed)
        nudge.value++
    }
}
