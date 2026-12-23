package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxSize
import com.smsoft.carnavigationhelper.ui.composable.topOverlayInsets
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.smsoft.carnavigationhelper.R
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.History
import androidx.compose.material3.IconButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import com.smsoft.carnavigationhelper.nav.search.HistoryEntry
import com.smsoft.carnavigationhelper.nav.search.PlaceResult
import com.smsoft.carnavigationhelper.nav.search.PlaceSearchUiState

/**
 * The closed search: a compact field at the top left of the idle map (a magnifier and "Search"). It fills the slot
 * the layout gives it; a tap opens the search panel.
 */
@Composable
fun PlaceSearchButton(onClick: () -> Unit, modifier: Modifier = Modifier, textDp: Float = 22f, scale: Float = 1f) {
    val colors = cardColors()
    androidx.compose.material3.Surface(
        onClick = onClick,
        modifier = modifier.fillMaxSize(),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(percent = 50),
        color = colors.background,
        shadowElevation = 4.dp,
    ) {
        androidx.compose.foundation.layout.Row(
            Modifier.padding(horizontal = (18f * scale).dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.Search, contentDescription = null, tint = colors.subText, modifier = Modifier.size((30f * scale).dp))
            Text(
                stringResource(R.string.search_button),
                color = colors.subText,
                fontSize = fixedSp(textDp),
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = (10f * scale).dp),
            )
        }
    }
}

/** The open search: field, hints and large result rows. [onClose] leaves the search. */
@Composable
fun PlaceSearchPanel(
    state: PlaceSearchUiState,
    onQuery: (String) -> Unit,
    onChoose: (PlaceResult) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    history: List<HistoryEntry> = emptyList(),
    onChooseHistory: (HistoryEntry) -> Unit = {},
    onDeleteHistory: (HistoryEntry) -> Unit = {},
    onClearHistory: () -> Unit = {},
    onlineEnabled: Boolean = true,
    onTurnOnOnline: () -> Unit = {},
) {
    Surface(
        modifier = modifier.topOverlayInsets().padding(8.dp).fillMaxWidth()
            .heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.8f).dp),
        shape = MaterialTheme.shapes.large,
        tonalElevation = 6.dp,
        shadowElevation = 4.dp,
    ) {
        Column(Modifier.padding(12.dp)) {
            OutlinedTextField(
                value = state.query,
                onValueChange = onQuery,
                singleLine = true,
                label = { Text(stringResource(R.string.search_hint)) },
                modifier = Modifier.fillMaxWidth(),
            )
            when {
                state.noData -> Text(
                    stringResource(R.string.search_no_data),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
                state.onlineError && !state.searching -> Text(
                    stringResource(R.string.search_online_error),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
                state.noMatch && !state.searching -> Text(
                    stringResource(R.string.search_no_results),
                    modifier = Modifier.padding(vertical = 12.dp),
                )
                SearchPanelRules.showHistory(state.query, history.size, state.noData) -> SearchHistoryList(
                    history = history,
                    onChoose = onChooseHistory,
                    onDelete = onDeleteHistory,
                    onClear = onClearHistory,
                    modifier = Modifier.weight(1f, fill = false),
                )
                else -> LazyColumn(Modifier.weight(1f, fill = false)) {
                    items(state.results, key = { "${it.id}:${it.point.lat}:${it.point.lon}" }) { r ->
                        Column(
                            Modifier.fillMaxWidth().clickable { onChoose(r) }.padding(vertical = 14.dp, horizontal = 4.dp)
                        ) {
                            Text(r.title, style = MaterialTheme.typography.titleLarge)
                            val subtitle = if (r.online) {
                                listOf(r.subtitle, stringResource(R.string.search_online_mark))
                                    .filter { it.isNotEmpty() }.joinToString(" \u00B7 ")
                            } else {
                                r.subtitle
                            }
                            if (subtitle.isNotEmpty()) Text(subtitle, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
            // Offline found nothing (or no address data) and the online search is off: a short hint with a one-tap switch
            if (SearchPanelRules.showOnlineHint(state, onlineEnabled)) {
                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text(
                        stringResource(R.string.search_online_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = onTurnOnOnline, modifier = Modifier.heightIn(min = 56.dp)) {
                        Text(stringResource(R.string.search_online_turn_on))
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onClose, modifier = Modifier.heightIn(min = 56.dp)) { Text(stringResource(R.string.nav_pick_back)) }
            }
        }
    }
}

/** When the search panel shows the recent destinations instead of results (pure, unit-tested). */
object SearchPanelRules {
    /** Only while nothing is typed, there is something to show, and the offline data is there to route with. */
    fun showHistory(query: String, historySize: Int, noData: Boolean): Boolean =
        !noData && query.isBlank() && historySize > 0

    /**
     * The "turn on online search" hint: only while the online search is off and the offline search is done and found nothing
     * for a typed query, or there is no address data at all. Never turns anything on by itself.
     */
    fun showOnlineHint(state: PlaceSearchUiState, onlineEnabled: Boolean): Boolean =
        !onlineEnabled && !state.searching && (state.noData || (state.noMatch && state.query.isNotBlank()))
}

// The recent destinations, newest first: a tap navigates there, the X removes one entry, the last row removes all
@Composable
private fun SearchHistoryList(
    history: List<HistoryEntry>,
    onChoose: (HistoryEntry) -> Unit,
    onDelete: (HistoryEntry) -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(modifier) {
        item(key = "title") {
            Text(
                stringResource(R.string.search_history_title),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 12.dp, start = 4.dp),
            )
        }
        items(history, key = { "${it.timestampMs}:${it.lat}:${it.lon}" }) { entry ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable { onChoose(entry) }.padding(start = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.History, contentDescription = null, modifier = Modifier.size(28.dp))
                Column(Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Text(
                        entry.name.ifBlank { entry.address },
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (entry.address.isNotBlank() && entry.name.isNotBlank()) {
                        Text(
                            entry.address,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                IconButton(onClick = { onDelete(entry) }, modifier = Modifier.size(56.dp)) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.search_history_delete))
                }
            }
        }
        item(key = "clear") {
            TextButton(onClick = onClear, modifier = Modifier.heightIn(min = 56.dp)) {
                Icon(Icons.Default.Delete, contentDescription = null)
                Text(stringResource(R.string.search_history_clear), modifier = Modifier.padding(start = 8.dp))
            }
        }
    }
}
