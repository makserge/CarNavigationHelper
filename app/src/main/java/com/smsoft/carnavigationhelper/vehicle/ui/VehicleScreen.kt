package com.smsoft.carnavigationhelper.vehicle.ui

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.vehicle.AgeText
import com.smsoft.carnavigationhelper.vehicle.CellBlockState
import com.smsoft.carnavigationhelper.vehicle.ControlCommand
import com.smsoft.carnavigationhelper.vehicle.Freshness
import com.smsoft.carnavigationhelper.vehicle.LinkProblem
import com.smsoft.carnavigationhelper.vehicle.SignalDisplay
import com.smsoft.carnavigationhelper.vehicle.SignalIds
import com.smsoft.carnavigationhelper.vehicle.ble.BlePermissions

private val MockOrange = Color(0xFFFF9800)

// The vehicle dashboard: large type for the car, stale values greyed with their age, a MOCK banner and watermark while
// the data is simulated, the connection line with the last adapter error, a scenario picker for the mock
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VehicleScreen(onBack: () -> Unit) {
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

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.vehicle_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(Modifier.padding(innerPadding).fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (state.showMock) MockBanner()
                StatusLine(state, onAllowBluetooth = {
                    permissionLauncher.launch(BlePermissions.forConnect(Build.VERSION.SDK_INT).toTypedArray())
                })
                Dashboard(state, onCells = viewModel::requestCellBlock)
                CellBlockSection(state.cellBlock)
                state.mockPanel?.let { panel ->
                    ScenarioPicker(
                        panel.scenarios.map { it.id to it.name },
                        panel.selection.scenarioId,
                        panel.selection.speed,
                        onSelect = viewModel::selectScenario,
                    )
                }
                Spacer(Modifier.height(24.dp))
            }
            if (state.showMock) {
                // Diagonal watermark over the dashboard, it does not take touches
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

@Composable
private fun StatusLine(state: VehicleUiState, onAllowBluetooth: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val status = state.status
        val link = linkStateText(state.connection)
        val line = if (status == null) link else stringResource(
            R.string.vehicle_status_line, link, adapterStateText(status.adapterStateRaw), carStateText(status.carStateRaw),
        )
        Text(line, style = MaterialTheme.typography.titleMedium)
        state.issue?.let {
            Text(issueText(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyLarge)
            if (it.problem == LinkProblem.PERMISSION_MISSING) {
                Button(onClick = onAllowBluetooth) { Text(stringResource(R.string.vehicle_allow_bluetooth)) }
            }
        }
        if (status != null && status.lastError != 0) {
            Text(
                stringResource(R.string.vehicle_last_error, errorCodeText(status.lastError), "0x%04X".format(status.lastError)),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyLarge,
            )
        }
    }
}

@Composable
private fun Dashboard(state: VehicleUiState, onCells: () -> Unit) {
    // A signal that has no record yet (no data from the adapter) is shown as unavailable instead of crashing the page
    fun d(id: Int): SignalDisplay = VehicleUiModel.display(state.signals, id)
    TileRow(
        Tile(R.string.vehicle_tile_soc_display, listOf(d(SignalIds.SOC_DISPLAY))),
        Tile(R.string.vehicle_tile_soc_real, listOf(d(SignalIds.SOC_BMS))),
    )
    TileRow(
        Tile(R.string.vehicle_tile_hv_power, listOf(d(SignalIds.HV_POWER))),
        Tile(R.string.vehicle_tile_battery_temp, listOf(d(SignalIds.HV_TEMP_MIN), d(SignalIds.HV_TEMP_MAX))),
    )
    TileRow(
        Tile(
            R.string.vehicle_tile_cell_voltage,
            listOf(d(SignalIds.CELL_V_MIN), d(SignalIds.CELL_V_MAX), d(SignalIds.CELL_V_DELTA)),
            hint = R.string.vehicle_cells_tap,
            onClick = onCells,
        ),
    )
    TileRow(
        Tile(R.string.vehicle_tile_v12, listOf(d(SignalIds.V12_CAR))),
        Tile(R.string.vehicle_tile_v12_soc, listOf(d(SignalIds.V12_SOC_EST))),
    )
    TileRow(
        Tile(R.string.vehicle_tile_speed, listOf(d(SignalIds.SPEED))),
        Tile(R.string.vehicle_tile_outside_temp, listOf(d(SignalIds.OUTSIDE_TEMP))),
    )
    TileRow(
        Tile(R.string.vehicle_tile_odometer, listOf(d(SignalIds.ODOMETER))),
        Tile(R.string.vehicle_tile_range, listOf(d(SignalIds.RANGE_REMAINING))),
    )
    TileRow(
        Tile(R.string.vehicle_tile_charge_state, listOf(d(SignalIds.CHARGE_STATE)), isChargeState = true),
        Tile(R.string.vehicle_tile_charge_power, listOf(d(SignalIds.CHARGE_POWER))),
    )
}

private data class Tile(
    val label: Int,
    val parts: List<SignalDisplay>,
    val hint: Int? = null,
    val onClick: (() -> Unit)? = null,
    val isChargeState: Boolean = false,
)

@Composable
private fun TileRow(vararg tiles: Tile) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        for (t in tiles) TileView(t, Modifier.weight(1f))
        // A single tile in a row fills the row
    }
}

