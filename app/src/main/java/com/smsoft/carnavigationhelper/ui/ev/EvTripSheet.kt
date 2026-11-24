package com.smsoft.carnavigationhelper.ui.ev

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import com.smsoft.carnavigationhelper.ui.composable.topOverlayInsets
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.nav.NavFormat
import com.smsoft.carnavigationhelper.nav.ev.EvNotice
import com.smsoft.carnavigationhelper.nav.ev.EvPhase
import com.smsoft.carnavigationhelper.nav.ev.EvSpeech
import com.smsoft.carnavigationhelper.nav.ev.EvTripState
import com.smsoft.carnavigationhelper.nav.ev.PlanMode
import com.smsoft.carnavigationhelper.nav.ev.PlanResult
import com.smsoft.carnavigationhelper.nav.ev.PlanStop
import com.smsoft.carnavigationhelper.nav.ev.SocSource
import kotlin.math.roundToInt

/** After choosing a place: the normal Go, or an EV trip (only when [evAvailable]). */
@Composable
fun PlaceActionPanel(
    title: String,
    subtitle: String,
    evAvailable: Boolean,
    onGo: () -> Unit,
    onEvTrip: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.topOverlayInsets().padding(8.dp).fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        tonalElevation = 6.dp,
        shadowElevation = 4.dp,
    ) {
        // Scrolls when the screen is low (the wide car screen is about 673 dp high); buttons are 56 dp high
        Column(
            Modifier.padding(12.dp)
                .heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.85f).dp)
                .verticalScroll(rememberScrollState())
        ) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            if (subtitle.isNotEmpty()) Text(subtitle, style = MaterialTheme.typography.bodyLarge)
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onGo, modifier = Modifier.weight(1f).heightIn(min = 56.dp)) { Text(stringResource(R.string.place_go)) }
                if (evAvailable) {
                    OutlinedButton(onClick = onEvTrip, modifier = Modifier.weight(1f).heightIn(min = 56.dp)) {
                        Text(stringResource(R.string.ev_trip_button))
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 56.dp)) { Text(stringResource(R.string.nav_pick_back)) }
            }
        }
    }
}

