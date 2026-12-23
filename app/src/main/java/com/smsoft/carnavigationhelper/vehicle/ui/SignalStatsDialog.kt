package com.smsoft.carnavigationhelper.vehicle.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.vehicle.AgeText
import com.smsoft.carnavigationhelper.vehicle.SignalCatalogue
import com.smsoft.carnavigationhelper.vehicle.SignalHistory
import com.smsoft.carnavigationhelper.vehicle.SignalIds
import com.smsoft.carnavigationhelper.vehicle.VehicleClock
import com.smsoft.carnavigationhelper.vehicle.VehicleLink
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import javax.inject.Inject

@HiltViewModel
class SignalStatsViewModel @Inject constructor(
    private val history: SignalHistory,
    private val link: VehicleLink,
    private val clock: VehicleClock,
) : ViewModel() {
    fun snapshot(id: Int): SignalStatsUi = SignalStatsMath.build(id, link.signals.value[id], history, clock.nowMs())
}

/** What a tap on a tile does: open the stats of the tile's signals (label of the tile, signal ids). Null outside the vehicle screen. */
internal val LocalSignalStats = androidx.compose.runtime.compositionLocalOf<((String, List<Int>) -> Unit)?> { null }

/** Request of the open stats sheet. */
internal data class StatsRequest(val label: String, val ids: List<Int>)

private fun chipLabel(id: Int): Int? = when (id) {
    SignalIds.HV_TEMP_MIN -> R.string.vehicle_stats_lowest
    SignalIds.HV_TEMP_MAX -> R.string.vehicle_stats_highest
    SignalIds.OBC_DC_CURRENT -> R.string.vehicle_stats_current
    SignalIds.OBC_OUT_VOLTAGE -> R.string.vehicle_stats_voltage
    else -> null
}

/** The stats sheet of a tile: current, min / avg / max of the last 10 minutes, the last hour and the session, count, age and a plot of the last hour. */
@Composable
internal fun SignalStatsDialog(request: StatsRequest, onDismiss: () -> Unit) {
    val vm: SignalStatsViewModel = hiltViewModel()
    var selected by remember(request) { mutableStateOf(request.ids.first()) }
    var tick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            tick++
        }
    }
    @Suppress("UNUSED_EXPRESSION") tick // recompute every second
    val ui = vm.snapshot(selected)
    val maxH = (LocalConfiguration.current.screenHeightDp * 0.9f).dp
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.widthIn(max = 760.dp).padding(horizontal = 16.dp).heightIn(max = maxH),
        title = { Text(request.label, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (request.ids.size > 1) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (id in request.ids) {
                            FilterChip(
                                selected = id == selected,
                                onClick = { selected = id },
                                label = { Text(chipLabel(id)?.let { stringResource(it) } ?: (SignalCatalogue.byId(id)?.name ?: id.toString())) },
                            )
                        }
                    }
                }
                StatsBody(ui)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.vehicle_stats_close)) } },
    )
}

@Composable
private fun StatsBody(ui: SignalStatsUi) {
    fun n(v: Double?): String = VehicleFormat.round(v, ui.decimals) ?: "–"
    val unit = ui.unit
    val dash = "–"
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val current = if (ui.current != null) "${n(ui.current)} $unit".trim() else stringResource(R.string.vehicle_no_reading)
            Text(current, fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
            val age = ui.lastUpdateAgeMs?.let { ageText(AgeText.of(it)) } ?: dash
            Text(stringResource(R.string.vehicle_stats_updated, age), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
            Text(stringResource(R.string.vehicle_stats_samples, ui.count.toString()), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
            Spacer(Modifier.height(4.dp))
            StatsRow(stringResource(R.string.vehicle_stats_window), stringResource(R.string.vehicle_stats_min), stringResource(R.string.vehicle_stats_avg), stringResource(R.string.vehicle_stats_max), header = true)
            StatsRow(stringResource(R.string.vehicle_stats_10min), n(ui.last10Min?.min), n(ui.last10Min?.avg), n(ui.last10Min?.max))
            StatsRow(stringResource(R.string.vehicle_stats_1h), n(ui.last1h?.min), n(ui.last1h?.avg), n(ui.last1h?.max))
            StatsRow(stringResource(R.string.vehicle_stats_session), n(ui.session?.min), n(ui.session?.avg), n(ui.session?.max))
        }
        Column(Modifier.weight(1.1f)) {
            Text(stringResource(R.string.vehicle_stats_plot_title), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
            StatsPlot(ui, Modifier.fillMaxWidth().height(150.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.vehicle_stats_minus_60), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(R.string.vehicle_stats_now), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun StatsRow(a: String, b: String, c: String, d: String, header: Boolean = false) {
    val weight = if (header) FontWeight.Medium else FontWeight.Normal
    val color = if (header) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(a, Modifier.weight(1.6f), fontWeight = weight, color = color, fontSize = 14.sp)
        for (t in listOf(b, c, d)) Text(t, Modifier.weight(1f), fontWeight = weight, color = color, fontSize = 14.sp)
    }
}

// The line plot of the last hour: no libraries, one Canvas. The value scale is the min..max of the plotted points (with a margin), the
// scale numbers stand to the left of the line
@Composable
private fun StatsPlot(ui: SignalStatsUi, modifier: Modifier) {
    val line = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outlineVariant
    val values = ui.plot.map { it.value }
    val lo = values.minOrNull()
    val hi = values.maxOrNull()
    Row(modifier) {
        Column(Modifier.fillMaxHeight().padding(end = 6.dp), verticalArrangement = Arrangement.SpaceBetween, horizontalAlignment = Alignment.End) {
            Text(VehicleFormat.round(hi, ui.decimals) ?: "", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(VehicleFormat.round(lo, ui.decimals) ?: "", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Canvas(Modifier.weight(1f).fillMaxHeight()) {
            drawLine(grid, Offset(0f, 0f), Offset(0f, size.height), strokeWidth = 1f)
            drawLine(grid, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 1f)
            val pts = SignalPlotMath.screenPoints(ui.plot, ui.plotSpanMs, size.width, size.height)
            if (pts.isEmpty()) return@Canvas
            if (pts.size == 1) {
                drawCircle(line, 4f, Offset(pts[0].first, pts[0].second))
                return@Canvas
            }
            val path = Path()
            pts.forEachIndexed { i, p -> if (i == 0) path.moveTo(p.first, p.second) else path.lineTo(p.first, p.second) }
            drawPath(path, line, style = Stroke(width = 3f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

/** Plot geometry (pure, unit-tested): x from the age (older = left), y from the value scale with a 8 % margin. */
internal object SignalPlotMath {
    fun screenPoints(plot: List<com.smsoft.carnavigationhelper.vehicle.HistoryPoint>, spanMs: Long, w: Float, h: Float): List<Pair<Float, Float>> {
        if (plot.isEmpty() || w <= 0f || h <= 0f) return emptyList()
        val lo = plot.minOf { it.value }
        val hi = plot.maxOf { it.value }
        val range = hi - lo
        return plot.map { p ->
            val x = w * (1f - (p.tMs.toFloat() / spanMs).coerceIn(0f, 1f))
            // A flat line stands in the middle
            val frac = if (range <= 1e-12) 0.5f else 0.08f + 0.84f * ((p.value - lo) / range).toFloat()
            x to h * (1f - frac)
        }
    }
}
