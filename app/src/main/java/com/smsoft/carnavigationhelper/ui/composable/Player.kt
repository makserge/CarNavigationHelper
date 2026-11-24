package com.smsoft.carnavigationhelper.ui.composable

import LoadingCircleWithText
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.TrackInfo
import com.smsoft.carnavigationhelper.data.database.entity.Song
import com.smsoft.carnavigationhelper.nav.PlayerLayout
import com.smsoft.carnavigationhelper.nav.PlayerMetrics
import com.smsoft.carnavigationhelper.ui.screen.main.NowPlayingUi
import com.smsoft.carnavigationhelper.ui.screen.player.PlayerViewModel
import com.smsoft.carnavigationhelper.ui.screen.player.UIState
import com.smsoft.carnavigationhelper.ui.viz.SpectrumCard

/**
 * The player below its header. Wide car screen: the playing song, the progress bar and the big buttons at the left,
 * the playlist as a card at the right. Portrait: the same parts one above the other, the playlist last.
 * [nowPlaying] is the song as the bar over the map shows it (title, artist, cover); [error] is the message of a
 * player that has no song it can open.
 */
@Composable
fun Player(
    modifier: Modifier,
    viewModel: PlayerViewModel,
    nowPlaying: NowPlayingUi,
    error: String?,
    wide: Boolean,
    metrics: PlayerMetrics,
    /** The spectrum of the music is shown; false for the player that only starts the music behind the map. */
    visualizer: Boolean = true,
    /** Back and the screen title: above the left part on the wide screen, so the playlist has the full height. */
    header: @Composable () -> Unit,
) {
    val state = viewModel.uiState.collectAsStateWithLifecycle()
    val items = viewModel.playerPlaylist.collectAsStateWithLifecycle(
        initialValue = null
    )

    LaunchedEffect(Unit) {
        viewModel.onStart()
    }

    val player = viewModel.player
    when {
        state.value == UIState.Initial || player == null -> Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
            header()
            error?.let { ErrorLine(it, metrics, Modifier.padding(horizontal = 24.dp)) }
            LoadingCircleWithText()
        }
        wide -> Row(modifier) {
            Column(Modifier.weight(1f - PlayerLayout.PLAYLIST_FRACTION).fillMaxHeight()) {
                header()
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(start = PlayerLayout.SIDE_WIDE_DP.dp, end = PlayerLayout.GAP_DP.dp, bottom = metrics.edgeDp.dp),
                    // What the height leaves is shared between the three blocks
                    verticalArrangement = Arrangement.SpaceEvenly,
                ) {
                    PlayerMainBlocks(viewModel, player, nowPlaying, error, metrics)
                }
            }
            // The right part: the spectrum above the playlist
            Column(
                modifier = Modifier
                    .weight(PlayerLayout.PLAYLIST_FRACTION)
                    .fillMaxHeight()
                    .padding(top = metrics.edgeDp.dp, end = metrics.edgeDp.dp, bottom = metrics.edgeDp.dp),
                verticalArrangement = Arrangement.spacedBy(metrics.gapDp.dp),
            ) {
                if (visualizer) SpectrumCard(rememberIsPlaying(player), Modifier.fillMaxWidth().weight(SPECTRUM_SHARE))
                Playlist(
                    modifier = Modifier.fillMaxWidth().weight(1f - SPECTRUM_SHARE),
                    items = items.value,
                    viewModel = viewModel,
                    metrics = metrics,
                )
            }
        }
        else -> Column(modifier) {
            header()
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = PlayerLayout.SIDE_PORTRAIT_DP.dp),
                verticalArrangement = Arrangement.spacedBy(metrics.gapDp.dp),
            ) {
                PlayerMainBlocks(viewModel, player, nowPlaying, error, metrics)
                if (visualizer) SpectrumCard(rememberIsPlaying(player), Modifier.fillMaxWidth().height(SPECTRUM_PORTRAIT_DP.dp))
            }
            Playlist(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(metrics.edgeDp.dp),
                items = items.value,
                viewModel = viewModel,
                metrics = metrics,
            )
        }
    }
}

// Wide screen: the share of the right part's height the spectrum takes; phone: its height below the buttons
private const val SPECTRUM_SHARE = 0.35f
private const val SPECTRUM_PORTRAIT_DP = 96

