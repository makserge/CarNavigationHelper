// Written from SPEC.md and public standards (W3C Web Audio API AnalyserNode, ISO 266 / IEC 61260-1 third-octave
// bands, MIDI note tuning); no third-party code.
package com.smsoft.carnavigationhelper.ui.viz

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.ui.composable.HideSystemBarsInDialog
import com.un4seen.bass.MusicSpectrumSource

/**
 * Black rounded card with the LED spectrum of the music. [playing] is the play state of the player. A tap opens the
 * spectrum full screen; a tap anywhere or Back closes it. While it is open the card itself pauses (one spectrum drawn).
 */
@Composable
fun SpectrumCard(playing: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var fullScreen by rememberSaveable { mutableStateOf(false) }
    val view = remember { SpectrumView(context, MusicSpectrumSource) }
    val openLabel = stringResource(R.string.viz_cd) + ". " + stringResource(R.string.viz_open_full)
    AndroidView(
        factory = {
            view.apply {
                contentDescription = openLabel
                setOnClickListener { fullScreen = true }
            }
        },
        update = { it.setPlaying(playing && !fullScreen) },
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color.Black),
    )
    if (fullScreen) {
        SpectrumFullScreen(playing) { fullScreen = false }
    }
}

/** The spectrum over the whole screen, on black. */
@Composable
private fun SpectrumFullScreen(playing: Boolean, onClose: () -> Unit) {
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        HideSystemBarsInDialog()
        val context = LocalContext.current
        val view = remember { SpectrumView(context, MusicSpectrumSource) }
        val closeLabel = stringResource(R.string.viz_close_full)
        // The edge around the bars closes it too
        Box(
            Modifier.fillMaxSize().background(Color.Black)
                .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onClose),
        ) {
            AndroidView(
                factory = {
                    view.apply {
                        contentDescription = closeLabel
                        setOnClickListener { onClose() }
                    }
                },
                update = { it.setPlaying(playing) },
                modifier = Modifier.fillMaxSize().padding(horizontal = FULL_SCREEN_EDGE_DP.dp, vertical = FULL_SCREEN_EDGE_DP.dp),
            )
        }
    }
}

private const val FULL_SCREEN_EDGE_DP = 16
