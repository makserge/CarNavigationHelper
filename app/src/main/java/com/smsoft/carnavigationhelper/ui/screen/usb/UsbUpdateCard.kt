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
import com.smsoft.carnavigationhelper.data.usb.UsbPlanner
import com.smsoft.carnavigationhelper.data.usb.UsbWatcher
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
    val current = prompt ?: return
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
                            stringResource(R.string.usb_card_title),
                            modifier = Modifier.semantics { heading() },
                            style = MaterialTheme.typography.titleLarge,
                            color = colors.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            pluralStringResource(R.plurals.usb_card_files, current.items, current.items),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.subText,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = (12f * s).dp), horizontalArrangement = Arrangement.spacedBy((12f * s).dp)) {
                    Button(
                        onClick = { viewModel.dismiss(current.signature) },
                        modifier = Modifier.weight(1f).height(buttonHeight),
                        shape = pill,
                        colors = ButtonDefaults.buttonColors(containerColor = colors.track, contentColor = colors.text),
                        border = colors.border,
                    ) { Text(stringResource(R.string.usb_card_dismiss), style = MaterialTheme.typography.titleMedium, maxLines = 1) }
                    Button(
                        onClick = {
                            viewModel.dismiss(current.signature)
                            onOpen()
                        },
                        modifier = Modifier.weight(1.4f).height(buttonHeight),
                        shape = pill,
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.onAccent),
                    ) { Text(stringResource(R.string.usb_card_open), style = MaterialTheme.typography.titleMedium, maxLines = 1) }
                }
            }
        }
    }
}

/**
 * The entry "Import from USB" at the top of the Offline data tab: one large row. With a pack waiting on a stick it says
 * so in words and in the accent colour.
 */
@Composable
fun UsbImportRow(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val viewModel: UsbPromptViewModel = hiltViewModel()
    val available by viewModel.available.collectAsStateWithLifecycle()
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .clip(shape)
            .background(if (available) colors.primaryContainer else colors.surfaceContainerHigh)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val content = if (available) colors.onPrimaryContainer else colors.onSurface
        Icon(Icons.Default.Usb, contentDescription = null, tint = content, modifier = Modifier.size(36.dp))
        Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            Text(stringResource(R.string.usb_row_title), style = MaterialTheme.typography.titleMedium, color = content)
            Text(
                stringResource(if (available) R.string.usb_row_found else R.string.usb_row_hint),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (available) FontWeight.SemiBold else null,
                color = if (available) content else colors.onSurfaceVariant,
            )
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = content, modifier = Modifier.size(36.dp))
    }
}
