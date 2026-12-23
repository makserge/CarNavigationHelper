package com.smsoft.carnavigationhelper.vehicle.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.ui.composable.ActionButtons
import com.smsoft.carnavigationhelper.ui.composable.SettingsButton
import com.smsoft.carnavigationhelper.ui.composable.SettingsDimens
import com.smsoft.carnavigationhelper.ui.composable.SettingsTone
import com.smsoft.carnavigationhelper.ui.composable.StatusLine
import com.smsoft.carnavigationhelper.ui.composable.fixedSp
import com.smsoft.carnavigationhelper.ui.composable.ThickProgressBar
import com.smsoft.carnavigationhelper.vehicle.AgeText
import com.smsoft.carnavigationhelper.vehicle.CableState
import com.smsoft.carnavigationhelper.vehicle.CellCheckState
import com.smsoft.carnavigationhelper.vehicle.CellStats
import com.smsoft.carnavigationhelper.vehicle.CheckProblem
import com.smsoft.carnavigationhelper.vehicle.Freshness
import com.smsoft.carnavigationhelper.vehicle.HeatLevel
import com.smsoft.carnavigationhelper.vehicle.LinkState
import com.smsoft.carnavigationhelper.vehicle.SignalDisplay
import com.smsoft.carnavigationhelper.vehicle.SignalIds
import com.smsoft.carnavigationhelper.vehicle.TimeToFullModel
import java.util.Locale
import kotlin.math.abs

// Sizes of the Vehicle screen in the car (change spec D, design review "Car layout, condensed")
internal object VehicleDimens {
    val Gap = 8.dp

    /** Height of the three Battery cards and of one value row per density level (200 / 28 normal, 188 / 26 compact and dense). */
    fun card(d: TileDensity): Dp = if (d == TileDensity.NORMAL) 200.dp else 188.dp
    fun row(d: TileDensity): Dp = if (d == TileDensity.NORMAL) 28.dp else 26.dp
}

/** The density level the content was fitted to (VehicleContent picks it from the measured height). */
/** Extra height added to every tile row / card row so the tab fills the viewport (VehicleFit.extraPerRowPx); 0 when the tab scrolls. */
internal val LocalTileExtra = androidx.compose.runtime.compositionLocalOf { 0.dp }

internal val LocalTileDensity = androidx.compose.runtime.compositionLocalOf { TileDensity.NORMAL }

internal fun fmt(v: Double?, decimals: Int): String? = VehicleFormat.round(v, decimals)

// Counters (odometer, energy totals) are floored: a lifetime value is never shown before it is reached
internal fun fmtFloor(v: Double?, decimals: Int = 0): String? = VehicleFormat.floor(v, decimals)

private fun ageRank(a: AgeText): Long = when (a) {
    is AgeText.Seconds -> a.n
    is AgeText.Minutes -> a.n * 60
    is AgeText.Hours -> a.n * 3600
    AgeText.Unknown -> Long.MAX_VALUE
}

