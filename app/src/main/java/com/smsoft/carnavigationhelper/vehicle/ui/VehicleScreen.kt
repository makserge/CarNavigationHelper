package com.smsoft.carnavigationhelper.vehicle.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import com.smsoft.carnavigationhelper.ui.composable.fixedSp
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.ui.composable.ActionButtons
import com.smsoft.carnavigationhelper.ui.composable.ChoiceChips
import com.smsoft.carnavigationhelper.ui.composable.RadioGroup
import com.smsoft.carnavigationhelper.ui.composable.RadioRow
import com.smsoft.carnavigationhelper.ui.composable.SettingsButton
import com.smsoft.carnavigationhelper.ui.composable.SettingsDimens
import com.smsoft.carnavigationhelper.ui.composable.SettingsHeader
import com.smsoft.carnavigationhelper.ui.composable.SettingsTone
import com.smsoft.carnavigationhelper.ui.composable.StatusLine
import com.smsoft.carnavigationhelper.ui.composable.isWideSettings
import com.smsoft.carnavigationhelper.vehicle.ControlCommand
import com.smsoft.carnavigationhelper.vehicle.LinkProblem
import com.smsoft.carnavigationhelper.vehicle.LinkState
import com.smsoft.carnavigationhelper.vehicle.SignalDisplay
import com.smsoft.carnavigationhelper.vehicle.SignalIds
import com.smsoft.carnavigationhelper.vehicle.ble.BlePermissions

private val MockOrange = Color(0xFFFF9800)

// The vehicle screen. Car (wide): a rail with Back + "Vehicle" and the rows Car / Charge / Battery, the tab at the right.
// Phone: a Back + title row, a tab row, the tab below. Inside the Battery tab two pages open (Cells, Fault codes): the rail stays
// and Battery stays selected; Back (the arrow of the page or the system gesture) goes one step back.
// Large type for the car, stale values dimmed with their age, a MOCK banner and watermark while the data is simulated
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VehicleScreen(onBack: () -> Unit) {
    // The colours and type of the settings pages, not the plain Material defaults
    com.smsoft.carnavigationhelper.ui.screen.settings.SettingsTheme { VehicleScreenBody(onBack) }
}

@Composable
private fun VehicleScreenBody(onBack: () -> Unit) {
    val viewModel: VehicleViewModel = hiltViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()

    // Live data only while the screen is in front: connect on start, disconnect on stop
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) viewModel.start()
            if (event == Lifecycle.Event.ON_STOP) viewModel.stop()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.stop()
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        viewModel.start()
    }
    val onAllowBluetooth = { permissionLauncher.launch(BlePermissions.forConnect(Build.VERSION.SDK_INT).toTypedArray()); Unit }

    // Back stops a running cell check (also on the main page) and closes an open page
    BackHandler(enabled = CellCheckView.backConsumed(state.page != VehiclePage.MAIN, state.check.state)) { viewModel.closePage() }

    val wide = isWideSettings()
    // The stats sheet of a tapped tile value
    var statsRequest by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<StatsRequest?>(null) }
    statsRequest?.let { SignalStatsDialog(it, onDismiss = { statsRequest = null }) }
    val content: @Composable () -> Unit = {
        Box(Modifier.fillMaxSize()) {
            androidx.compose.runtime.CompositionLocalProvider(
                LocalSignalStats provides { label: String, ids: List<Int> -> statsRequest = StatsRequest(label, ids) },
            ) {
                VehicleContent(state, viewModel, wide, onAllowBluetooth)
            }
            if (state.showMock) {
                // Diagonal watermark over the content, it does not take touches
                Text(
                    text = stringResource(R.string.vehicle_mock_watermark),
                    modifier = Modifier.align(Alignment.Center).rotate(-25f).alpha(0.12f),
                    fontSize = 64.sp,
                    fontWeight = FontWeight.Black,
                    color = MockOrange,
                )
            }
        }
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        if (wide) {
            Row(Modifier.fillMaxSize().safeDrawingPadding()) {
                Rail(state, onBack, viewModel::selectTab)
                Box(Modifier.weight(1f).fillMaxHeight()) { content() }
            }
        } else {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                PhoneHeader(onBack)
                TabRow(state.tab, viewModel::selectTab)
                Box(Modifier.weight(1f)) { content() }
            }
        }
    }
}

