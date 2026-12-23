package com.smsoft.carnavigationhelper.ui.screen.usb

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.usb.UsbImportHolder
import com.smsoft.carnavigationhelper.data.usb.UsbImportUi
import com.smsoft.carnavigationhelper.data.usb.UsbPhase
import com.smsoft.carnavigationhelper.data.usb.UsbPlanner
import com.smsoft.carnavigationhelper.data.usb.UsbWatcher
import com.smsoft.carnavigationhelper.ui.composable.NavRow
import com.smsoft.carnavigationhelper.ui.composable.screenColors
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

// The pack the non-modal card "USB update found" is about: a pack on a mounted volume with something new or changed,
// not dismissed, and no import running. Nothing is imported by the card
data class UsbPrompt(val signature: String, val items: Int)

@HiltViewModel
class UsbPromptViewModel @Inject constructor(
    private val watcher: UsbWatcher,
    holder: UsbImportHolder,
) : ViewModel() {
    val prompt: StateFlow<UsbPrompt?> = combine(watcher.scan, watcher.dismissed, holder.state) { scan, dismissed, import ->
        if (import.active) {
            null
        } else {
            scan.readyPacks
                .firstOrNull { UsbPlanner.hasUpdates(it.offers) && it.signature !in dismissed }
                ?.let { UsbPrompt(it.signature, it.offers.count { o -> o.selectedByDefault }) }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // A pack with something to import is on a mounted volume (also after the card was dismissed)
    // An import that runs or waits (also one the app resumed on its own at start): the card shows its progress instead
    // of disappearing, so a running import is never invisible
    val running: StateFlow<UsbImportUi?> = holder.state.map { if (it.active) it else null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val available: StateFlow<Boolean> = watcher.scan.map { scan -> scan.readyPacks.any { UsbPlanner.hasUpdates(it.offers) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun dismiss(signature: String) = watcher.dismiss(signature)
}

/**
 * The card "USB update found" over the idle map, in the look of the cards over the map (day / night): a stick with an
 * update pack is plugged in. Never a dialog, and nothing is imported by it: [onOpen] shows the import screen, "Later"
 * puts the card away. The caller places it (AppNavigation: next to the search field on the wide screen, so the position
 * marker in the middle of the map stays free) and wraps it in NavTextScale; [scale] is the scale of the map overlay
 * (NavMetrics.scale).
 */
@Composable
fun UsbUpdateCard(onOpen: () -> Unit, modifier: Modifier = Modifier, scale: Float = 1f) {
    val viewModel: UsbPromptViewModel = hiltViewModel()
    val prompt by viewModel.prompt.collectAsStateWithLifecycle()
    val running by viewModel.running.collectAsStateWithLifecycle()
    var runningHidden by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    if (running == null) runningHidden = false
    val run = running
    if (run != null) {
        if (runningHidden) return
        val p = run.progress
        val percent = if (p == null || p.totalBytes <= 0) null else (p.totalBytesDone * 100 / p.totalBytes).toInt().coerceIn(0, 100)
        CardBody(
            title = stringResource(R.string.usb_card_running_title),
            subtitle = if (run.phase == UsbPhase.RUNNING && percent != null) stringResource(R.string.usb_card_running_percent, percent)
            else stringResource(R.string.usb_card_running_waiting),
            dismissLabel = stringResource(R.string.usb_card_hide),
            onDismiss = { runningHidden = true },
            openLabel = stringResource(R.string.usb_card_show),
            onOpen = onOpen,
            modifier = modifier,
            scale = scale,
        )
        return
    }
    val current = prompt ?: return
    CardBody(
        title = stringResource(R.string.usb_card_title),
        subtitle = pluralStringResource(R.plurals.usb_card_files, current.items, current.items),
        dismissLabel = stringResource(R.string.usb_card_dismiss),
        onDismiss = { viewModel.dismiss(current.signature) },
        openLabel = stringResource(R.string.usb_card_open),
        onOpen = {
            viewModel.dismiss(current.signature)
            onOpen()
        },
        modifier = modifier,
        scale = scale,
    )
}

@Composable
private fun CardBody(
    title: String,
    subtitle: String,
    dismissLabel: String,
    onDismiss: () -> Unit,
    openLabel: String,
    onOpen: () -> Unit,
    modifier: Modifier,
    scale: Float,
) {
    val colors = screenColors()
    val s = scale.coerceIn(0.85f, 1.5f)
    val pill = RoundedCornerShape(percent = 50)
    // Never below a touch target, also at the smallest interface size
    val buttonHeight = maxOf(56f, 60f * s).dp
    run {
        Surface(
            modifier = modifier.widthIn(max = (460f * s).dp),
            shape = RoundedCornerShape((22f * s).dp),
            color = colors.card,
            contentColor = colors.text,
            border = colors.border,
            shadowElevation = 8.dp,
        ) {
            Column(Modifier.padding(horizontal = (18f * s).dp, vertical = (14f * s).dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size((52f * s).dp).background(colors.accent, CircleShape), contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.Usb, contentDescription = null, tint = colors.onAccent, modifier = Modifier.size((30f * s).dp))
                    }
                    Column(Modifier.weight(1f).padding(start = (14f * s).dp)) {
                        Text(
                            title,
                            modifier = Modifier.semantics { heading() },
                            style = MaterialTheme.typography.titleLarge,
                            color = colors.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            subtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.subText,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = (12f * s).dp), horizontalArrangement = Arrangement.spacedBy((12f * s).dp)) {
                    Button(
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f).height(buttonHeight),
                        shape = pill,
                        colors = ButtonDefaults.buttonColors(containerColor = colors.track, contentColor = colors.text),
                        border = colors.border,
                    ) { Text(dismissLabel, style = MaterialTheme.typography.titleMedium, maxLines = 1) }
                    Button(
                        onClick = onOpen,
                        modifier = Modifier.weight(1.4f).height(buttonHeight),
                        shape = pill,
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.onAccent),
                    ) { Text(openLabel, style = MaterialTheme.typography.titleMedium, maxLines = 1) }
                }
            }
        }
    }
}

/**
 * The entry "Import from USB" at the top of the Offline data tab: one large row. With a pack waiting on a stick it says
 * so in words and gets the filled (accent) look.
 */
@Composable
fun UsbImportRow(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val viewModel: UsbPromptViewModel = hiltViewModel()
    val available by viewModel.available.collectAsStateWithLifecycle()
    Box(modifier) {
        NavRow(
            title = stringResource(R.string.usb_row_title),
            description = stringResource(if (available) R.string.usb_row_found else R.string.usb_row_hint),
            onClick = onClick,
            emphasized = available,
        )
    }
}
