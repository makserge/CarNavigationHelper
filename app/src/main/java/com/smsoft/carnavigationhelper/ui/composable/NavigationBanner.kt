package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.platform.LocalConfiguration
import com.smsoft.carnavigationhelper.nav.LayoutMode
import com.smsoft.carnavigationhelper.nav.NavLayout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import com.smsoft.carnavigationhelper.ui.composable.topOverlayInsets
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.nav.NavError
import com.smsoft.carnavigationhelper.nav.NavFormat
import com.smsoft.carnavigationhelper.nav.NavigationState
import com.smsoft.carnavigationhelper.nav.RoutingFiles
import com.smsoft.carnavigationhelper.nav.events.RoadEventType
import com.smsoft.carnavigationhelper.nav.events.RouteEvent
import java.text.DateFormat
import java.util.Date

/**
 * Over the idle map, at the top centre: the hint to long-press the map ([picking]), "calculating the route", the
 * arrival or an error text, each with one button. While navigating nothing is drawn here: the turn card and the
 * rest come from NavigationOverlay.
 */
@Composable
fun NavigationBanner(
    state: NavigationState,
    picking: Boolean,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    /** State of an EV trip, null when none runs: adds the charging stop lines to the arrival banner. */
    ev: com.smsoft.carnavigationhelper.nav.ev.EvTripState? = null,
    onEvContinue: () -> Unit = {},
    wide: Boolean = false,
    /** Widest the banner may be, so it stays clear of the button column at the right edge. */
    maxWidthDp: Float = 560f,
    /** The route waits for the first position. */
    noGps: Boolean = false,
) {
    if (state is NavigationState.Idle && !picking) return
    if (state is NavigationState.Navigating) return
    val context = LocalContext.current
    Surface(
        modifier = modifier
            .topOverlayInsets()
            .padding(if (wide) 12.dp else 8.dp)
            .widthIn(max = maxWidthDp.dp)
            .fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        tonalElevation = 6.dp,
        shadowElevation = 4.dp,
    ) {
        // The text sizes come from the NavTextScale around the banner (AppNavigation)
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 4.dp)) {
            when (state) {
                // One compact row: the text and its button side by side
                NavigationState.Idle -> TextWithButton(R.string.nav_pick_hint, R.string.nav_pick_back, onStop)
                NavigationState.Routing -> TextWithButton(if (noGps) R.string.navui_gps_lost else R.string.nav_routing, R.string.nav_stop, onStop)
                NavigationState.Arrived -> {
                    ArrivedCard(Modifier.padding(bottom = 4.dp), flat = true)
                    if (ev != null) com.smsoft.carnavigationhelper.ui.ev.EvBannerLines(ev, onEvContinue)
                    StopRow(R.string.nav_pick_back, onStop)
                }
                is NavigationState.Error -> {
                    val text = when (state.error) {
                        NavError.NO_TILES -> stringResource(
                            R.string.nav_error_no_tiles,
                            RoutingFiles.routingDir(context).absolutePath
                        )
                        NavError.NO_ROUTE -> stringResource(R.string.nav_error_no_route)
                        NavError.FAILED -> stringResource(R.string.nav_error_failed, state.message ?: "")
                        NavError.NO_LOCATION -> stringResource(R.string.nav_error_no_location)
                    }
                    Text(text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyLarge)
                    StopRow(R.string.nav_pick_back, onStop)
                }
                is NavigationState.Navigating -> Unit
            }
        }
    }
}

@Composable
private fun TextWithButton(textRes: Int, labelRes: Int, onStop: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(textRes), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        if (labelRes == R.string.nav_stop) {
            Button(onClick = onStop, modifier = Modifier.heightIn(min = 56.dp)) { Text(stringResource(labelRes)) }
        } else {
            TextButton(onClick = onStop, modifier = Modifier.heightIn(min = 56.dp)) { Text(stringResource(labelRes)) }
        }
    }
}

@Composable
private fun StopRow(labelRes: Int, onStop: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        if (labelRes == R.string.nav_stop) {
            Button(onClick = onStop, modifier = Modifier.heightIn(min = 56.dp)) { Text(stringResource(labelRes)) }
        } else {
            TextButton(onClick = onStop, modifier = Modifier.heightIn(min = 56.dp)) { Text(stringResource(labelRes)) }
        }
    }
}
