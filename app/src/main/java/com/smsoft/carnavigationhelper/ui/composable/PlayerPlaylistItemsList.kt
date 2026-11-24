package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.smsoft.carnavigationhelper.data.database.entity.Song
import com.smsoft.carnavigationhelper.nav.PlayerMetrics

/** The rows of the playlist. Lazy with stable keys, so a long library scrolls smoothly. */
@Composable
fun PlayerPlaylistItemsList(
    modifier: Modifier = Modifier,
    items: List<Song>,
    selectedItemId: Long,
    metrics: PlayerMetrics,
    onPlay: (Song) -> Unit,
    onDislike: (Song) -> Unit
) {
    val listState = rememberLazyListState()

    LaunchedEffect(selectedItemId) {
        val index = items.indexOfFirst { it.id == selectedItemId }
        // A song that is on the screen already (a tapped row) stays where it is
        val shown = listState.layoutInfo.visibleItemsInfo.any {
            it.index == index && it.offset >= 0 && it.offset + it.size <= listState.layoutInfo.viewportEndOffset
        }
        if (index >= 0 && !shown) {
            listState.scrollToItem(index)
        }
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(8.dp),
        state = listState
    ) {
        items(items.size, key = { items[it].id }, contentType = { 0 }) { index ->
            val item = items[index]
            PlaylistItem(
                item = item,
                isSelected = item.id == selectedItemId,
                metrics = metrics,
                onPlay = { onPlay(item) },
                onDislike = { onDislike(item) }
            )
        }
    }
}
