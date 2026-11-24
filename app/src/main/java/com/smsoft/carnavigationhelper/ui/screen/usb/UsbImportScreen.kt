package com.smsoft.carnavigationhelper.ui.screen.usb

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.UsbOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.usb.ManifestProblem
import com.smsoft.carnavigationhelper.data.usb.Offer
import com.smsoft.carnavigationhelper.data.usb.UsbImportError
import com.smsoft.carnavigationhelper.data.usb.UsbImportRules
import com.smsoft.carnavigationhelper.data.usb.UsbImportUi
import com.smsoft.carnavigationhelper.data.usb.UsbItem
import com.smsoft.carnavigationhelper.data.usb.UsbItemResult
import com.smsoft.carnavigationhelper.data.usb.UsbKind
import com.smsoft.carnavigationhelper.data.usb.UsbPackView
import com.smsoft.carnavigationhelper.data.usb.UsbPhase
import com.smsoft.carnavigationhelper.data.usb.UsbProgress
import com.smsoft.carnavigationhelper.data.usb.UsbRunProblem
import com.smsoft.carnavigationhelper.data.usb.UsbVolume

private const val SEPARATOR = "  ·  "

/**
 * "Import from USB" (a page of the Offline data tab, in the colours and type sizes of the settings): the list of what
 * the pack on the stick would change scrolls, and a bar at the bottom that never scrolls away has the one action of the
 * moment: "Import" for the ticked files, while the import runs its progress and "Cancel", then the result and "OK".
 */
@Composable
fun UsbImportContent(modifier: Modifier = Modifier) {
    val viewModel: UsbImportViewModel = hiltViewModel()
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val import = state.import
    val ready = state.scan.readyPacks
    // One pack (the usual case): its "Import" is in the bottom bar. More packs: each one has its own button
    val single = ready.singleOrNull()
    Column(modifier.fillMaxSize()) {
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
        ) {
            val scan = state.scan
            if (scan.packs.isEmpty()) {
                EmptyState(searching = scan.scanning || !scan.scannedOnce, stickMounted = scan.stickMounted)
            }
            scan.packs.forEach { pack ->
                when (pack) {
                    is UsbPackView.Ready -> PackSection(
                        pack = pack,
                        state = state,
                        ownButton = single == null,
                        onToggle = { offer, on -> viewModel.toggle(pack, offer, on) },
                        onImport = { viewModel.importSelected(pack) },
                    )
                    is UsbPackView.Invalid -> PackProblem(pack.volume, stringResource(manifestProblemText(pack.problem)))
                    is UsbPackView.Unreadable -> PackProblem(pack.volume, stringResource(R.string.usb_manifest_unreadable))
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(R.string.usb_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.usb_folder_hint, state.folderHint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
        }
        BottomBar {
            when (import.phase) {
                UsbPhase.IDLE -> IdleBar(single, state, onRescan = { viewModel.rescan() }, onImport = { single?.let { viewModel.importSelected(it) } })
                UsbPhase.QUEUED -> QueuedBar(import, onCancel = { viewModel.cancel() })
                UsbPhase.RUNNING -> RunningBar(import.progress, names = ready.firstOrNull()?.names.orEmpty(), onCancel = { viewModel.cancel() })
                UsbPhase.FINISHED -> ResultBar(
                    text = stringResource(
                        R.string.usb_summary,
                        UsbImportRules.installedCount(import.results),
                        UsbImportRules.failedCount(import.results),
                    ),
                    failed = UsbImportRules.failedCount(import.results) > 0,
                    onDone = { viewModel.clearResult() },
                )
                UsbPhase.CANCELLED -> ResultBar(stringResource(R.string.usb_cancelled), failed = false, neutral = true, onDone = { viewModel.clearResult() })
                UsbPhase.FAILED -> ResultBar(stringResource(problemText(import.problem)), failed = true, onDone = { viewModel.clearResult() })
            }
        }
    }
}

// The bar under the list: a line above it, the grey of the tab rail behind it
@Composable
private fun BottomBar(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow)) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Box(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp)) { content() }
    }
}

