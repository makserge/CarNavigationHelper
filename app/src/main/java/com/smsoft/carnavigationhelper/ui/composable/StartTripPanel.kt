package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Work
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.LocationType
import com.smsoft.carnavigationhelper.ui.screen.main.StartCountdownRules

/**
 * The start dialog "Start automatic trip", in the look of the cards over the map (day / night). From top to bottom:
 * the title, the route that was chosen automatically (information only, there is nothing to choose), the progress bar
 * with the seconds that are left, and the one button "Cancel".
 *
 * Call it inside [NavTextScale], which sets the type sizes for the car screen.
 */
@Composable
fun StartTripPanel(
    /** The automatically chosen route; [LocationType.UNKNOWN] shows no route row. */
    route: LocationType,
    /** WAITING (position not known yet), COUNTDOWN or PROBLEM (the reason is shown, the button closes the dialog). */
    state: StartCountdownRules.Dialog = StartCountdownRules.Dialog.COUNTDOWN,
    problem: StartCountdownRules.StartProblem? = null,
    /** The GPS provider is switched off: a warning line while waiting. */
    gpsOff: Boolean = false,
    remainingSeconds: Int,
    totalSeconds: Int,
    onCancel: () -> Unit,
    /** PROBLEM only: a button above "Close" that starts the trip to the home place; null shows none. */
    onGoHome: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    /** Scale of the map overlay ([com.smsoft.carnavigationhelper.nav.NavMetrics.scale]). */
    scale: Float = 1f,
) {
    val colors = screenColors()
    val s = scale.coerceIn(0.85f, 1.5f)
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape((22f * s).dp),
        color = colors.card,
        contentColor = colors.text,
        border = colors.border,
        shadowElevation = 8.dp,
    ) {
        Column(Modifier.padding((20f * s).dp)) {
            Text(
                stringResource(R.string.start_trip_title),
                modifier = Modifier.fillMaxWidth().semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val routeLabel = when (route) {
                LocationType.HOME -> R.string.go_to_home_button
                LocationType.WORK -> R.string.go_to_work_button
                LocationType.UNKNOWN -> null
            }
            if (state == StartCountdownRules.Dialog.PROBLEM && problem != null) {
                Text(
                    stringResource(problemText(problem)),
                    modifier = Modifier.fillMaxWidth().padding(top = (14f * s).dp),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            } else if (state == StartCountdownRules.Dialog.WAITING) {
                Text(
                    stringResource(R.string.start_trip_waiting),
                    modifier = Modifier.fillMaxWidth().padding(top = (14f * s).dp),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = colors.text,
                )
                if (gpsOff) {
                    Text(
                        stringResource(R.string.start_hint_gps_off),
                        modifier = Modifier.fillMaxWidth().padding(top = (8f * s).dp),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                androidx.compose.material3.LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().padding(top = (16f * s).dp).height((14f * s).dp).clip(RoundedCornerShape(percent = 50)),
                    color = colors.accent,
                    trackColor = colors.track,
                )
            }
            if (state == StartCountdownRules.Dialog.COUNTDOWN && routeLabel != null) {
                Row(Modifier.fillMaxWidth().padding(top = (14f * s).dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size((56f * s).dp).background(colors.accent, CircleShape), contentAlignment = Alignment.Center) {
                        Icon(
                            if (route == LocationType.HOME) Icons.Default.Home else Icons.Default.Work,
                            contentDescription = null,
                            tint = colors.onAccent,
                            modifier = Modifier.size((32f * s).dp),
                        )
                    }
                    Text(
                        stringResource(routeLabel),
                        modifier = Modifier.weight(1f).padding(start = (16f * s).dp),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = colors.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            val barShape = RoundedCornerShape(percent = 50)
            val barHeight = (14f * s).dp
            // The bar empties with the time that is left; the step of a second is drawn as a steady movement
            val fraction by animateFloatAsState(
                targetValue = StartCountdownRules.progress(remainingSeconds, totalSeconds),
                animationSpec = tween(durationMillis = 1000, easing = LinearEasing),
                label = "startCountdown",
            )
            val cd = stringResource(R.string.start_trip_countdown_cd, remainingSeconds)
            if (state == StartCountdownRules.Dialog.COUNTDOWN) Row(
                Modifier.fillMaxWidth().padding(top = (16f * s).dp).clearAndSetSemantics { contentDescription = cd },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f).height(barHeight).clip(barShape).background(colors.track)) {
                    Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(colors.accent, barShape))
                }
                Text(
                    stringResource(R.string.start_trip_seconds, remainingSeconds),
                    modifier = Modifier.widthIn(min = (76f * s).dp).padding(start = (14f * s).dp),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = colors.text,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            // The buttons of the settings: the same theme, shape, height and type
            com.smsoft.carnavigationhelper.ui.screen.settings.SettingsTheme {
                Column(Modifier.fillMaxWidth().padding(top = (18f * s).dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (state == StartCountdownRules.Dialog.PROBLEM && onGoHome != null) {
                        SettingsButton(
                            text = stringResource(R.string.start_trip_go_home),
                            onClick = onGoHome,
                            primary = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    SettingsButton(
                        text = stringResource(if (state == StartCountdownRules.Dialog.PROBLEM) R.string.start_trip_close else R.string.start_trip_cancel),
                        onClick = onCancel,
                        primary = state != StartCountdownRules.Dialog.PROBLEM || onGoHome == null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

private fun problemText(problem: StartCountdownRules.StartProblem): Int = when (problem) {
    StartCountdownRules.StartProblem.NOT_SET -> R.string.start_problem_not_set
    StartCountdownRules.StartProblem.TARGET_WORK_MISSING -> R.string.start_problem_work_missing
    StartCountdownRules.StartProblem.TARGET_HOME_MISSING -> R.string.start_problem_home_missing
    StartCountdownRules.StartProblem.NO_FIX -> R.string.start_problem_no_fix
    StartCountdownRules.StartProblem.ELSEWHERE -> R.string.start_problem_elsewhere
    StartCountdownRules.StartProblem.LOCATION_FAILED -> R.string.start_problem_location_failed
}
