package com.smsoft.carnavigationhelper.ui.composable

import androidx.annotation.OptIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.compose.state.rememberNextButtonState
import androidx.media3.ui.compose.state.rememberPlayPauseButtonState
import androidx.media3.ui.compose.state.rememberPreviousButtonState
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.nav.PlayerMetrics

/**
 * Previous, play / pause and next as round buttons in the style of the buttons over the map: the big play button in
 * the accent colour, the two smaller ones in the card colour. Sized and spaced for use while driving. The shuffle
 * switch sits at the left of them: filled with the accent while on, an outlined ring while off.
 */
@OptIn(UnstableApi::class)
@Composable
fun AudioPlayerControls(
    player: Player,
    metrics: PlayerMetrics,
    shuffleOn: Boolean,
    onShuffle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = screenColors()
    // The state holders of media3 follow the player (enabled, play or pause) and send the same commands as before
    val previous = rememberPreviousButtonState(player)
    val playPause = rememberPlayPauseButtonState(player)
    val next = rememberNextButtonState(player)
    Box(modifier, contentAlignment = Alignment.Center) {
    ShuffleButton(shuffleOn, onShuffle, metrics, Modifier.align(Alignment.CenterStart))
    Row(
        horizontalArrangement = Arrangement.spacedBy(metrics.buttonGapDp.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TransportButton(
            icon = Icons.Default.SkipPrevious,
            cd = stringResource(R.string.player_previous),
            enabled = previous.isEnabled,
            onClick = previous::onClick,
            size = metrics.skipDp.dp,
            iconSize = metrics.skipIconDp.dp,
            background = colors.card,
            tint = colors.text,
            border = colors.border,
        )
        TransportButton(
            icon = if (playPause.showPlay) Icons.Default.PlayArrow else Icons.Default.Pause,
            cd = stringResource(if (playPause.showPlay) R.string.player_play else R.string.player_pause),
            enabled = playPause.isEnabled,
            onClick = playPause::onClick,
            size = metrics.playDp.dp,
            iconSize = metrics.playIconDp.dp,
            background = colors.accent,
            tint = colors.onAccent,
            border = null,
        )
        TransportButton(
            icon = Icons.Default.SkipNext,
            cd = stringResource(R.string.player_next),
            enabled = next.isEnabled,
            onClick = next::onClick,
            size = metrics.skipDp.dp,
            iconSize = metrics.skipIconDp.dp,
            background = colors.card,
            tint = colors.text,
            border = colors.border,
        )
    }
    }
}

@Composable
private fun ShuffleButton(on: Boolean, onToggle: () -> Unit, metrics: PlayerMetrics, modifier: Modifier = Modifier) {
    val colors = screenColors()
    val cd = stringResource(if (on) R.string.player_shuffle_on else R.string.player_shuffle_off)
    Surface(
        checked = on,
        onCheckedChange = { onToggle() },
        modifier = modifier.size(metrics.secondaryDp.dp).semantics { contentDescription = cd; role = Role.Switch },
        shape = CircleShape,
        color = if (on) colors.accent else Color.Transparent,
        border = if (on) null else BorderStroke(2.dp, colors.subText),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                Icons.Default.Shuffle,
                contentDescription = null,
                tint = if (on) colors.onAccent else colors.subText,
                modifier = Modifier.size(metrics.secondaryIconDp.dp),
            )
        }
    }
}

@Composable
private fun TransportButton(
    icon: ImageVector,
    cd: String,
    enabled: Boolean,
    onClick: () -> Unit,
    size: Dp,
    iconSize: Dp,
    background: Color,
    tint: Color,
    border: BorderStroke?,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(size).semantics { contentDescription = cd; role = Role.Button },
        shape = CircleShape,
        color = background,
        border = border,
        shadowElevation = 4.dp,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                icon,
                contentDescription = null,
                // A button the player can not use right now is dimmed
                tint = if (enabled) tint else tint.copy(alpha = 0.4f),
                modifier = Modifier.size(iconSize),
            )
        }
    }
}