// One tile: three always-present lines of fixed height (TileSpec): label, value + unit (a dash when empty), reserved note line.
// Nothing wraps, nothing is taller or shorter with the data (card height review 2026-12-14). STALE: the value line only at alpha 0.55.
// The note line says why there is no value (the reason), or the age first and then the note, or the fresh note; the warning and clock
// icons stand at its start.
@Composable
internal fun StatTile(
    label: String,
    value: String?,
    modifier: Modifier = Modifier,
    unit: String = "",
    inputs: List<SignalDisplay> = emptyList(),
    spec: TileSpec = TileSpecs.PHONE,
    note: String? = null,
    warn: SettingsTone? = null,
    /** Why there is no value (Not charging, Unclear); without it a tile with inputs and no value says "No reading". */
    emptyNote: String? = null,
) {
    val stale = inputs.filter { it.freshness == Freshness.STALE }
    val dim = value != null && stale.isNotEmpty()
    val age = stale.maxByOrNull { ageRank(it.age) }?.age
    val reason = emptyNote ?: if (value == null && inputs.isNotEmpty()) stringResource(R.string.vehicle_no_reading) else null
    val warnColor = when (warn) {
        SettingsTone.Error -> MaterialTheme.colorScheme.error
        SettingsTone.Notice -> MaterialTheme.colorScheme.tertiary
        else -> null
    }
    val ageStr = if (dim && age != null) ageText(age) else null
    val noteText = TileText.noteLine(value != null, reason, note, ageStr)
    val showWarn = value != null && warnColor != null
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    // A tap on the value opens its stats sheet (min / max / mean, plot of the last hour)
    val openStats = LocalSignalStats.current
    // Signals without a unit (cell numbers) have no stats
    val statIds = inputs.map { it.id }.distinct().filter { com.smsoft.carnavigationhelper.vehicle.SignalCatalogue.byId(it)?.unit?.isNotEmpty() == true }
    val tap = if (openStats != null && statIds.isNotEmpty()) {
        Modifier.clip(RoundedCornerShape(SettingsDimens.CardRadius)).clickable(role = Role.Button) { openStats(label, statIds) }
    } else {
        Modifier
    }
    Surface(
        modifier.height(spec.heightDp.dp + LocalTileExtra.current).then(tap),
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(SettingsDimens.CardRadius),
    ) {
        BoxWithConstraints(contentAlignment = Alignment.CenterStart) {
            val inner = maxWidth.value.toDouble() - 2 * TileLayout.TILE_PAD_DP
            Column(Modifier.padding(horizontal = TileLayout.TILE_PAD_DP.dp, vertical = spec.padV.dp)) {
                Box(Modifier.fillMaxWidth().height(spec.labelDp.dp), contentAlignment = Alignment.CenterStart) {
                    Text(
                        label,
                        fontSize = fixedSp(TileSpecs.LABEL_SP.toFloat()),
                        lineHeight = fixedSp(spec.labelDp.toFloat()),
                        fontWeight = FontWeight.Medium,
                        color = muted,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(Modifier.fillMaxWidth().height(spec.valueDp.dp).alpha(if (dim) 0.55f else 1f), contentAlignment = Alignment.CenterStart) {
                    val shown = value ?: stringResource(R.string.vehicle_value_none)
                    val shownUnit = if (value != null) unit else ""
                    val step = TileText.valueStep(shown, shownUnit, inner, spec.valueSp)
                    val size = spec.valueSp * step.percent / 100f
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            shown,
                            modifier = Modifier.weight(1f, fill = false).alignByBaseline(),
                            fontSize = fixedSp(size),
                            lineHeight = fixedSp(size * TileSpecs.VALUE_LINE_FACTOR.toFloat()),
                            fontWeight = FontWeight.Bold,
                            color = if (value == null) muted else warnColor ?: MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (shownUnit.isNotEmpty()) {
                            Text(
                                " $shownUnit",
                                modifier = Modifier.alignByBaseline(),
                                fontSize = fixedSp(size * 0.6f),
                                lineHeight = fixedSp(size * 0.6f * TileSpecs.VALUE_LINE_FACTOR.toFloat()),
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Clip,
                            )
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().height(spec.noteDp.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (showWarn) {
                        Icon(Icons.Default.Warning, contentDescription = null, tint = warnColor!!, modifier = Modifier.padding(end = 4.dp).size(TileSpecs.ICON_DP.dp))
                    }
                    if (dim) {
                        Icon(Icons.Default.Schedule, contentDescription = null, tint = muted, modifier = Modifier.padding(end = 4.dp).size(TileSpecs.ICON_DP.dp))
                    }
                    Text(
                        noteText,
                        fontSize = fixedSp(TileSpecs.NOTE_SP.toFloat()),
                        lineHeight = fixedSp(spec.noteDp.toFloat()),
                        color = muted,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

// A card with a header and value rows
@Composable
internal fun ValueCard(title: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(modifier, color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(SettingsDimens.CardRadius)) {
        Column(Modifier.padding(12.dp)) {
            Text(title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary, maxLines = 1)
            Spacer(Modifier.height(4.dp))
            content()
        }
    }
}

@Composable
internal fun ValueRow(label: String, value: String?, wide: Boolean, inputs: List<SignalDisplay> = emptyList()) {
    val dim = value != null && inputs.any { it.freshness == Freshness.STALE }
    Row(
        Modifier.fillMaxWidth().height(if (wide) VehicleDimens.row(LocalTileDensity.current) else SettingsDimens.RowMin),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            label,
            modifier = Modifier.weight(1f, fill = false).padding(end = 8.dp),
            fontSize = 16.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            value ?: stringResource(R.string.vehicle_value_none),
            modifier = Modifier.alpha(if (dim) 0.55f else 1f),
            fontSize = 20.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
        )
    }
}

// A row of tiles of the given weights (a null tile leaves its place empty: the grid keeps its positions)
@Composable
private fun TileRow(weights: List<Float>, spec: TileSpec, tiles: List<(@Composable (Modifier) -> Unit)?>) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(VehicleDimens.Gap)) {
        tiles.forEachIndexed { i, t ->
            if (t != null) t(Modifier.weight(weights[i])) else Spacer(Modifier.weight(weights[i]).height(spec.heightDp.dp + LocalTileExtra.current))
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Charge tab (D.4)

@Composable
internal fun ChargeTab(state: VehicleUiState, vm: VehicleViewModel, wide: Boolean) {
    fun d(id: Int) = VehicleUiModel.display(state.signals, id)
    val c = state.charge
    val soc = d(SignalIds.SOC_DISPLAY)
    val hv = d(SignalIds.HV_CURRENT)
    val level = LocalTileDensity.current
    val spec = TileSpecs.forGrid(TileGrid.CHARGE, wide, level)
    // The three tiles of row 1 have the bigger value type on the box; the line boxes and the height stay the same
    val heroSpec = if (wide) spec.withValueSp(TileSpecs.chargeHeroSp(level)) else spec

    val socTile: @Composable (Modifier) -> Unit = { m ->
        StatTile(stringResource(R.string.vehicle_soc), soc.value?.let { fmt(it, 1) }, m, "%", listOf(soc), heroSpec)
    }
    val chargingTile: @Composable (Modifier) -> Unit = { m ->
        StatTile(
            stringResource(R.string.vehicle_charging),
            fmt(c.powerKw, 1),
            m, "kW", listOf(hv), heroSpec,
            // 0.0 kW is a read value: it says "Not charging" in the note place (not a separate status line)
            note = if (c.charging) fmt(hv.value?.let { abs(it) }, 1)?.let { "$it A" } else stringResource(R.string.vehicle_not_charging),
        )
    }
    val fullTile: @Composable (Modifier) -> Unit = { m ->
        val t = c.timeToFullMin?.let { TimeToFullModel.text(it) }
        StatTile(
            stringResource(R.string.vehicle_full), t?.first, m,
            if (t == null) "" else stringResource(if (t.second) R.string.vehicle_unit_min else R.string.vehicle_unit_h),
            listOf(soc), heroSpec,
            emptyNote = if (t == null) stringResource(if (c.charging) R.string.vehicle_full_estimating else R.string.vehicle_not_charging) else null,
        )
    }
    // The four tiles that need the charging poll set are always drawn (a dash until the tab's own request is answered)
    val limit = d(SignalIds.CHG_LIMIT_A)
    val limitTile: (@Composable (Modifier) -> Unit)? = { m ->
        StatTile(stringResource(R.string.vehicle_limit), fmt(limit.value, 1), m, "A", listOf(limit), spec)
    }
    val obc = d(SignalIds.OBC_DC_CURRENT)
    val obcV = d(SignalIds.OBC_OUT_VOLTAGE)
    val chargerTile: (@Composable (Modifier) -> Unit)? = { m ->
        StatTile(stringResource(R.string.vehicle_charger), fmt(c.chargerKw, 1), m, "kW", listOf(obc, obcV), spec)
    }
    val socket = d(SignalIds.SOCKET_TEMP)
    val socketTile: (@Composable (Modifier) -> Unit)? = { m ->
        val hot = (socket.value ?: 0.0) >= 60.0
        StatTile(stringResource(R.string.vehicle_socket), fmt(socket.value, 0), m, "°C", listOf(socket), spec, warn = if (hot) SettingsTone.Notice else null)
    }
    val tMin = d(SignalIds.HV_TEMP_MIN)
    val tMax = d(SignalIds.HV_TEMP_MAX)
    val batteryTile: @Composable (Modifier) -> Unit = { m ->
        val lo = fmt(tMin.value, 1)
        val hi = fmt(tMax.value, 1)
        StatTile(stringResource(R.string.vehicle_battery), if (lo != null && hi != null) "$lo–$hi" else null, m, "°C", listOf(tMin, tMax), spec)
    }
    val energy = d(SignalIds.ENERGY_NOW)
    val energyTile: @Composable (Modifier) -> Unit = { m ->
        StatTile(stringResource(R.string.vehicle_energy), fmt(energy.value, 1), m, "kWh", listOf(energy), spec)
    }
    val real = d(SignalIds.SOC_BMS)
    val realTile: @Composable (Modifier) -> Unit = { m ->
        StatTile(stringResource(R.string.vehicle_real_soc), fmt(real.value, 1), m, "%", listOf(real), spec)
    }
    val volt = d(SignalIds.HV_VOLTAGE)
    val voltTile: @Composable (Modifier) -> Unit = { m ->
        StatTile(stringResource(R.string.vehicle_voltage), fmt(volt.value, 0), m, "V", listOf(volt), spec)
    }
    val cableSig = d(SignalIds.CABLE_PROX)
    val cableTile: (@Composable (Modifier) -> Unit)? = { m ->
        val text = when (c.cable) {
            CableState.PLUGGED -> stringResource(R.string.vehicle_cable_plugged)
            CableState.NOT_PLUGGED -> stringResource(R.string.vehicle_cable_not_plugged)
            CableState.UNKNOWN -> null
        }
        // A value that was read but is between the thresholds says so; a value not read yet stays a plain dash
        StatTile(
            stringResource(R.string.vehicle_cable), text, m, "", listOf(cableSig), spec,
            emptyNote = if (cableSig.value != null && c.cable == CableState.UNKNOWN) stringResource(R.string.vehicle_cable_unclear) else null,
        )
    }

    if (wide) {
        TileRow(listOf(1f, 1f, 1f), spec, listOf(socTile, chargingTile, fullTile))
        TileRow(listOf(1f, 1f, 1f, 2f), spec, listOf(limitTile, chargerTile, socketTile, batteryTile))
        TileRow(listOf(1f, 1f, 1f, 2f), spec, listOf(energyTile, realTile, voltTile, cableTile))
    } else {
        TileRow(listOf(1f), spec, listOf(socTile))
        TileRow(listOf(1f, 1f), spec, listOf(chargingTile, fullTile))
        TileRow(listOf(1f, 1f), spec, listOf(limitTile, chargerTile))
        TileRow(listOf(1f, 1f), spec, listOf(socketTile, batteryTile))
        TileRow(listOf(1f, 1f), spec, listOf(energyTile, realTile))
        TileRow(listOf(1f, 1f), spec, listOf(voltTile, cableTile))
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Check status, shared by the Battery tab and the Cells page

private fun timeText(wallMs: Long): String = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(wallMs))

@Composable
private fun checkStatus(check: CheckUi): Pair<String, Boolean> {
    val st = check.state
    return when {
        st is CellCheckState.Running -> stringResource(R.string.vehicle_check_running, st.attempted, st.total) to false
        st is CellCheckState.Failed -> stringResource(
            when (st.problem) {
                CheckProblem.NOT_READY -> R.string.vehicle_check_not_ready
                CheckProblem.FAILED -> R.string.vehicle_check_failed
                CheckProblem.STOPPED -> R.string.vehicle_check_stopped
                CheckProblem.BUSY -> R.string.vehicle_check_busy
            },
        ) to true
        check.unsupported -> stringResource(R.string.vehicle_check_needs_firmware) to false
        check.checkedAtWallMs != null -> stringResource(R.string.vehicle_check_done, timeText(check.checkedAtWallMs)) to false
        else -> stringResource(R.string.vehicle_check_none) to false
    }
}

// The middle of the action row: the progress bar while checking, and the status text
@Composable
private fun CheckStatusText(check: CheckUi, modifier: Modifier = Modifier) {
    val (text, error) = checkStatus(check)
    val st = check.state
    Column(modifier, verticalArrangement = Arrangement.Center) {
        if (st is CellCheckState.Running) ThickProgressBar(st.attempted.toFloat() / st.total.coerceAtLeast(1))
        Text(
            text,
            fontSize = 18.sp,
            color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            // With a partial line under it the status keeps one line, so the partial line always has its room in the 56 dp row
            maxLines = if (check.partialCells != null) 1 else 2,
            overflow = TextOverflow.Ellipsis,
        )
        // A stopped or failed check keeps what it read: said to be partial
        check.partialCells?.let {
            Text(
                stringResource(R.string.vehicle_check_partial, it, com.smsoft.carnavigationhelper.vehicle.VehicleProtocol.CELL_TOTAL),
                fontSize = 16.sp, color = MaterialTheme.colorScheme.tertiary, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Battery tab (D.2)

@Composable
internal fun BatteryTab(state: VehicleUiState, vm: VehicleViewModel, wide: Boolean) {
    val canDtc = state.deviceInfo?.hasDtcRead == true && state.connection == LinkState.CONNECTED
    val checkButton: @Composable () -> Unit = {
        SettingsButton(stringResource(R.string.vehicle_check), onClick = vm::checkCells, primary = true, enabled = state.check.canCheck)
    }
    val faultsButton: @Composable () -> Unit = {
        SettingsButton(stringResource(R.string.vehicle_dtc_title), onClick = { vm.openPage(VehiclePage.FAULTS) })
    }
    if (wide) {
        Row(Modifier.fillMaxWidth().height(SettingsDimens.RowMin), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            checkButton()
            CheckStatusText(state.check, Modifier.weight(1f))
            if (canDtc) faultsButton()
        }
    } else {
        ActionButtons {
            checkButton()
            if (canDtc) faultsButton()
        }
        CheckStatusText(state.check, Modifier.fillMaxWidth())
    }
    SummaryHeroes(state, wide)
    if (wide) {
        Row(Modifier.fillMaxWidth().height(VehicleDimens.card(LocalTileDensity.current) + LocalTileExtra.current), horizontalArrangement = Arrangement.spacedBy(VehicleDimens.Gap)) {
            CellsMiniCard(state, vm, Modifier.weight(224f).fillMaxHeight())
            PackCard(state, true, Modifier.weight(252f).fillMaxHeight())
            V12Card(state, true, Modifier.weight(202f).fillMaxHeight())
        }
    } else {
        // Phone: a row with a chevron opens the Cells page
        Surface(
            Modifier.fillMaxWidth().heightIn(min = SettingsDimens.RowMin).clickable(role = Role.Button) { vm.openPage(VehiclePage.CELLS) },
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(SettingsDimens.CardRadius),
        ) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.vehicle_cells_title), Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, modifier = Modifier.size(SettingsDimens.Icon))
            }
        }
        PackCard(state, false, Modifier.fillMaxWidth())
        V12Card(state, false, Modifier.fillMaxWidth())
    }
}

// Spread, Low, High: always shown (polled, DASHBOARD)
@Composable
private fun SummaryHeroes(state: VehicleUiState, wide: Boolean) {
    fun d(id: Int) = VehicleUiModel.display(state.signals, id)
    val delta = d(SignalIds.CELL_V_DELTA)
    val lo = d(SignalIds.CELL_V_MIN)
    val hi = d(SignalIds.CELL_V_MAX)
    val loNo = d(SignalIds.CELL_V_MIN_NO)
    val hiNo = d(SignalIds.CELL_V_MAX_NO)
    val spreadWarn = when {
        (delta.value ?: 0.0) > 60 -> SettingsTone.Error
        (delta.value ?: 0.0) > 30 -> SettingsTone.Notice
        else -> null
    }
    val spec = TileSpecs.forGrid(TileGrid.BATTERY_HEROES, wide, LocalTileDensity.current)
    val spread: @Composable (Modifier) -> Unit = { m ->
        StatTile(stringResource(R.string.vehicle_spread), fmt(delta.value, 0), m, "mV", listOf(delta), spec, warn = spreadWarn)
    }
    val low: @Composable (Modifier) -> Unit = { m ->
        StatTile(
            stringResource(R.string.vehicle_low), lo.value?.let { fmt(it / 1000.0, 3) }, m, "V", listOfNotNull(lo, loNo.takeIf { it.received }), spec,
            note = loNo.value?.let { stringResource(R.string.vehicle_cell_n, it.toInt()) },
        )
    }
    val high: @Composable (Modifier) -> Unit = { m ->
        StatTile(
            stringResource(R.string.vehicle_high), hi.value?.let { fmt(it / 1000.0, 3) }, m, "V", listOfNotNull(hi, hiNo.takeIf { it.received }), spec,
            note = hiNo.value?.let { stringResource(R.string.vehicle_cell_n, it.toInt()) },
        )
    }
    if (wide) {
        TileRow(listOf(1f, 1f, 1f), spec, listOf(spread, low, high))
    } else {
        TileRow(listOf(1f), spec, listOf(spread))
        TileRow(listOf(1f, 1f), spec, listOf(low, high))
    }
}

@Composable
private fun CellsMiniCard(state: VehicleUiState, vm: VehicleViewModel, modifier: Modifier) {
    val cells = state.cellMv
        ?: List(com.smsoft.carnavigationhelper.vehicle.VehicleProtocol.CELL_TOTAL) { null }
    Surface(
        modifier.clickable(role = Role.Button) { vm.openPage(VehiclePage.CELLS) },
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(SettingsDimens.CardRadius),
    ) {
        Column(Modifier.fillMaxSize().padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.vehicle_cells_title), Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary, maxLines = 1)
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, modifier = Modifier.size(24.dp))
            }
            Spacer(Modifier.height(6.dp))
            CellGrid(cells, state.cells, cols = 12, gap = 3.dp, radius = 3.dp, modifier = Modifier.fillMaxWidth().weight(1f))
        }
    }
}

@Composable
private fun PackCard(state: VehicleUiState, wide: Boolean, modifier: Modifier) {
    fun d(id: Int) = VehicleUiModel.display(state.signals, id)
    val smin = d(SignalIds.CELL_SOC_MIN)
    val smax = d(SignalIds.CELL_SOC_MAX)
    val en = d(SignalIds.ENERGY_NOW)
    val soc = d(SignalIds.SOC_DISPLAY)
    val emax = d(SignalIds.ENERGY_MAX)
    val inT = d(SignalIds.ENERGY_IN_TOTAL)
    val outT = d(SignalIds.ENERGY_OUT_TOTAL)
    val cap = if (en.value != null && soc.value != null && soc.value >= 5.0) TimeToFullModel.capacityKwh(en.value, soc.value, 0.0) else null
    ValueCard(stringResource(R.string.vehicle_pack), modifier) {
        val a = fmt(smin.value, 1)
        val b = fmt(smax.value, 1)
        ValueRow(stringResource(R.string.vehicle_cell_soc), if (a != null && b != null) "$a–$b %" else null, wide, listOf(smin, smax))
        ValueRow(stringResource(R.string.vehicle_capacity_est), fmt(cap, 1)?.let { "$it kWh" }, wide, listOf(en, soc))
        ValueRow(stringResource(R.string.vehicle_max_energy), fmt(emax.value, 1)?.let { "$it kWh" }, wide, listOf(emax))
        ValueRow(stringResource(R.string.vehicle_charged), fmtFloor(inT.value?.let { it / 1000.0 })?.let { "$it kWh" }, wide, listOf(inT))
        ValueRow(stringResource(R.string.vehicle_discharged), fmtFloor(outT.value?.let { it / 1000.0 })?.let { "$it kWh" }, wide, listOf(outT))
    }
}

@Composable
private fun V12Card(state: VehicleUiState, wide: Boolean, modifier: Modifier) {
    fun d(id: Int) = VehicleUiModel.display(state.signals, id)
    val v = d(SignalIds.V12_CAR)
    val soc = d(SignalIds.V12_SOC_EST)
    val temp = d(SignalIds.V12_TEMP)
    val cur = d(SignalIds.V12_CURRENT)
    ValueCard(stringResource(R.string.vehicle_v12_card), modifier) {
        ValueRow(stringResource(R.string.vehicle_voltage), fmt(v.value, 2)?.let { "$it V" }, wide, listOf(v))
        ValueRow(stringResource(R.string.vehicle_charge_pct), fmt(soc.value, 0)?.let { "$it %" }, wide, listOf(soc))
        ValueRow(stringResource(R.string.vehicle_temperature), fmt(temp.value, 0)?.let { "$it °C" }, wide, listOf(temp))
        ValueRow(stringResource(R.string.vehicle_current), fmt(cur.value, 2)?.let { "$it A" }, wide, listOf(cur))
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Cells page (D.3)

@Composable
internal fun CellsPage(state: VehicleUiState, vm: VehicleViewModel, wide: Boolean) {
    val cells = state.cellMv
        ?: List(com.smsoft.carnavigationhelper.vehicle.VehicleProtocol.CELL_TOTAL) { null }
    val stats = state.cells
    val checkButton: @Composable () -> Unit = {
        SettingsButton(stringResource(R.string.vehicle_check), onClick = vm::checkCells, primary = true, enabled = state.check.canCheck)
    }
    val header: @Composable () -> Unit = {
        IconButton(modifier = Modifier.size(SettingsDimens.RowMin), onClick = { vm.closePage() }) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
        }
        Text(stringResource(R.string.vehicle_cells_title), style = MaterialTheme.typography.titleLarge)
    }
    if (wide) {
        Row(Modifier.fillMaxWidth().height(SettingsDimens.RowMin), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            header()
            CheckStatusText(state.check, Modifier.weight(1f))
            checkButton()
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(VehicleDimens.Gap)) {
            Surface(Modifier.width(456.dp).height(316.dp), color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(SettingsDimens.CardRadius)) {
                Box(Modifier.padding(12.dp)) { NumberedGrid(cells, stats, cols = 12, maxBox = 30.dp, boxHeight = 26.dp) }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(VehicleDimens.Gap)) {
                SummaryCard(stats, wide = true, Modifier.fillMaxWidth())
                BatteryTempTile(state, true, Modifier.fillMaxWidth())
            }
        }
    } else {
        Row(Modifier.fillMaxWidth().height(SettingsDimens.RowMin), verticalAlignment = Alignment.CenterVertically) { header() }
        ActionButtons { checkButton() }
        CheckStatusText(state.check, Modifier.fillMaxWidth())
        Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(SettingsDimens.CardRadius)) {
            Box(Modifier.padding(12.dp)) { NumberedGrid(cells, stats, cols = 9, maxBox = 27.dp, boxHeight = null) }
        }
        SummaryCard(stats, wide = false, Modifier.fillMaxWidth())
        BatteryTempTile(state, false, Modifier.fillMaxWidth())
    }
}

@Composable
private fun BatteryTempTile(state: VehicleUiState, wide: Boolean, modifier: Modifier) {
    val tMin = VehicleUiModel.display(state.signals, SignalIds.HV_TEMP_MIN)
    val tMax = VehicleUiModel.display(state.signals, SignalIds.HV_TEMP_MAX)
    val lo = fmt(tMin.value, 1)
    val hi = fmt(tMax.value, 1)
    StatTile(stringResource(R.string.vehicle_battery), if (lo != null && hi != null) "$lo–$hi" else null, modifier, "°C", listOf(tMin, tMax), TileSpecs.forGrid(TileGrid.BATTERY_HEROES, wide, LocalTileDensity.current))
}

@Composable
private fun SummaryCard(stats: CellStats?, wide: Boolean, modifier: Modifier) {
    fun v3(mv: Number?) = mv?.let { "%.3f V".format(Locale.US, it.toDouble() / 1000.0) }
    // Before the first check: one line that names the action instead of six dashes
    if (stats == null) {
        ValueCard(stringResource(R.string.vehicle_summary), modifier) {
            Text(stringResource(R.string.vehicle_check_hint), fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    ValueCard(stringResource(R.string.vehicle_summary), modifier) {
        ValueRow(stringResource(R.string.vehicle_spread), stats?.let { "${it.spreadMv} mV" }, wide)
        ValueRow(stringResource(R.string.vehicle_low), stats?.let { "${v3(it.minMv)} · ${it.minCell}" }, wide)
        ValueRow(stringResource(R.string.vehicle_high), stats?.let { "${v3(it.maxMv)} · ${it.maxCell}" }, wide)
        ValueRow(stringResource(R.string.vehicle_mean), stats?.let { v3(it.meanMv) }, wide)
        ValueRow(stringResource(R.string.vehicle_sum), stats?.let { "%.1f V".format(Locale.US, it.sumV) }, wide)
        val none = stringResource(R.string.vehicle_outliers_none)
        ValueRow(
            stringResource(R.string.vehicle_outliers),
            stats?.let { s ->
                if (s.outliers.isEmpty()) none else {
                    val shown = s.outliers.take(CellStats.OUTLIERS_SHOWN).joinToString(", ")
                    val more = s.outliers.size - CellStats.OUTLIERS_SHOWN
                    if (more > 0) "$shown +$more" else shown
                }
            },
            wide,
        )
    }
}

// The grid with the number of the first cell of each row at its left. Cell 1 top left, in DID order
@Composable
private fun NumberedGrid(cells: List<Int?>, stats: CellStats?, cols: Int, maxBox: Dp, boxHeight: Dp?) {
    val rows = (cells.size + cols - 1) / cols
    val gap = 4.dp
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val numW = 32.dp
        val avail = maxWidth - numW - gap
        val boxW = ((avail - gap * (cols - 1)) / cols).coerceAtMost(maxBox)
        val boxH = boxHeight ?: boxW
        Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
            Column(Modifier.width(numW), verticalArrangement = Arrangement.spacedBy(gap)) {
                for (r in 0 until rows) {
                    Box(Modifier.height(boxH), contentAlignment = Alignment.CenterStart) {
                        Text("${r * cols + 1}", fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                }
            }
            CellGrid(
                cells, stats, cols, gap, 4.dp,
                Modifier.width(boxW * cols + gap * (cols - 1)).height(boxH * rows + gap * (rows - 1)),
            )
        }
    }
}

// The heat map. Boxes fill the given size; no text in them, not tappable (design review, point 19)
@Composable
internal fun CellGrid(cells: List<Int?>, stats: CellStats?, cols: Int, gap: Dp, radius: Dp, modifier: Modifier) {
    val rows = (cells.size + cols - 1) / cols
    val base = MaterialTheme.colorScheme.surfaceContainerHighest
    val low = MaterialTheme.colorScheme.tertiary
    val high = MaterialTheme.colorScheme.primary
    val err = MaterialTheme.colorScheme.error
    val unread = MaterialTheme.colorScheme.outlineVariant
    Canvas(modifier) {
        val g = gap.toPx()
        val bw = (size.width - g * (cols - 1)) / cols
        val bh = (size.height - g * (rows - 1)) / rows
        val rad = CornerRadius(radius.toPx())
        val stroke2 = 2.dp.toPx()
        cells.forEachIndexed { i, mv ->
            val x = (i % cols) * (bw + g)
            val y = (i / cols) * (bh + g)
            val level = if (stats == null) HeatLevel.UNREAD else stats.heat(mv)
            val topLeft = Offset(x, y)
            val sz = Size(bw, bh)
            fun fill(c: Color) = drawRoundRect(c, topLeft, sz, rad)
            when (level) {
                HeatLevel.UNREAD -> drawRoundRect(unread, topLeft, sz, rad, style = Stroke(1.5.dp.toPx()))
                HeatLevel.NEUTRAL -> fill(base)
                HeatLevel.BELOW -> { fill(base); fill(low.copy(alpha = 0.35f)) }
                HeatLevel.BELOW_STRONG -> { fill(base); fill(low.copy(alpha = 0.70f)) }
                HeatLevel.ABOVE -> { fill(base); fill(high.copy(alpha = 0.35f)) }
                HeatLevel.ABOVE_STRONG -> { fill(base); fill(high.copy(alpha = 0.70f)) }
                HeatLevel.OUTLIER -> fill(low)
                HeatLevel.FAR -> fill(err)
            }
            // The colour never stands alone: the lowest and highest cell are also given as numbers in the summary
            if (stats != null && mv != null) {
                if (i + 1 == stats.minCell) drawRoundRect(low, topLeft, sz, rad, style = Stroke(stroke2))
                else if (i + 1 == stats.maxCell) drawRoundRect(high, topLeft, sz, rad, style = Stroke(stroke2))
            }
        }
    }
}
