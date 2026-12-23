package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.smsoft.carnavigationhelper.R

/** The music folder: a row with the path as its description; a tap opens the folder picker. */
@Composable
fun PlayerPlaylistPath(
    path: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    NavRow(
        title = stringResource(R.string.player_playlist_path),
        description = path,
        onClick = onClick,
    )
}
