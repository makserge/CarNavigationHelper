package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.nav.NavLayout
import com.smsoft.carnavigationhelper.nav.NavMetrics
import com.smsoft.carnavigationhelper.ui.screen.main.NowPlayingUi

/**
 * The song that is loaded in the player as one pill over the map: a music note and the title on one line. The pill
 * fills its slot, which is half of the screen width ([NavLayout.INFORMER_WIDTH_FRACTION]); a longer title scrolls
 * sideways. No controls and no progress (nothing changes while a song plays, so nothing recomposes). The whole pill
 * is one tap target (at least 48 dp high) that opens the player.
 */
@Composable
fun NowPlayingInformer(
    ui: NowPlayingUi,
    metrics: NavMetrics,
    onOpenPlayer: () -> Unit,
    /** Where the pill sits in the height of its slot (it fills the width). */
    alignment: Alignment = Alignment.Center,
    modifier: Modifier = Modifier,
) {
    val colors = cardColors()
    val cd = stringResource(R.string.now_playing_cd, listOf(ui.title, ui.artist).filter { it.isNotEmpty() }.joinToString(", "))
    val hint = stringResource(R.string.now_playing_open_player)
    Box(modifier.fillMaxWidth(), contentAlignment = alignment) {
        // The tap target is the pill (as wide as the slot, at least 48 dp high)
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = NavLayout.MAP_MIN_TOUCH_DP.dp)
                .clickable(role = Role.Button, onClickLabel = hint, onClick = onOpenPlayer)
                .semantics(mergeDescendants = true) { contentDescription = "$cd. $hint" },
            contentAlignment = Alignment.Center,
        ) {
        Surface(
            // As wide as the slot, whatever the length of the title
            modifier = Modifier.fillMaxWidth().height(metrics.informerHeightDp.dp),
            shape = RoundedCornerShape(percent = 50),
            color = colors.background,
            shadowElevation = 4.dp,
        ) {
            Row(Modifier.padding(horizontal = (16f * metrics.scale).dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Default.MusicNote,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(metrics.pillIconDp.dp),
                )
                Text(
                    songText(ui.title, ui.artist, colors.text),
                    color = colors.text,
                    fontSize = fixedSp(metrics.informerTextDp),
                    fontWeight = FontWeight.Normal,
                    maxLines = 1,
                    softWrap = false,
                    // Too long: the line scrolls sideways (after a short pause) instead of being cut off
                    overflow = TextOverflow.Clip,
                    modifier = Modifier.weight(1f).basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 1500, velocity = 40.dp).padding(start = (8f * metrics.scale).dp),
                )
            }
        }
        }
    }
}

/** "Artist - Title" in regular weight, the artist slightly softer (shared by the pill and the bar). */
internal fun songText(title: String, artist: String, color: androidx.compose.ui.graphics.Color) = buildAnnotatedString {
    val line = com.smsoft.carnavigationhelper.nav.NowPlayingLogic.songLine(title, artist)
    if (line.artistPart.isNotEmpty()) {
        withStyle(SpanStyle(fontWeight = FontWeight.Normal, color = color.copy(alpha = 0.8f))) { append(line.artistPart) }
    }
    withStyle(SpanStyle(fontWeight = FontWeight.Normal)) { append(line.title) }
}
