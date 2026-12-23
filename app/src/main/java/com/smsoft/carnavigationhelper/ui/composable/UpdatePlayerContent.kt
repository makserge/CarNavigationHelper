package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.smsoft.carnavigationhelper.R
import kotlin.time.Duration.Companion.milliseconds

/** The library: "n tracks · duration · size" and the Rescan / Stop button. */
@Composable
fun UpdatePlayerContent(
    isPlaylistUpdating: Boolean,
    audioFilesCount: String,
    audioFilesDuration: Long,
    audioFilesSize: Long,
    onClick: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        SettingsHeader(stringResource(R.string.current_playlist))
        StatusLine(
            stringResource(
                R.string.library_summary,
                audioFilesCount,
                formatDuration(audioFilesDuration),
                stringResource(R.string.gb, (audioFilesSize.toDouble() / (1024 * 1024 * 1024))),
            )
        )
        if (isPlaylistUpdating) {
            Row(
                modifier = Modifier.padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 3.dp)
                StatusLine(
                    stringResource(R.string.updating),
                    modifier = Modifier.padding(start = 12.dp),
                )
            }
            ActionButtons {
                SettingsButton(text = stringResource(R.string.stop_scan), onClick = onStop)
            }
        } else {
            ActionButtons {
                SettingsButton(
                    text = stringResource(R.string.update_content),
                    onClick = onClick,
                    icon = Icons.Default.Refresh,
                )
            }
        }
    }
}

private fun formatDuration(duration: Long): String {
    return duration.milliseconds.toComponents { hours, minutes, seconds, _ ->
        "%02d:%02d:%02d".format(hours, minutes, seconds)
    }
}