// True while the player plays: the spectrum runs only then
@Composable
private fun rememberIsPlaying(player: Player): Boolean {
    var playing by remember(player) { mutableStateOf(player.isPlaying) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    return playing
}

// The playing song, the progress bar and the buttons, one above the other in the column of the caller
@Composable
private fun PlayerMainBlocks(
    viewModel: PlayerViewModel,
    player: Player,
    nowPlaying: NowPlayingUi,
    error: String?,
    metrics: PlayerMetrics,
) {
    val trackInfo by viewModel.trackInfo.collectAsStateWithLifecycle()
    // The song of the session as the map shows it; until that is known, the line of this screen's own controller
    val title = nowPlaying.title.ifEmpty { viewModel.trackTitle.value }
    val artist = if (nowPlaying.title.isEmpty()) "" else nowPlaying.artist
    NowPlayingBlock(title, artist, nowPlaying.cover, trackInfo?.let { formatTrackInfo(it) }.orEmpty(), error, metrics)
    AudioPlayerProgress(
        modifier = Modifier.fillMaxWidth(),
        progress = viewModel.trackProgress.floatValue,
        currentPosition = viewModel.trackCurrentPosition.longValue,
        duration = viewModel.trackDuration.longValue,
        metrics = metrics,
        onSeek = { viewModel.seekTo(it) },
    )
    AudioPlayerControls(
        player = player,
        metrics = metrics,
        shuffleOn = viewModel.shuffleEnabled.value,
        onShuffle = { viewModel.toggleShuffle() },
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * The cover (or a music note on a tile when the song has none), beside it "Artist – Title" on one line that scrolls
 * sideways when it is too long, and under it the codec line or, when the player can not play, its message.
 */
@Composable
private fun NowPlayingBlock(
    title: String,
    artist: String,
    cover: ImageBitmap?,
    info: String,
    error: String?,
    metrics: PlayerMetrics,
) {
    val colors = screenColors()
    val songCd = stringResource(R.string.now_playing_cd, listOf(title, artist).filter { it.isNotEmpty() }.joinToString(", "))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val tile = Modifier.size(metrics.coverDp.dp).clip(RoundedCornerShape((16f * metrics.scale).dp))
        if (cover != null) {
            Image(cover, contentDescription = null, modifier = tile, contentScale = ContentScale.Crop)
        } else {
            Box(tile.background(colors.card), contentAlignment = Alignment.Center) {
                Icon(
                    Icons.Default.MusicNote,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size((metrics.coverDp * 0.5f).dp),
                )
            }
        }
        Column(Modifier.weight(1f).padding(start = (16f * metrics.scale).dp)) {
            Text(
                songText(title, artist, colors.text),
                color = colors.text,
                fontSize = metrics.titleSp.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                softWrap = false,
                // Too long: the line scrolls sideways (after a short pause) instead of being cut off
                overflow = TextOverflow.Clip,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = songCd }
                    .basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 1500, velocity = 40.dp),
            )
            if (error != null) {
                // The player has no song it can open: Play tries again, and this goes away once a song plays
                ErrorLine(error, metrics, Modifier.padding(top = 4.dp))
            } else if (info.isNotEmpty()) {
                Text(
                    info,
                    color = colors.subText,
                    fontSize = metrics.smallSp.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun ErrorLine(message: String, metrics: PlayerMetrics, modifier: Modifier = Modifier) {
    Text(
        message,
        modifier = modifier,
        color = screenColors().error,
        fontSize = metrics.smallSp.sp,
        lineHeight = (metrics.smallSp * 1.25f).sp,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

// The playlist in a card of the app (rounded, raised, outlined at night); empty until the table has been read
@Composable
private fun Playlist(
    modifier: Modifier,
    items: List<Song>?,
    viewModel: PlayerViewModel,
    metrics: PlayerMetrics,
) {
    val colors = screenColors()
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(metrics.radiusDp.dp),
        color = colors.card,
        contentColor = colors.text,
        border = colors.border,
        shadowElevation = 4.dp,
    ) {
        if (items != null) {
            if (items.isNotEmpty()) {
                PlayerPlaylistItemsList(
                    modifier = Modifier.fillMaxSize(),
                    items = items,
                    selectedItemId = viewModel.trackCurrentMediaId.longValue,
                    metrics = metrics,
                    onPlay = { viewModel.playSong(it) },
                    onDislike = { viewModel.dislike(it) }
                )
            } else {
                NoItems(
                    modifier = Modifier,
                    title = stringResource(R.string.no_player_items),
                )
            }
        }
    }
}

// e.g. "FLAC · 905 kbps", unknown parts are left out
private fun formatTrackInfo(info: TrackInfo): String {
    val parts = mutableListOf<String>()
    if (info.codec.isNotEmpty()) parts.add(info.codec)
    if (info.bitrateKbps > 0) parts.add("${info.bitrateKbps} kbps")
    return parts.joinToString(" · ")
}
