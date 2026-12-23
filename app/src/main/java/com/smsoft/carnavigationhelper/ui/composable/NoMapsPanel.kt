package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.smsoft.carnavigationhelper.R

/**
 * "No offline map installed": the card of the start dialog (same colours, corners and big buttons for the car screen) with
 * the one action that helps ([onGetMaps], opens the offline data settings). There is no way to dismiss it: the app does not work
 * without a map, so it stays until one is installed.
 * Call it inside [NavTextScale].
 */
@Composable
fun NoMapsPanel(
    onGetMaps: () -> Unit,
    modifier: Modifier = Modifier,
    /** Scale of the map overlay ([com.smsoft.carnavigationhelper.nav.NavMetrics.scale]). */
    scale: Float = 1f,
) {
    val colors = screenColors()
    val s = scale.coerceIn(0.85f, 1.5f)
    val buttonShape = RoundedCornerShape((16f * s).dp)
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
                stringResource(R.string.no_maps_title),
                modifier = Modifier.fillMaxWidth().semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                stringResource(R.string.no_maps_text),
                modifier = Modifier.fillMaxWidth().padding(top = (14f * s).dp),
                style = MaterialTheme.typography.titleMedium,
                color = colors.text,
            )
            // The same button as in the settings: its own theme, shape, height and type
            Box(Modifier.fillMaxWidth().padding(top = (18f * s).dp)) {
                com.smsoft.carnavigationhelper.ui.screen.settings.SettingsTheme {
                    SettingsButton(
                        text = stringResource(R.string.no_maps_sync),
                        onClick = onGetMaps,
                        primary = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