@Composable
private fun TileView(tile: Tile, modifier: Modifier) {
    // A tile is live only if every part is live. A part that is not FRESH greys the whole tile; never show it as live
    val allFresh = tile.parts.all { it.freshness == Freshness.FRESH }
    val anyInvalid = tile.parts.any { it.freshness == Freshness.INVALID }
    val none = stringResource(R.string.vehicle_value_none)
    val value = if (tile.isChargeState) {
        val p = tile.parts.first()
        if (p.text == null) none else chargeStateText(p.text.toIntOrNull())
    } else {
        tile.parts.joinToString(" / ") { it.text ?: none }
    }
    val unit = tile.parts.first().unit
    val staleAge = tile.parts.filter { it.freshness == Freshness.STALE }.maxByOrNull { ageRank(it.age) }?.age
    val alpha = if (allFresh) 1f else 0.4f
    Surface(
        modifier = modifier.then(if (tile.onClick != null) Modifier.clickable { tile.onClick.invoke() } else Modifier),
        shape = MaterialTheme.shapes.large,
        tonalElevation = 2.dp,
    ) {
        Column(Modifier.padding(16.dp).alpha(alpha), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(tile.label), style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.Bottom) {
                Text(value, fontSize = if (tile.parts.size > 1) 34.sp else 48.sp, fontWeight = FontWeight.Bold)
                if (unit.isNotEmpty() && value != none && !tile.isChargeState) {
                    Text(" $unit", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(bottom = 6.dp))
                }
            }
            when {
                anyInvalid -> Text(stringResource(R.string.vehicle_invalid), style = MaterialTheme.typography.bodyLarge)
                staleAge != null -> Text(ageText(staleAge), style = MaterialTheme.typography.bodyLarge)
            }
            tile.hint?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

// Orders ages for "the oldest of the stale parts": unknown is the oldest
private fun ageRank(a: AgeText): Long = when (a) {
    is AgeText.Seconds -> a.n
    is AgeText.Minutes -> a.n * 60
    is AgeText.Hours -> a.n * 3600
    AgeText.Unknown -> Long.MAX_VALUE
}

@Composable
private fun CellBlockSection(cells: CellBlockState) {
    when (cells) {
        CellBlockState.Idle -> Unit
        is CellBlockState.Loading -> Text(
            stringResource(R.string.vehicle_cells_loading, cells.received, cells.total),
            style = MaterialTheme.typography.titleMedium,
        )
        CellBlockState.Failed -> Text(
            stringResource(R.string.vehicle_cells_failed),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.titleMedium,
        )
        is CellBlockState.Ready -> {
            val b = cells.block
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.vehicle_cells_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.vehicle_cells_summary, b.cellMv.size, b.minMv ?: 0, b.maxMv ?: 0, b.deltaMv ?: 0),
                    style = MaterialTheme.typography.bodyLarge,
                )
                val unread = stringResource(R.string.vehicle_cells_unread)
                // Compact list: 8 cells per line, numbered from 1
                b.cellMv.chunked(8).forEachIndexed { row, chunk ->
                    Text(
                        "%02d: ".format(row * 8 + 1) + chunk.joinToString(" ") { (it?.toString() ?: unread).padStart(4) },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 15.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun ScenarioPicker(
    scenarios: List<Pair<Int, String>>,
    selectedId: Int,
    speed: Int,
    onSelect: (id: Int, speed: Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.vehicle_scenario_title), style = MaterialTheme.typography.titleMedium)
        for ((id, name) in scenarios) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(if (id == selectedId) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                    .clickable { onSelect(id, speed) }
                    .padding(12.dp),
            ) {
                Text(name.replace('_', ' '), style = MaterialTheme.typography.titleLarge)
            }
        }
        Text(stringResource(R.string.vehicle_scenario_speed), style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (s in ControlCommand.VALID_SPEEDS.sorted()) {
                FilterChip(
                    selected = s == speed,
                    onClick = { onSelect(selectedId, s) },
                    label = { Text(stringResource(R.string.vehicle_scenario_speed_value, s)) },
                )
            }
        }
    }
}
