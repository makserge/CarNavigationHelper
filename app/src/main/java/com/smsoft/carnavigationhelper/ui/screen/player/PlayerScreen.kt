package com.smsoft.carnavigationhelper.ui.screen.player

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.nav.LayoutMode
import com.smsoft.carnavigationhelper.nav.NavLayout
import com.smsoft.carnavigationhelper.nav.PlayerLayout
import com.smsoft.carnavigationhelper.nav.PlayerMetrics
import com.smsoft.carnavigationhelper.ui.composable.InterfaceSizeViewModel
import com.smsoft.carnavigationhelper.ui.composable.NavTextScale
import com.smsoft.carnavigationhelper.ui.composable.Player
import com.smsoft.carnavigationhelper.ui.composable.screenColors
import com.smsoft.carnavigationhelper.ui.screen.main.NowPlayingViewModel

/**
 * The player in the look of the map cards and the settings: day and night colours of the app, sizes from the screen
 * and the setting "Interface size" ([PlayerLayout]). Back sits at the top left, where the settings screen has it.
 * There is no settings button here: the settings open from the button column of the map.
 */
@Composable
fun PlayerScreen(
    hidden: Boolean = false,
    onBack: () -> Unit,
    onPlay: () -> Unit
) {
    val viewModel: PlayerViewModel = hiltViewModel()

    // onPlay runs once per back stack entry, also when the activity is recreated (e.g. rotation)
    val playbackStarted by viewModel.playbackStarted.collectAsStateWithLifecycle()
    val playbackError by viewModel.playbackError.collectAsStateWithLifecycle()
    var isPlayHandled by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(playbackStarted) {
        if (playbackStarted && !isPlayHandled) {
            isPlayHandled = true
            onPlay()
        }
    }

    // The launch player (hidden) must not hold the start dialog back when the music is slow or fails to start
    LaunchedEffect(hidden) {
        if (hidden) {
            kotlinx.coroutines.delay(4_000)
            if (!isPlayHandled) {
                isPlayHandled = true
                onPlay()
            }
        }
    }

    // The loaded song with its cover, read the same way as for the song bar of the map
    val nowPlayingViewModel: NowPlayingViewModel = hiltViewModel()
    val nowPlaying by nowPlayingViewModel.state.collectAsStateWithLifecycle()
    val sizeViewModel: InterfaceSizeViewModel = hiltViewModel()
    val interfacePercent by sizeViewModel.percent.collectAsStateWithLifecycle(
        initialValue = NavLayout.INTERFACE_PERCENT_DEFAULT,
    )

    // While it only starts the music behind the map the screen is invisible, but an error must stay visible
    val invisible = hidden && playbackError == null
    val configuration = LocalConfiguration.current
    val mode = NavLayout.layoutMode(configuration.screenWidthDp.toFloat(), configuration.screenHeightDp.toFloat())
    val wide = mode == LayoutMode.WIDE_LANDSCAPE
    val colors = screenColors()
    Surface(
        modifier = Modifier.fillMaxSize().alpha(if (invisible) 0f else 1f),
        color = colors.background,
        contentColor = colors.text,
    ) {
        // The scale comes from the whole window (as over the map); what is drawn must fit the part inside the status
        // bar, the navigation bar and the display cutout
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val windowWidth = maxWidth.value
            val windowHeight = maxHeight.value
        BoxWithConstraints(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout)),
        ) {
            val metrics = PlayerLayout.metrics(
                mode, maxWidth.value, maxHeight.value, NavLayout.interfaceScale(interfacePercent), windowWidth, windowHeight,
            )
            // The loading and "no items" texts take their sizes and the accent from here
            MaterialTheme(colorScheme = MaterialTheme.colorScheme.copy(primary = colors.accent, error = colors.error)) {
                NavTextScale(wide, metrics.scale) {
                    Player(
                        modifier = Modifier.fillMaxSize(),
                        viewModel = viewModel,
                        nowPlaying = nowPlaying,
                        error = playbackError,
                        wide = wide,
                        metrics = metrics,
                        // The player that only starts the music behind the map draws nothing, so no spectrum runs
                        visualizer = !invisible,
                        header = { PlayerHeader(metrics, onBack) },
                    )
                }
            }
        }
        }
    }
}

// Back and the screen title, placed like the head of the settings rail
@Composable
private fun PlayerHeader(metrics: PlayerMetrics, onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 8.dp, top = 4.dp, end = 8.dp).heightIn(min = metrics.headerDp.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(modifier = Modifier.size(metrics.headerDp.dp), onClick = onBack) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.back),
            )
        }
        Text(
            stringResource(R.string.player),
            fontSize = metrics.titleSp.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
