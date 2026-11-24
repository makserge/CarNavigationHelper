package com.smsoft.carnavigationhelper.vehicle.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.smsoft.carnavigationhelper.vehicle.AdapterChoice
import com.smsoft.carnavigationhelper.vehicle.AdapterStatus
import com.smsoft.carnavigationhelper.vehicle.CellBlockState
import com.smsoft.carnavigationhelper.vehicle.DeviceInfo
import com.smsoft.carnavigationhelper.vehicle.LinkIssue
import com.smsoft.carnavigationhelper.vehicle.LinkState
import com.smsoft.carnavigationhelper.vehicle.MockSelection
import com.smsoft.carnavigationhelper.vehicle.ScenarioInfo
import com.smsoft.carnavigationhelper.vehicle.SignalCatalogue
import com.smsoft.carnavigationhelper.vehicle.SignalDisplay
import com.smsoft.carnavigationhelper.vehicle.SignalFormat
import com.smsoft.carnavigationhelper.vehicle.SignalState
import com.smsoft.carnavigationhelper.vehicle.VehicleClock
import com.smsoft.carnavigationhelper.vehicle.VehicleLink
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

data class MockPanel(val scenarios: List<ScenarioInfo>, val selection: MockSelection)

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
    val mockPanel: MockPanel? = null,
)

// Pure: the display model of every catalogue signal at one moment (unit-tested)
object VehicleUiModel {
    // The display of one signal. The very first frame of the screen uses the empty initial state (the view model has not
    // combined its sources yet), so a missing id is "no value", never an exception (it crashed the dashboard on open)
    fun display(signals: Map<Int, SignalDisplay>, id: Int): SignalDisplay =
        signals[id] ?: SignalDisplay(id, null, "", com.smsoft.carnavigationhelper.vehicle.Freshness.UNAVAILABLE,
            com.smsoft.carnavigationhelper.vehicle.AgeText.Unknown, false)

    fun displays(signals: Map<Int, SignalState>, status: AdapterStatus?, nowMs: Long): Map<Int, SignalDisplay> {
        val profile = status?.pollProfile
        return SignalCatalogue.all.associate { def ->
            def.id to SignalFormat.display(def, signals[def.id], nowMs, profile)
        }
    }
}

@HiltViewModel
class VehicleViewModel @Inject constructor(
    private val link: VehicleLink,
    private val clock: VehicleClock,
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

    val state: StateFlow<VehicleUiState> = combine(
        head, link.deviceInfo, link.signals, link.cellBlock, redraw,
    ) { h, info, signals, cells, _ ->
        val control = link.mock
        VehicleUiState(
            source = h.source,
            showMock = h.showMock,
            connection = h.connection,
            issue = h.issue,
            status = h.status,
            deviceInfo = info,
            signals = VehicleUiModel.displays(signals, h.status, clock.nowMs()),
            cellBlock = cells,
            mockPanel = control?.let { MockPanel(it.scenarios, it.selection.value) },
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), VehicleUiState())

    // The screen shows live data only while it is in front (no foreground service yet)
    fun start() = link.connect()
    fun stop() = link.disconnect()
    fun requestCellBlock() = link.requestCellBlock()

    fun selectScenario(id: Int, speed: Int) {
        link.mock?.select(id, speed)
        nudge.value++
    }
}