@Composable
private fun BackIcon(onBack: () -> Unit) {
    IconButton(modifier = Modifier.size(SettingsDimens.RowMin), onClick = onBack) {
        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
    }
}

private fun tabLabel(t: VehicleTab): Int = when (t) {
    VehicleTab.CAR -> R.string.vehicle_tab_car
    VehicleTab.CHARGE -> R.string.vehicle_tab_charge
    VehicleTab.BATTERY -> R.string.vehicle_tab_battery
}

// Car: 184 dp rail, surfaceContainerLowest, 56 dp rows, the selected row is a primary pill
@Composable
private fun Rail(state: VehicleUiState, onBack: () -> Unit, onTab: (VehicleTab) -> Unit) {
    val selected = state.tab
    Column(
        Modifier.width(184.dp).fillMaxHeight().background(MaterialTheme.colorScheme.surfaceContainerLowest).padding(horizontal = 8.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BackIcon(onBack)
            Text(stringResource(R.string.vehicle_title_short), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        for (t in VehicleTab.entries) TabPill(t, t == selected, Modifier.fillMaxWidth(), onTab)
        // The connection status stands at the foot of the rail (at most 5 lines of 18 sp), on every tab: it no longer takes room in the content
        Spacer(Modifier.weight(1f))
        RailStatus(state)
    }
}

@Composable
private fun TabPill(t: VehicleTab, selected: Boolean, modifier: Modifier, onTab: (VehicleTab) -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier
            .height(SettingsDimens.RowMin)
            .clip(shape)
            .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent)
            .clickable(role = Role.Tab) { onTab(t) }
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            stringResource(tabLabel(t)),
            style = MaterialTheme.typography.titleMedium,
            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PhoneHeader(onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(SettingsDimens.RowMin).padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        BackIcon(onBack)
        Text(stringResource(R.string.vehicle_title_short), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun TabRow(selected: VehicleTab, onTab: (VehicleTab) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for (t in VehicleTab.entries) TabPill(t, t == selected, Modifier.weight(1f), onTab)
    }
}

// The status of the connection in the rail (wide): link state (2 lines at most), adapter state (2), car state (1). All 18 sp with fixed 24 dp lines,
// so the block is at most 5 x 24 dp = 120 dp whatever the language (the rail has 180 dp free below the pills)
@Composable
private fun RailStatus(state: VehicleUiState) {
    val status = state.status
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 8.dp)) {
        Text(
            linkStateText(state.connection),
            fontSize = fixedSp(18f), lineHeight = fixedSp(24f), fontWeight = FontWeight.SemiBold,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        if (status != null) {
            Text(
                adapterStateText(VehicleUiModel.shownAdapterState(status, state.awakeByData)),
                fontSize = fixedSp(18f), lineHeight = fixedSp(24f), color = muted, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Text(
                carStateText(VehicleUiModel.shownCarState(status, state.awakeByData)),
                fontSize = fixedSp(18f), lineHeight = fixedSp(24f), color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// Phone: the status as one fixed 28 dp line "link · adapter · car"
@Composable
private fun StatusOneLine(state: VehicleUiState) {
    val status = state.status
    val link = linkStateText(state.connection)
    val line = if (status == null) link else stringResource(
        R.string.vehicle_status_short, link,
        adapterStateText(VehicleUiModel.shownAdapterState(status, state.awakeByData)),
        carStateText(VehicleUiModel.shownCarState(status, state.awakeByData)),
    )
    Box(Modifier.fillMaxWidth().height(28.dp), contentAlignment = Alignment.CenterStart) {
        Text(line, fontSize = fixedSp(20f), lineHeight = fixedSp(28f), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// The tab (or page) at the right of the rail. A page of the Battery tab replaces the tab; the rail row Battery stays selected.
// Fit (screen fit review 2026-12-14): the height of this box is MEASURED (BoxWithConstraints, pixels); the problems are ONE fixed line, the paused state
// ONE 56 dp row, and VehicleFit.pick takes the first of three density levels whose body fits the rest. Scrolling stays as the last resort, with a fade
// and a chevron while more follows. The padding is INSIDE the scrolling column (nothing is cut 24 dp above the screen edge any more)
@Composable
private fun VehicleContent(state: VehicleUiState, vm: VehicleViewModel, wide: Boolean, onAllowBluetooth: () -> Unit) {
    val noAdapter = state.issue?.problem == LinkProblem.NOT_PAIRED
    val shownError = state.shownLastError
    val issueStr = state.issue?.let { issueText(it) }
    val errorStr = if (state.status != null && shownError != 0) {
        stringResource(R.string.vehicle_last_error, errorCodeText(shownError), "0x%04X".format(shownError))
    } else null
    val problemText = listOfNotNull(issueStr, errorStr).joinToString(" · ")
    val permissionMissing = state.issue?.problem == LinkProblem.PERMISSION_MISSING
    val problem = when {
        problemText.isEmpty() -> ProblemBlock.NONE
        wide && permissionMissing -> ProblemBlock.WITH_BUTTON
        else -> ProblemBlock.LINE
    }
    val showPaused = !noAdapter && (state.parkedIdle || state.paused)
    val fitTab: FitTab? = when {
        state.tab == VehicleTab.BATTERY && state.page == VehiclePage.CELLS -> FitTab.CELLS
        state.tab == VehicleTab.BATTERY && state.page == VehiclePage.FAULTS -> null
        state.tab == VehicleTab.BATTERY -> FitTab.BATTERY
        state.tab == VehicleTab.CHARGE -> FitTab.CHARGE
        else -> FitTab.CAR
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val pxPerDp = LocalDensity.current.density
        val mockPx = if (state.showMock) VehicleFit.px(MOCK_BANNER_DP + VehicleFit.GAP, pxPerDp) else 0
        val availPx = constraints.maxHeight - 2 * VehicleFit.px(VehicleFit.CONTENT_PAD, pxPerDp) - VehicleFit.problemPx(problem, pxPerDp) - mockPx
        val fit = when {
            noAdapter -> Fit(TileDensity.NORMAL, false)
            fitTab == null -> Fit(TileDensity.NORMAL, true)
            else -> VehicleFit.pick(fitTab, wide, availPx, pxPerDp, showPaused)
        }
        // Fill the viewport: the free height under the fitted body is shared by the tile / card rows (no empty strip at the bottom)
        val extraPx = if (noAdapter || fitTab == null || fit.scrolls) 0 else VehicleFit.extraPerRowPx(fitTab, wide, fit.density, availPx, pxPerDp, showPaused)
        val extraDp = (extraPx / pxPerDp).dp
        val scroll = rememberScrollState()
        val pad = if (wide) Modifier.padding(start = 16.dp, end = 16.dp, top = VehicleFit.CONTENT_PAD.dp, bottom = VehicleFit.CONTENT_PAD.dp)
        else Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
        androidx.compose.runtime.CompositionLocalProvider(LocalTileDensity provides fit.density, LocalTileExtra provides extraDp) {
            Column(Modifier.fillMaxSize().verticalScroll(scroll).then(pad), verticalArrangement = Arrangement.spacedBy(VehicleDimens.Gap)) {
                if (state.showMock) MockBanner()
                // Phone: the status line stays on the Car tab; on the others it appears only when something is wrong
                if (!wide && (state.tab == VehicleTab.CAR || state.connection != LinkState.CONNECTED || state.issue != null || state.shownLastError != 0)) {
                    StatusOneLine(state)
                }
                if (problem != ProblemBlock.NONE) ProblemLine(problemText, problem == ProblemBlock.WITH_BUTTON, onAllowBluetooth)
                if (!wide && permissionMissing) {
                    ActionButtons { SettingsButton(text = stringResource(R.string.vehicle_allow_bluetooth), onClick = onAllowBluetooth, primary = true) }
                }
                if (noAdapter) return@Column
                // Polling silenced (parked dead-man, 12 V, lock gate, no answer, screen off): never silently stale data, one 56 dp row with the Resume button
                // 10w: on the Battery tab the row goes UNDER the body: it appearing must not move the Check / Fault codes buttons under the finger
                val pausedAtEnd = state.tab == VehicleTab.BATTERY
                if (showPaused && !pausedAtEnd) PausedRow(state, wide, vm::resume)
                when {
                    state.tab == VehicleTab.BATTERY && state.page == VehiclePage.CELLS -> CellsPage(state, vm, wide)
                    state.tab == VehicleTab.BATTERY && state.page == VehiclePage.FAULTS -> FaultsPage(state, vm)
                    state.tab == VehicleTab.BATTERY -> BatteryTab(state, vm, wide)
                    state.tab == VehicleTab.CHARGE -> ChargeTab(state, vm, wide)
                    else -> CarTab(state, wide)
                }
                if (showPaused && pausedAtEnd) PausedRow(state, wide, vm::resume)
                state.mockPanel?.let { panel ->
                    ScenarioPicker(
                        panel.scenarios.map { it.id to it.name },
                        panel.selection.scenarioId,
                        panel.selection.speed,
                        onSelect = vm::selectScenario,
                    )
                }
                // The phone has room for a trailing spacer
                if (!wide) Spacer(Modifier.height(16.dp))
            }
        }
        ScrollHints(scroll)
    }
}

// Approximate height of the MOCK banner (debug data source), used only to leave it its room in the fit
private const val MOCK_BANNER_DP = 56

// A soft fade at the bottom (and top) edge while more content follows, with a down chevron at the bottom: a half row reads as "more below", not as a cut card
@Composable
private fun BoxScope.ScrollHints(scroll: ScrollState) {
    val bg = MaterialTheme.colorScheme.background
    if (scroll.canScrollBackward) {
        Box(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().height(24.dp)
                .background(Brush.verticalGradient(listOf(bg, Color.Transparent))),
        )
    }
    if (scroll.canScrollForward) {
        Box(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(40.dp)
                .background(Brush.verticalGradient(listOf(Color.Transparent, bg))),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Icon(Icons.Default.KeyboardArrowDown, contentDescription = null, modifier = Modifier.size(SettingsDimens.Icon), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun MockBanner() {
    Surface(color = MockOrange, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Text(
            stringResource(R.string.vehicle_mock_banner),
            modifier = Modifier.padding(12.dp),
            color = Color.Black,
            fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.titleMedium,
        )
    }
}

// Problems (issue, last error) as ONE fixed line of 28 dp: warning icon, text with an ellipsis, the whole line tappable for the full text. With
// [withButton] (wide, Bluetooth permission missing) the line is 56 dp high and the button stands at its right end
@Composable
private fun ProblemLine(text: String, withButton: Boolean, onAllowBluetooth: () -> Unit) {
    var showFull by remember { mutableStateOf(false) }
    val err = MaterialTheme.colorScheme.error
    Row(
        Modifier.fillMaxWidth().height(if (withButton) 56.dp else 28.dp).clickable(role = Role.Button) { showFull = true },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Warning, contentDescription = null, tint = err, modifier = Modifier.padding(end = 8.dp).size(24.dp))
        Text(text, Modifier.weight(1f), color = err, fontSize = fixedSp(18f), lineHeight = fixedSp(28f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (withButton) {
            Spacer(Modifier.width(12.dp))
            SettingsButton(text = stringResource(R.string.vehicle_allow_bluetooth), onClick = onAllowBluetooth, primary = true)
        }
    }
    if (showFull) {
        AlertDialog(
            onDismissRequest = { showFull = false },
            confirmButton = { TextButton(onClick = { showFull = false }) { Text(stringResource(android.R.string.ok)) } },
            text = { Text(text.replace(" · ", "\n")) },
        )
    }
}

// Polling silenced: ONE 56 dp row (icon, text up to two lines, the Resume button at the right). The lock / 12 V reason has its own text and "Retry";
// the Charge tab says "Tap to refresh" (a view for a person in the car: it polls for the 30 s of the parked rule after a touch, then pauses)
@Composable
private fun PausedRow(state: VehicleUiState, wide: Boolean, onResume: () -> Unit) {
    val locked = state.lockedOrAsleep
    val text = stringResource(
        when {
            locked -> R.string.vehicle_paused_locked
            state.parkedIdle -> R.string.vehicle_paused_parked
            else -> R.string.vehicle_paused
        },
    )
    val label = stringResource(
        when {
            locked -> R.string.vehicle_retry
            state.tab == VehicleTab.CHARGE -> R.string.vehicle_tap_refresh
            else -> R.string.vehicle_resume
        },
    )
    Row(
        Modifier.fillMaxWidth().then(if (wide) Modifier.height(SettingsDimens.RowMin) else Modifier.heightIn(min = SettingsDimens.RowMin)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary, modifier = Modifier.padding(end = 8.dp).size(24.dp))
        Text(
            text, Modifier.weight(1f).padding(end = 12.dp), color = MaterialTheme.colorScheme.tertiary,
            fontSize = fixedSp(18f), lineHeight = fixedSp(24f), maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        SettingsButton(text = label, onClick = onResume, primary = true)
    }
}

// The Car tab: the dashboard tiles of the earlier versions (the cells now live on the Battery tab)
@Composable
private fun CarTab(state: VehicleUiState, wide: Boolean) {
    fun d(id: Int): SignalDisplay = VehicleUiModel.display(state.signals, id)
    val gap = VehicleDimens.Gap
    val spec = TileSpecs.forGrid(TileGrid.CAR, wide, LocalTileDensity.current)
    // [decimals]: the one text for this tile on the web page and in the app (tab audit 2026-12-10, 3.4); null = the catalogue's own
    // [floor]: a counter (odometer), never shown before it is reached; several ids are joined as "lo–hi"
    fun tile(label: Int, vararg ids: Int, decimals: Int? = null, floor: Boolean = false): @Composable (Modifier) -> Unit = { m ->
        val parts = ids.map { d(it) }
        val text = parts.map { p ->
            when {
                decimals != null && p.value != null -> if (floor) fmtFloor(p.value, decimals) else fmt(p.value, decimals)
                else -> p.text
            }
        }.let { l -> if (l.any { it == null }) null else l.joinToString("–") }
        StatTile(
            label = stringResource(label),
            value = text,
            unit = if (text == null) "" else parts.first().unit,
            modifier = m,
            inputs = parts,
            spec = spec,
        )
    }
    // The same tiles in the same order as the Car tab of the adapter's web page (VehicleTabTiles.CAR)
    val tiles = listOf(
        tile(R.string.vehicle_tile_soc_display, SignalIds.SOC_DISPLAY, decimals = 1),
        tile(R.string.vehicle_tile_soc_real, SignalIds.SOC_BMS, decimals = 1),
        tile(R.string.vehicle_tile_hv_power, SignalIds.HV_POWER, decimals = 1),
        tile(R.string.vehicle_tile_charge_power, SignalIds.CHARGE_POWER, decimals = 1),
        tile(R.string.vehicle_tile_battery_temp, SignalIds.HV_TEMP_MIN, SignalIds.HV_TEMP_MAX, decimals = 1),
        tile(R.string.vehicle_tile_v12, SignalIds.V12_CAR, decimals = 2),
        tile(R.string.vehicle_tile_v12_soc, SignalIds.V12_SOC_EST, decimals = 0),
        tile(R.string.vehicle_tile_speed, SignalIds.SPEED, decimals = 0),
        tile(R.string.vehicle_tile_outside_temp, SignalIds.OUTSIDE_TEMP, decimals = 1),
        tile(R.string.vehicle_tile_odometer, SignalIds.ODOMETER, decimals = 0, floor = true),
        tile(R.string.vehicle_tile_range, SignalIds.RANGE_REMAINING, decimals = 0),
    )
    // Wide (the car): 3 tiles per row, 4 rows, no scrolling; phone: 2 per row
    val perRow = CarTabLayout.columns(wide)
    for (chunk in tiles.chunked(perRow)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
            for (t in chunk) t(Modifier.weight(1f))
            repeat(perRow - chunk.size) { Spacer(Modifier.weight(1f).height(spec.heightDp.dp + LocalTileExtra.current)) }
        }
    }
}

// The Fault codes page of the Battery tab: Back + title, then the existing read-only section
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FaultsPage(state: VehicleUiState, vm: VehicleViewModel) {
    Row(Modifier.fillMaxWidth().height(SettingsDimens.RowMin), verticalAlignment = Alignment.CenterVertically) {
        BackIcon { vm.closePage() }
        Text(stringResource(R.string.vehicle_dtc_title), style = MaterialTheme.typography.titleLarge)
    }
    DtcSection(state.dtcUi, onRead = vm::requestDtc)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DtcSection(ui: DtcUi, onRead: (Int) -> Unit) {
    val result = ui.result
    val names = listOf(R.string.vehicle_dtc_ecu_bms, R.string.vehicle_dtc_ecu_cluster, R.string.vehicle_dtc_ecu_710)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ActionButtons {
            names.forEachIndexed { ecu, name ->
                // The selected unit is the filled button
                SettingsButton(text = stringResource(name), onClick = { onRead(ecu) }, primary = ui.selected == ecu)
            }
        }
        if (ui.waiting) {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
                Text(stringResource(R.string.vehicle_dtc_waiting), style = MaterialTheme.typography.bodyLarge)
            }
        } else if ((ui.busy || ui.noAnswer) && ui.selected != null) {
            Text(
                stringResource(R.string.vehicle_dtc_busy, stringResource(names[ui.selected])),
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyLarge,
            )
        } else if (result == null) {
            Text(stringResource(R.string.vehicle_dtc_hint), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // 10v: the result of the unit that was read before stays under the wait / "busy" line of the newly selected one
        if (result != null) {
            val ecuName = stringResource(names[result.ecu])
            when {
                !result.ok -> Text(
                    stringResource(R.string.vehicle_dtc_failed, ecuName, "%02X".format(result.nrc)),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyLarge,
                )
                result.records.isEmpty() -> Text(stringResource(R.string.vehicle_dtc_none, ecuName), style = MaterialTheme.typography.bodyLarge)
                else -> {
                    Text(stringResource(R.string.vehicle_dtc_count, ecuName, result.records.size), style = MaterialTheme.typography.bodyLarge)
                    // Groups as on the web page: failing now first, then the stored ones
                    val (activeRecords, storedRecords) = DtcGroups.split(result.records)
                    val ordered = activeRecords + storedRecords
                    val firstStored = activeRecords.size
                    for ((idx, r) in ordered.withIndex()) {
                        if (idx == 0 && activeRecords.isNotEmpty()) {
                            Text(stringResource(R.string.vehicle_dtc_active, activeRecords.size), style = MaterialTheme.typography.titleMedium)
                        }
                        if (idx == firstStored && storedRecords.isNotEmpty()) {
                            Text(stringResource(R.string.vehicle_dtc_stored, storedRecords.size), style = MaterialTheme.typography.titleMedium)
                        }
                        val flags = listOfNotNull(
                            if (r.confirmed) stringResource(R.string.vehicle_dtc_confirmed) else null,
                            if (r.pending) stringResource(R.string.vehicle_dtc_pending) else null,
                            if (r.warning) stringResource(R.string.vehicle_dtc_warning) else null,
                        ).joinToString(", ")
                        val de = java.util.Locale.getDefault().language == "de"
                        val d = com.smsoft.carnavigationhelper.vehicle.DtcDescriber.describe(result.ecu, r.code, de)
                        Column {
                            Text("${d.sae}  (${r.code})  $flags", fontFamily = FontFamily.Monospace, fontSize = 15.sp)
                            val text = listOfNotNull(d.known, d.failureType).joinToString(" – ")
                            Text(
                                text.ifEmpty { stringResource(R.string.vehicle_dtc_unknown) },
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScenarioPicker(
    scenarios: List<Pair<Int, String>>,
    selectedId: Int,
    speed: Int,
    onSelect: (id: Int, speed: Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsHeader(stringResource(R.string.vehicle_scenario_title))
        RadioGroup {
            for ((id, name) in scenarios) {
                RadioRow(text = name.replace('_', ' '), selected = id == selectedId, onClick = { onSelect(id, speed) })
            }
        }
        SettingsHeader(stringResource(R.string.vehicle_scenario_speed))
        val speeds = ControlCommand.VALID_SPEEDS.sorted()
        val speedLabels = speeds.associateWith { stringResource(R.string.vehicle_scenario_speed_value, it) }
        ChoiceChips(
            options = speeds,
            selected = speed,
            label = { speedLabels[it].orEmpty() },
            onSelect = { onSelect(selectedId, it) },
        )
    }
}
