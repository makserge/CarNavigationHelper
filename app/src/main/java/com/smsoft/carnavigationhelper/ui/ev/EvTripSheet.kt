package com.smsoft.carnavigationhelper.ui.ev

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import com.smsoft.carnavigationhelper.ui.composable.topOverlayInsets
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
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
import com.smsoft.carnavigationhelper.nav.ev.EvStage
import com.smsoft.carnavigationhelper.nav.ev.isReplanPill
import com.smsoft.carnavigationhelper.nav.ev.EvTripState
import com.smsoft.carnavigationhelper.nav.ev.PlanMode
import com.smsoft.carnavigationhelper.nav.ev.PlanResult
import com.smsoft.carnavigationhelper.nav.ev.PlanStop
import com.smsoft.carnavigationhelper.nav.ev.EnergyPriceSource
import com.smsoft.carnavigationhelper.nav.ev.PriceSource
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
                SheetButton(stringResource(R.string.place_go), onGo, Modifier.weight(1f), primary = true)
                if (evAvailable) {
                    SheetButton(stringResource(R.string.ev_trip_button), onEvTrip, Modifier.weight(1f))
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
    onUseLastKnown: () -> Unit = {},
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
                for (mode in PlanMode.ordered) {
                    val label = when (mode) {
                        PlanMode.CHEAPEST -> R.string.ev_mode_cheapest
                        PlanMode.FASTEST -> R.string.ev_mode_fastest
                        PlanMode.FEWEST_STOPS -> R.string.ev_mode_fewest
                    }
                    // The selected type is clearly filled (the default chip colors are hard to tell apart on the car screen)
                    FilterChip(
                        selected = state.mode == mode, onClick = { onMode(mode) }, label = { Text(stringResource(label), maxLines = 1) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    )
                }
            }
            when (state.phase) {
                EvPhase.PLANNING -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(
                        stringResource(
                            when (state.stage) {
                                EvStage.POSITION -> R.string.ev_stage_position
                                EvStage.ROUTE -> R.string.ev_stage_route
                                EvStage.SOC -> R.string.ev_stage_soc
                                EvStage.CHARGERS -> R.string.ev_stage_chargers
                                EvStage.STOPS -> R.string.ev_stage_stops
                                null -> R.string.ev_planning
                            },
                        ),
                    )
                }
                EvPhase.NEEDS_SOC -> {
                    Text(stringResource(R.string.ev_soc_needed), color = MaterialTheme.colorScheme.tertiary)
                    // The last known value is only the default of the field, marked as old: it is used only when the user confirms it
                    val knownFrac = state.lastKnownSocFrac
                    val knownAt = state.lastKnownAtWallMs
                    val knownPct = knownFrac?.let { (it * 100).roundToInt() }?.takeIf { it in 1..100 }
                    if (knownPct != null && knownAt != null) {
                        val ageMin = ((System.currentTimeMillis() - knownAt).coerceAtLeast(0L) / 60_000.0)
                        Text(
                            stringResource(R.string.ev_soc_last_known, knownPct, minutesText(ageMin)),
                            color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodyMedium,
                        )
                        // One tap plans with it, labelled "last known" (not live) and with the wide margin
                        SheetButton(
                            stringResource(R.string.ev_soc_use_last_known, minutesText(ageMin)), onUseLastKnown,
                            Modifier.fillMaxWidth(),
                        )
                    }
                    SocField(knownPct, onSoc)
                }
                else -> Preview(state, onSoc)
            }
            for (n in state.notices) {
                Text(noticeText(n), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SheetButton(stringResource(R.string.ev_start), onStart, Modifier.weight(1f), primary = true, enabled = state.phase == EvPhase.PREVIEW && state.hasPlan)
                SheetButton(stringResource(R.string.ev_cancel), onCancel, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun Preview(state: EvTripState, onSoc: (Double) -> Unit) {
    val plan = state.plan ?: return
    val soc = ((state.startSocFrac ?: 0.0) * 100).roundToInt()
    val liveAge = state.socAgeMs?.takeIf { it > 60_000L }
    val knownAt = state.usedLastKnownAtWallMs
    Text(
        when (state.socSource) {
            SocSource.LIVE ->
                if (liveAge != null) stringResource(R.string.ev_soc_live_aged, soc, minutesText(liveAge / 60_000.0))
                else stringResource(R.string.ev_soc_live, soc)
            SocSource.LIVE_MOCK -> stringResource(R.string.ev_soc_mock, soc)
            SocSource.MANUAL -> stringResource(R.string.ev_soc_manual, soc)
            SocSource.LAST_KNOWN -> stringResource(
                R.string.ev_soc_last_known_used, soc,
                minutesText(((System.currentTimeMillis() - (knownAt ?: System.currentTimeMillis())).coerceAtLeast(0L)) / 60_000.0),
            )
        },
        style = MaterialTheme.typography.bodyMedium,
    )
    if (state.socSource == SocSource.MANUAL || state.socSource == SocSource.LAST_KNOWN) SocField(soc, onSoc)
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
    // Total trip cost: charging stops plus the battery energy used, valued at the default AC price
    val per100 = t.eurPer100Km
    Text(
        stringResource(
            R.string.ev_trip_cost_total, money(t.totalEur), if (per100 != null) money(per100) else "-", money(t.cost), money(t.energyValueEur),
        ),
        style = MaterialTheme.typography.titleSmall,
    )
    Text(
        stringResource(
            R.string.ev_trip_cost_assumption, "%.1f".format(java.util.Locale.getDefault(), t.batteryDeltaKwh), money(t.energyPriceEurPerKwh),
            stringResource(
                when (t.energyPriceSource) {
                    EnergyPriceSource.HOME -> R.string.ev_trip_cost_price_home
                    EnergyPriceSource.DEFAULT_TARIFF -> R.string.ev_trip_cost_price_default
                    EnergyPriceSource.BUILTIN -> R.string.ev_trip_cost_price_builtin
                },
            ),
        ),
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun StopRow(index: Int, s: PlanStop) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        val title = s.charger.name ?: s.charger.operator ?: s.charger.id
        Text(stringResource(R.string.ev_stop_title, index, title), style = MaterialTheme.typography.titleMedium)
        // The operator is always named (the plan follows the operators the user prefers)
        s.charger.operator?.let { Text(stringResource(R.string.ev_stop_operator, it), style = MaterialTheme.typography.bodyMedium) }
        Text(
            stringResource(
                R.string.ev_stop_detail,
                (s.arrivalSocFrac * 100).roundToInt(), (s.departureSocFrac * 100).roundToInt(),
                s.chargeMinutes.roundToInt(), s.ratedKw.roundToInt(),
            ),
            style = MaterialTheme.typography.bodyMedium,
        )
        // A charge above the user's limit (the "fewest stops" final charge, or a plan that needs it) says so, with the slow minutes
        if (s.aboveLimit) {
            Text(
                stringResource(
                    if (s.lastStop) R.string.ev_stop_last_full else R.string.ev_stop_above_limit,
                    (s.departureSocFrac * 100).roundToInt(), (s.userLimitFrac * 100).roundToInt(),
                    s.minutesAboveLimit.roundToInt(), s.chargeMinutes.roundToInt(),
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
        // A price from the built-in rate (no price of yours or of the charger) is named as such
        val flag = if (s.cost.source == PriceSource.BUILTIN_FALLBACK) R.string.ev_price_builtin else R.string.ev_price_estimated
        val cost = money(s.cost.amount) + if (s.priceEstimated) " (" + stringResource(flag) + ")" else ""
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
        SheetButton(stringResource(R.string.ev_soc_apply), { value?.let(onSoc) }, Modifier, primary = true, enabled = valid)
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
        EvNotice.REPLAN_TIGHT -> R.string.ev_notice_replan_tight
        EvNotice.REPLAN_HIGH_CHARGE -> R.string.ev_notice_replan_high_charge
        EvNotice.REPLAN_AC_STOP -> R.string.ev_notice_replan_ac_stop
        EvNotice.REPLAN_NO_CHARGER -> R.string.ev_notice_replan_no_charger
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
            ev.notices.firstOrNull { it.isReplanPill }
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
            SheetButton(stringResource(R.string.ev_continue), onContinue, Modifier.padding(top = 4.dp), primary = true)
        }
        else -> {}
    }
}

/** A button of the sheets: the same as in the settings (theme, shape, height, type). */
@Composable
private fun SheetButton(text: String, onClick: () -> Unit, modifier: Modifier, primary: Boolean = false, enabled: Boolean = true) {
    com.smsoft.carnavigationhelper.ui.screen.settings.SettingsTheme {
        com.smsoft.carnavigationhelper.ui.composable.SettingsButton(text = text, onClick = onClick, modifier = modifier, primary = primary, enabled = enabled)
    }
}