@Composable
private fun IdleBar(pack: UsbPackView.Ready?, state: UsbScreenState, onRescan: () -> Unit, onImport: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (pack == null) {
            Spacer(Modifier.weight(1f))
            RescanButton(onRescan)
            return@Row
        }
        val keys = state.selectedKeys(pack)
        Text(
            text = if (keys.isEmpty()) {
                stringResource(R.string.usb_nothing_selected)
            } else {
                stringResource(R.string.usb_selected_line, keys.size, formatBytes(UsbUiRules.selectedBytes(pack.offers, keys)))
            },
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        RescanButton(onRescan)
        ImportButton(keys.size, onImport)
    }
}

@Composable
private fun ImportButton(count: Int, onImport: () -> Unit) {
    Button(
        onClick = onImport,
        enabled = count > 0,
        modifier = Modifier.height(UsbUiRules.BUTTON_DP.dp).widthIn(min = 200.dp),
    ) {
        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(28.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            if (count > 0) stringResource(R.string.usb_import_count, count) else stringResource(R.string.usb_import),
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
        )
    }
}

@Composable
private fun RescanButton(onRescan: () -> Unit) {
    OutlinedButton(onClick = onRescan, modifier = Modifier.height(UsbUiRules.BUTTON_DP.dp), border = buttonOutline()) {
        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(26.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.usb_check_again), maxLines = 1)
    }
}

// The edge of the outlined buttons of the bar: the stronger outline colour, so the button has a shape at night too
@Composable
private fun buttonOutline() = BorderStroke(2.dp, MaterialTheme.colorScheme.outline)

@Composable
private fun CancelButton(onCancel: () -> Unit) {
    OutlinedButton(onClick = onCancel, modifier = Modifier.height(UsbUiRules.BUTTON_DP.dp).widthIn(min = 132.dp), border = buttonOutline()) {
        Text(stringResource(R.string.usb_cancel), style = MaterialTheme.typography.titleMedium, maxLines = 1)
    }
}

@Composable
private fun QueuedBar(import: UsbImportUi, onCancel: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f)) {
            Text(
                if (import.queuePosition > 0) stringResource(R.string.usb_waiting_region, import.queuePosition) else stringResource(R.string.usb_starting),
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            ProgressBar(fraction = null)
        }
        CancelButton(onCancel)
    }
}

