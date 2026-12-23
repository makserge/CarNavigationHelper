package com.smsoft.carnavigationhelper.ui.screen.blacklist

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import com.smsoft.carnavigationhelper.ui.composable.SettingsDimens
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.database.entity.Song
import com.smsoft.carnavigationhelper.ui.composable.NoItems
import com.smsoft.carnavigationhelper.ui.composable.formatTitle

// Songs blacklisted by Next or the dislike button (a page of the "Music" tab of the settings). A rescan keeps them
// while their files are there
@Composable
fun BlacklistContent(modifier: Modifier = Modifier) {
    val viewModel: BlacklistViewModel = hiltViewModel()
    // null until loaded, so "No blacklisted tracks" doesn't flash up first
    val blacklist by viewModel.blacklist.collectAsStateWithLifecycle<List<Song>?>(
        initialValue = null
    )

    blacklist?.let { songs ->
        if (songs.isEmpty()) {
            NoItems(
                modifier = modifier,
                title = stringResource(R.string.no_blacklisted_tracks)
            )
        } else {
            LazyColumn(
                modifier = modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = SettingsDimens.PagePad, end = SettingsDimens.PagePad, bottom = SettingsDimens.PagePad),
            ) {
                items(songs, key = { it.id }) { song ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = SettingsDimens.RowMin)
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            modifier = Modifier.weight(1f).padding(end = SettingsDimens.TextEnd),
                            text = formatTitle(song),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        IconButton(
                            modifier = Modifier.size(56.dp),
                            onClick = { viewModel.removeFromBlacklist(song) }
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = stringResource(R.string.remove_from_blacklist)
                            )
                        }
                    }
                }
            }
        }
    }
}
