package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.nav.PlayerLayout
import com.smsoft.carnavigationhelper.nav.PlayerMetrics

/**
 * The position in the song on one line: the time played, a thick bar that can be grabbed (the slider of the settings,
 * at least 48 dp high for the finger) and the length of the song. Letting go of the bar jumps to that place
 * ([onSeek], position in ms).
 */
@Composable
fun AudioPlayerProgress(
    modifier: Modifier,
    progress: Float,
    currentPosition: Long,
    duration: Long,
    metrics: PlayerMetrics,
    onSeek: (Long) -> Unit,
) {
    val colors = screenColors()
    // While a finger moves the bar it shows the finger, not the player
    var dragged by remember { mutableStateOf<Float?>(null) }
    val shown = dragged ?: progress.coerceIn(0f, 1f)
    val shownPosition = dragged?.let { PlayerLayout.seekPositionMs(it, duration) } ?: currentPosition
    // Digits of one width, so the bar does not move while the time counts
    val timeStyle = TextStyle(color = colors.text, fontSize = metrics.smallSp.sp, fontFeatureSettings = "tnum")
    val cd = stringResource(R.string.player_position)
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(PlayerLayout.time(shownPosition), style = timeStyle, maxLines = 1)
        Slider(
            modifier = Modifier
                .weight(1f)
                .height(metrics.sliderDp.dp)
                .padding(horizontal = metrics.gapDp.dp)
                .semantics { contentDescription = cd },
            value = shown,
            onValueChange = { dragged = it },
            onValueChangeFinished = {
                dragged?.let { onSeek(PlayerLayout.seekPositionMs(it, duration)) }
                dragged = null
            },
            // Nothing to jump to while the length of the song is unknown
            enabled = duration > 0,
            colors = SliderDefaults.colors(
                thumbColor = colors.accent,
                activeTrackColor = colors.accent,
                inactiveTrackColor = colors.track,
                disabledThumbColor = colors.track,
                disabledActiveTrackColor = colors.track,
                disabledInactiveTrackColor = colors.track,
            ),
        )
        Text(PlayerLayout.time(duration), style = timeStyle, maxLines = 1)
    }
}