/** The plan preview over the map while the phase is PLANNING, NEEDS_SOC or PREVIEW. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EvTripSheet(
    state: EvTripState,
    onMode: (PlanMode) -> Unit,
    onSoc: (Double) -> Unit,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.topOverlayInsets().padding(8.dp).fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        tonalElevation = 6.dp,
        shadowElevation = 4.dp,
    ) {
        Column(
            Modifier.padding(12.dp)
                .heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.85f).dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val name = state.destinationName
            Text(
                if (name.isNullOrBlank()) stringResource(R.string.ev_sheet_title_unnamed) else stringResource(R.string.ev_sheet_title, name),
                style = MaterialTheme.typography.titleLarge,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((mode, label) in listOf(
                    PlanMode.FASTEST to R.string.ev_mode_fastest,
                    PlanMode.CHEAPEST to R.string.ev_mode_cheapest,
                    PlanMode.FEWEST_STOPS to R.string.ev_mode_fewest,
                )) {
                    FilterChip(selected = state.mode == mode, onClick = { onMode(mode) }, label = { Text(stringResource(label), maxLines = 1) })
                }
            }
            when (state.phase) {
                EvPhase.PLANNING -> Text(stringResource(R.string.ev_planning))
                EvPhase.NEEDS_SOC -> {
                    Text(stringResource(R.string.ev_soc_needed), color = MaterialTheme.colorScheme.tertiary)
                    SocField(null, onSoc)
                }
                else -> Preview(state, onSoc)
            }
            for (n in state.notices) {
                Text(noticeText(n), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onStart, enabled = state.phase == EvPhase.PREVIEW && state.hasPlan, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.ev_start))
                }
                OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.ev_cancel)) }
            }
        }
    }
}

@Composable
private fun Preview(state: EvTripState, onSoc: (Double) -> Unit) {
    val plan = state.plan ?: return
    val soc = ((state.startSocFrac ?: 0.0) * 100).roundToInt()
    Text(
        when (state.socSource) {
            SocSource.LIVE -> stringResource(R.string.ev_soc_live, soc)
            SocSource.LIVE_MOCK -> stringResource(R.string.ev_soc_mock, soc)
            SocSource.MANUAL -> stringResource(R.string.ev_soc_manual, soc)
        },
        style = MaterialTheme.typography.bodyMedium,
    )
    if (state.socSource == SocSource.MANUAL) SocField(soc, onSoc)
    if (!plan.ok) {
        Text(stringResource(R.string.ev_failure_title), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
        plan.failure?.let { f ->
            Text(f.message)
            if (f.farthestReachableAlongM > 0.0) {
                Text(stringResource(R.string.ev_failure_reach, NavFormat.distanceText(f.farthestReachableAlongM)))
            }
            if (f.nearestChargers.isNotEmpty()) {
                val names = f.nearestChargers.take(3).joinToString(", ") { it.name ?: it.operator ?: it.id }
                Text(stringResource(R.string.ev_failure_nearby, names))
            }
        }
        return
    }
    PlanBody(plan)
    for (w in state.warnings) {
        Text(w.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
    }
}

@Composable
private fun PlanBody(plan: PlanResult) {
    if (plan.stops.isEmpty()) Text(stringResource(R.string.ev_no_stops), style = MaterialTheme.typography.titleMedium)
    plan.stops.forEachIndexed { i, s ->
        HorizontalDivider()
        StopRow(i + 1, s)
    }
    HorizontalDivider()
    plan.legs.lastOrNull()?.let {
        Text(stringResource(R.string.ev_arrival, (it.arrivalSocFrac * 100).roundToInt()))
    }
    val t = plan.totals
    Text(
        stringResource(
            R.string.ev_totals, minutesText(t.totalMinutes), minutesText(t.driveMinutes), minutesText(t.stopMinutes),
            money(t.cost) + if (t.costIncomplete) " (" + stringResource(R.string.ev_price_estimated) + ")" else "",
        ),
        style = MaterialTheme.typography.titleSmall,
    )
    if (t.costIncomplete) Text(stringResource(R.string.ev_cost_incomplete), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun StopRow(index: Int, s: PlanStop) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        val title = listOfNotNull(s.charger.name ?: s.charger.id, s.charger.operator?.takeIf { it != s.charger.name }).joinToString(" · ")
        Text(stringResource(R.string.ev_stop_title, index, title), style = MaterialTheme.typography.titleMedium)
        Text(
            stringResource(
                R.string.ev_stop_detail,
                (s.arrivalSocFrac * 100).roundToInt(), (s.departureSocFrac * 100).roundToInt(),
                s.chargeMinutes.roundToInt(), s.ratedKw.roundToInt(),
            ),
            style = MaterialTheme.typography.bodyMedium,
        )
        val cost = money(s.cost.amount) + if (s.priceEstimated) " (" + stringResource(R.string.ev_price_estimated) + ")" else ""
        Text(stringResource(R.string.ev_stop_cost, cost), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SocField(current: Int?, onSoc: (Double) -> Unit) {
    var text by rememberSaveable { mutableStateOf(current?.toString() ?: "") }
    val value = text.trim().replace(',', '.').toDoubleOrNull()
    val valid = value != null && value >= 1.0 && value <= 100.0
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = text, onValueChange = { text = it }, singleLine = true,
            isError = text.isNotEmpty() && !valid,
            label = { Text(stringResource(R.string.ev_soc_label)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier.weight(1f),
        )
        Button(enabled = valid, onClick = { value?.let(onSoc) }) { Text(stringResource(R.string.ev_soc_apply)) }
    }
}

private fun money(v: Double): String = "%.2f".format(java.util.Locale.getDefault(), v)

private fun minutesText(min: Double): String {
    val m = min.roundToInt()
    return if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min"
}

@Composable
fun noticeText(n: EvNotice): String = stringResource(
    when (n) {
        EvNotice.NO_LOCATION -> R.string.ev_notice_no_location
        EvNotice.NO_ROUTE -> R.string.ev_notice_no_route
        EvNotice.NO_TILES -> R.string.ev_notice_no_tiles
        EvNotice.ROUTE_FAILED -> R.string.ev_notice_route_failed
        EvNotice.NO_CHARGER_DATA -> R.string.ev_notice_no_charger_data
        EvNotice.REPLANNED_SOC -> R.string.ev_notice_replanned_soc
        EvNotice.REPLANNED_ROUTE -> R.string.ev_notice_replanned_route
        EvNotice.REPLAN_FAILED -> R.string.ev_notice_replan_failed
    }
)

/** The EV lines of the navigation banner: next stop and distance, or "charge to ..." with Continue at a stop. */
@Composable
fun EvBannerLines(ev: EvTripState, onContinue: () -> Unit) {
    val stop = ev.nextStop
    when (ev.phase) {
        EvPhase.NAVIGATING -> {
            if (stop != null) {
                val d = ev.nextStopDistanceM?.let { NavFormat.distanceText(it) } ?: ""
                Text(
                    stringResource(R.string.ev_banner_next, EvSpeech.stopName(stop), d).trimEnd(',', ' '),
                    style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
                )
            }
            ev.notices.firstOrNull { it == EvNotice.REPLANNED_SOC || it == EvNotice.REPLANNED_ROUTE || it == EvNotice.REPLAN_FAILED }
                ?.let { Text(noticeText(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
        }
        EvPhase.AT_STOP -> if (stop != null) {
            Text(
                stringResource(
                    R.string.ev_banner_at_stop, EvSpeech.stopName(stop),
                    (stop.departureSocFrac * 100).roundToInt(), stop.chargeMinutes.roundToInt().coerceAtLeast(1),
                ),
                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
            )
            Button(onClick = onContinue, modifier = Modifier.padding(top = 4.dp)) { Text(stringResource(R.string.ev_continue)) }
        }
        else -> {}
    }
}
