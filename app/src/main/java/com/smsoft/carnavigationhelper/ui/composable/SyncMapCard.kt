package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smsoft.carnavigationhelper.data.transfer.TransferHub
import com.smsoft.carnavigationhelper.nav.IdleWants
import com.smsoft.carnavigationhelper.nav.LayoutMode
import com.smsoft.carnavigationhelper.nav.NavLayout
import com.smsoft.carnavigationhelper.nav.NavMetrics
import com.smsoft.carnavigationhelper.nav.RectDp
import com.smsoft.carnavigationhelper.nav.ScreenDp
import com.smsoft.carnavigationhelper.nav.SyncCardLayout
import com.smsoft.carnavigationhelper.ui.screen.settings.SettingsTab
import com.smsoft.carnavigationhelper.ui.sync.SyncKind
import com.smsoft.carnavigationhelper.ui.sync.SyncProgressRules
import kotlinx.coroutines.delay

/** How long the pill stays after the transfer ended (done, stopped, failed), so the end is seen. */
private const val END_SHOWN_MS = 6_000L

/**
 * The pill of a running music sync or map download on the idle map, placed by [SyncCardLayout]. Shown only while a
 * transfer runs (and a few seconds after its end) and only when [allowed]; with no room it is left out and the
 * settings and the notification still show the progress. A tap opens the settings tab of that transfer ([onOpen]).
 *
 * It collects the progress itself, so only this pill is recomposed while the numbers move.
 */
@Composable
fun SyncMapCard(
    allowed: Boolean,
    mode: LayoutMode,
    screen: ScreenDp,
    metrics: NavMetrics,
    wants: IdleWants,
    onOpen: (SettingsTab) -> Unit,
) {
    val music by TransferHub.musicProgress.collectAsStateWithLifecycle()
    val regions by TransferHub.regionProgress.collectAsStateWithLifecycle()
    val active = SyncProgressRules.mapCardSource(music, regions)
    // The transfer this pill followed while it ran: its end state stays for a moment. A run that ended while the map
    // was not shown leaves nothing here, so an old result never pops up
    var followed by remember { mutableStateOf<SyncKind?>(null) }
    LaunchedEffect(active) {
        if (active != null) {
            followed = active
        } else if (followed != null) {
            delay(END_SHOWN_MS)
            followed = null
        }
    }
    if (!allowed) return
    val kind = active ?: followed ?: return
    val progress = (if (kind == SyncKind.MUSIC) music else regions) ?: return
    val slots = NavLayout.idleSlots(mode, screen, wants, metrics)
    val rect = SyncCardLayout.slot(mode, screen, slots, wants, metrics) ?: return
    // The touch area is at least 48 dp high, the pill inside keeps its height (as the song pill)
    val grow = ((NavLayout.MAP_MIN_TOUCH_DP - rect.height) / 2f).coerceAtLeast(0f)
    Slot(RectDp(rect.left, rect.top - grow, rect.right, rect.bottom + grow), contentAlignment = Alignment.Center) {
        SyncProgressBlock(
            progress = progress,
            kind = kind,
            variant = SyncProgressVariant.COMPACT,
            colors = SyncProgressDefaults.mapColors(),
            compactSizes = SyncCompactSizes(
                heightDp = rect.height,
                textDp = metrics.pillTextDp,
                iconDp = metrics.pillIconDp,
                paddingDp = 16f * metrics.scale,
                barDp = 5f * metrics.scale,
            ),
            onClick = { onOpen(if (kind == SyncKind.MUSIC) SettingsTab.SYNC else SettingsTab.OFFLINE) },
        )
    }
}
