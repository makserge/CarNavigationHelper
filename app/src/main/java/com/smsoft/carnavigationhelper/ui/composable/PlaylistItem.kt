package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ThumbDown
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.database.TrackNames
import com.smsoft.carnavigationhelper.data.database.entity.Song
import com.smsoft.carnavigationhelper.nav.PlayerLayout
import com.smsoft.carnavigationhelper.nav.PlayerMetrics

/**
 * One row of the playlist: "Artist – Title" (as in the song bar of the map), the length at the right and the dislike
 * button. The playing song is a filled row in the accent colour, like the selected tab of the settings. A tap
 * anywhere on the row plays its song.
 */
@Composable
fun PlaylistItem(
    item: Song,
    isSelected: Boolean,
    metrics: PlayerMetrics,
    onPlay: () -> Unit,
    onDislike: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = screenColors()
    val text = if (isSelected) colors.onAccent else colors.text
    // Built once per row and colour, not on every pass of a scroll
    val line = remember(item.id, item.title, item.artist, item.fileName, text) {
        val shown = TrackNames.resolve(item.title, item.artist, item.fileName)
        songText(shown.title, shown.artist.orEmpty(), text)
    }
    val length = remember(item.duration) { PlayerLayout.time(item.duration) }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = metrics.rowDp.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(if (isSelected) colors.accent else Color.Transparent)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.player_play), onClick = onPlay)
            .semantics { selected = isSelected }
            .padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            modifier = Modifier.weight(1f),
            text = line,
            color = text,
            fontSize = metrics.textSp.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            modifier = Modifier.padding(start = 8.dp),
            text = length,
            color = if (isSelected) colors.onAccent else colors.subText,
            fontSize = metrics.smallSp.sp,
            maxLines = 1,
        )
        IconButton(
            onClick = onDislike,
            modifier = Modifier.size(metrics.rowDp.dp)
        ) {
            Icon(
                modifier = Modifier.size((24f * metrics.scale).coerceAtLeast(24f).dp),
                imageVector = Icons.Default.ThumbDown,
                contentDescription = stringResource(R.string.dislike),
                tint = if (isSelected) colors.onAccent else colors.subText,
            )
        }
    }
}

// Also used by the blacklist screen
fun formatTitle(item: Song): String {
    return if (item.artist != null && item.title != null) {
        item.artist + " - " + item.title
    } else item.fileName
}