// The running import: which file is copied, a thick bar with the percent in large digits next to it, and bytes, speed
// and time left in one line under the bar. "Cancel" is always at the same place
@Composable
private fun RunningBar(progress: UsbProgress?, names: Map<String, String>, onCancel: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f)) {
            Text(
                text = if (progress == null) {
                    stringResource(R.string.usb_starting)
                } else {
                    stringResource(R.string.usb_progress_item, progress.itemIndex + 1, progress.itemCount, itemTitle(progress.item, names))
                },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { ProgressBar(fraction = if (progress == null) null else UsbUiRules.fraction(progress)) }
                if (progress != null) {
                    Text(
                        stringResource(R.string.usb_percent, UsbUiRules.percent(progress)),
                        modifier = Modifier.widthIn(min = 92.dp).padding(start = 12.dp),
                        style = MaterialTheme.typography.headlineSmall,
                        fontSize = 30.sp,
                        lineHeight = 36.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            val parts = ArrayList<String>()
            if (progress != null) {
                parts.add(stringResource(R.string.usb_progress_bytes, formatBytes(progress.totalBytesDone), formatBytes(progress.totalBytes)))
                if (progress.verifying) {
                    parts.add(stringResource(R.string.maps_verifying))
                } else {
                    if (progress.bytesPerSecond > 0) parts.add(formatSpeed(progress.bytesPerSecond))
                    progress.etaSeconds?.let { parts.add(stringResource(R.string.usb_remaining, formatEta(it))) }
                }
            }
            Text(
                parts.joinToString(SEPARATOR),
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        CancelButton(onCancel)
    }
}

// A bar that is thick enough to read from the driver's seat. Null: the amount is not known (a moving stripe is not
// needed for that: the text above says what happens)
@Composable
private fun ProgressBar(fraction: Float?) {
    val shape = RoundedCornerShape(percent = 50)
    val colors = MaterialTheme.colorScheme
    val cd = if (fraction == null) "" else stringResource(R.string.usb_percent, (fraction * 100).toInt())
    Box(
        Modifier
            .fillMaxWidth()
            .height(14.dp)
            .clip(shape)
            .background(colors.surfaceContainerHighest)
            .clearAndSetSemantics { if (cd.isNotEmpty()) contentDescription = cd },
    ) {
        if (fraction == null) {
            androidx.compose.material3.LinearProgressIndicator(
                modifier = Modifier.fillMaxSize(),
                color = colors.primary,
                trackColor = colors.surfaceContainerHighest,
            )
        } else {
            Box(Modifier.fillMaxHeight().fillMaxWidth(fraction.coerceIn(0f, 1f)).background(colors.primary, shape))
        }
    }
}

@Composable
private fun ResultBar(text: String, failed: Boolean, neutral: Boolean = false, onDone: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(
            when {
                failed -> Icons.Default.Warning
                neutral -> Icons.Default.Info
                else -> Icons.Default.CheckCircle
            },
            contentDescription = null,
            tint = when {
                failed -> colors.error
                neutral -> colors.onSurfaceVariant
                else -> colors.primary
            },
            modifier = Modifier.size(36.dp),
        )
        Text(
            text,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        Button(onClick = onDone, modifier = Modifier.height(UsbUiRules.BUTTON_DP.dp).widthIn(min = 150.dp)) {
            Text(stringResource(R.string.usb_ok), style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun EmptyState(searching: Boolean, stickMounted: Boolean) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (searching) {
            CircularProgressIndicator(Modifier.size(44.dp))
        } else {
            Icon(
                if (stickMounted) Icons.Default.Usb else Icons.Default.UsbOff,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(48.dp),
            )
        }
        val text = when {
            searching -> R.string.usb_searching
            !stickMounted -> R.string.usb_no_stick
            else -> R.string.usb_no_pack
        }
        Text(stringResource(text), modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
    }
}

@Composable
private fun PackHeader(volume: UsbVolume, summary: String) {
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            if (volume.removable) Icons.Default.Usb else Icons.Default.PhoneAndroid,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(32.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(if (volume.removable) R.string.usb_source_stick else R.string.usb_source_internal),
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
            )
            if (summary.isNotBlank()) Text(summary, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PackSection(
    pack: UsbPackView.Ready,
    state: UsbScreenState,
    ownButton: Boolean,
    onToggle: (Offer, Boolean) -> Unit,
    onImport: () -> Unit,
) {
    val import = state.import
    val busy = import.active
    val counts = UsbUiRules.counts(pack.offers)
    val parts = ArrayList<String>()
    if (counts.updates > 0) parts.add(stringResource(R.string.usb_count_updates, counts.updates))
    if (counts.older > 0) parts.add(stringResource(R.string.usb_count_older, counts.older))
    if (counts.same > 0) parts.add(stringResource(R.string.usb_count_same, counts.same))
    if (counts.unusable > 0) parts.add(stringResource(R.string.usb_count_unusable, counts.unusable))
    PackHeader(
        pack.volume,
        if (counts.updates == 0 && counts.older == 0 && counts.unusable == 0) stringResource(R.string.usb_all_current) else parts.joinToString(SEPARATOR),
    )
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    pack.offers.forEach { offer ->
        OfferRow(
            offer = offer,
            name = itemTitle(offer.item, pack.names),
            // A file that was just installed is done: not ticked any more, also before the list is read again
            checked = state.isSelected(pack, offer) && import.results[offer.item.key] != UsbItemResult.Installed,
            enabled = offer.selectable && !busy && import.results[offer.item.key] != UsbItemResult.Installed,
            result = import.results[offer.item.key],
            chip = UsbUiRules.chip(offer, import.results[offer.item.key], import),
            onChecked = { onToggle(offer, it) },
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
    if (pack.manifest.created.isNotBlank()) {
        Text(
            stringResource(R.string.usb_pack_created, formatCreated(pack.manifest.created)),
            modifier = Modifier.padding(top = 8.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (ownButton && !busy) {
        FlowRow(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.End) {
            ImportButton(state.selectedKeys(pack).size, onImport)
        }
    }
}

// A pack that can not be used: where it is and what is wrong with it
@Composable
private fun PackProblem(volume: UsbVolume, text: String) {
    PackHeader(volume, "")
    Row(
        Modifier.fillMaxWidth().heightIn(min = UsbUiRules.ROW_MIN_DP.dp).padding(bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(32.dp))
        Text(text, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.error)
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

// One file of the pack. The whole row is the touch target of its check box
@Composable
private fun OfferRow(
    offer: Offer,
    name: String,
    checked: Boolean,
    enabled: Boolean,
    result: UsbItemResult?,
    chip: UsbChip,
    onChecked: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = UsbUiRules.ROW_MIN_DP.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChecked)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(52.dp), contentAlignment = Alignment.Center) {
            // The row handles the tap
            Checkbox(checked = checked, onCheckedChange = null, enabled = enabled, modifier = Modifier.size(32.dp))
        }
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                name,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val installed = offer.installedVersion?.let { stringResource(R.string.usb_version_change, it, offer.item.version) }
                ?: if (offer.item.version.isNotBlank()) stringResource(R.string.usb_version_new, offer.item.version) else ""
            Text(
                listOf(formatBytes(offer.item.bytes), installed).filter { it.isNotBlank() }.joinToString(SEPARATOR),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
            )
            if (result is UsbItemResult.Failed) {
                Text(errorText(result.error), style = MaterialTheme.typography.bodyMedium, color = colors.error)
            }
        }
        StatusChip(chip)
    }
}

// The state of a file: an icon and a word in the colour of the state. A result of the import is filled
@Composable
private fun StatusChip(chip: UsbChip) {
    val colors = MaterialTheme.colorScheme
    val tone = when (UsbUiRules.tone(chip)) {
        UsbTone.ACCENT -> colors.primary
        UsbTone.NOTICE -> colors.tertiary
        UsbTone.NEUTRAL -> colors.onSurfaceVariant
        UsbTone.ERROR -> colors.error
    }
    val filled = UsbUiRules.filled(chip)
    val content = when {
        !filled -> tone
        UsbUiRules.tone(chip) == UsbTone.ERROR -> colors.onError
        else -> colors.onPrimary
    }
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier
            .then(if (filled) Modifier.background(tone, shape) else Modifier.border(2.dp, tone, shape))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(chipIcon(chip), contentDescription = null, tint = content, modifier = Modifier.size(24.dp))
        Text(
            stringResource(chipText(chip)),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = content,
            maxLines = 1,
            softWrap = false,
        )
    }
}

private fun chipIcon(chip: UsbChip): ImageVector = when (chip) {
    UsbChip.NEW -> Icons.Default.Add
    UsbChip.NEWER -> Icons.Default.ArrowUpward
    UsbChip.DIFFERENT -> Icons.Default.Sync
    UsbChip.OLDER -> Icons.Default.ArrowDownward
    UsbChip.SAME -> Icons.Default.Check
    UsbChip.MISSING, UsbChip.BAD_SIZE -> Icons.Default.Warning
    UsbChip.WAITING -> Icons.Default.HourglassEmpty
    UsbChip.COPYING -> Icons.Default.Download
    UsbChip.INSTALLED -> Icons.Default.CheckCircle
    UsbChip.FAILED -> Icons.Default.ErrorOutline
}

private fun chipText(chip: UsbChip): Int = when (chip) {
    UsbChip.NEW -> R.string.usb_status_new
    UsbChip.NEWER -> R.string.usb_status_newer
    UsbChip.DIFFERENT -> R.string.usb_status_different
    UsbChip.OLDER -> R.string.usb_status_older
    UsbChip.SAME -> R.string.usb_status_same
    UsbChip.MISSING -> R.string.usb_status_missing
    UsbChip.BAD_SIZE -> R.string.usb_status_bad_size
    UsbChip.WAITING -> R.string.usb_chip_waiting
    UsbChip.COPYING -> R.string.usb_chip_copying
    UsbChip.INSTALLED -> R.string.usb_item_installed
    UsbChip.FAILED -> R.string.usb_item_failed
}

// "Map: Oberpfalz": the kind and the name of the region in the catalogue (its id when the catalogue does not have it);
// a charger database has its file name
@Composable
private fun itemTitle(item: UsbItem, names: Map<String, String>): String {
    val name = if (item.kind == UsbKind.CHARGERS) item.file else names[item.id] ?: item.id
    return stringResource(R.string.usb_item_title, stringResource(kindName(item.kind)), name)
}

private fun kindName(kind: UsbKind): Int = when (kind) {
    UsbKind.MAP -> R.string.maps_kind_map
    UsbKind.ROUTING -> R.string.maps_kind_routing
    UsbKind.PLACES -> R.string.maps_kind_places
    UsbKind.CHARGERS -> R.string.usb_kind_chargers
}

@Composable
private fun errorText(error: UsbImportError): String = when (error) {
    UsbImportError.SourceMissing -> stringResource(R.string.usb_err_source_missing)
    UsbImportError.SourceUnreadable -> stringResource(R.string.usb_err_source_unreadable)
    UsbImportError.SourceBadSize -> stringResource(R.string.usb_err_bad_size)
    UsbImportError.HashMismatch -> stringResource(R.string.usb_err_hash)
    is UsbImportError.NotEnoughSpace -> stringResource(R.string.maps_error_space, ((error.neededBytes + UsbUiRules.MB - 1) / UsbUiRules.MB).toInt())
    UsbImportError.Storage -> stringResource(R.string.usb_err_storage)
    UsbImportError.UnsafeName -> stringResource(R.string.usb_err_unsafe)
}

private fun problemText(problem: UsbRunProblem?): Int = when (problem) {
    UsbRunProblem.NO_PACK -> R.string.usb_problem_no_pack
    UsbRunProblem.BUSY -> R.string.usb_problem_busy
    UsbRunProblem.BAD_MANIFEST, null -> R.string.usb_problem_manifest
}

private fun manifestProblemText(problem: ManifestProblem): Int = when (problem) {
    ManifestProblem.NOT_JSON -> R.string.usb_manifest_not_json
    ManifestProblem.TOO_LARGE -> R.string.usb_manifest_too_large
    ManifestProblem.FORMAT_VERSION -> R.string.usb_manifest_format
    ManifestProblem.NO_ITEMS -> R.string.usb_manifest_no_items
    ManifestProblem.DUPLICATE -> R.string.usb_manifest_duplicate
    else -> R.string.usb_manifest_bad_item
}

@Composable
private fun formatBytes(bytes: Long): String = when (UsbUiRules.sizeUnit(bytes)) {
    UsbSizeUnit.GB -> stringResource(R.string.maps_size_gb, bytes.toDouble() / UsbUiRules.GB)
    UsbSizeUnit.MB -> stringResource(R.string.usb_size_mb, bytes.toDouble() / UsbUiRules.MB)
    UsbSizeUnit.KB -> stringResource(R.string.usb_size_kb, bytes.toDouble() / 1024.0)
}

// A slow stick is not "0.0 MB/s"
@Composable
private fun formatSpeed(bytesPerSecond: Double): String =
    if (bytesPerSecond >= 0.1 * UsbUiRules.MB) stringResource(R.string.usb_speed, bytesPerSecond / UsbUiRules.MB)
    else stringResource(R.string.usb_speed_kb, bytesPerSecond / 1024.0)

@Composable
private fun formatEta(seconds: Long): String = when {
    seconds < 60 -> stringResource(R.string.maps_eta_seconds, seconds.toInt())
    seconds < 3600 -> stringResource(R.string.maps_eta_minutes, ((seconds + 30) / 60).toInt())
    else -> stringResource(R.string.maps_eta_hours, (seconds / 3600).toInt(), ((seconds % 3600) / 60).toInt())
}

// The time the pack was built (ISO text in the manifest) in the format of the device; any other text as it is
private fun formatCreated(created: String): String = try {
    java.time.format.DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.MEDIUM, java.time.format.FormatStyle.SHORT)
        .withZone(java.time.ZoneId.systemDefault())
        .format(java.time.Instant.parse(created))
} catch (_: Exception) {
    created
}
