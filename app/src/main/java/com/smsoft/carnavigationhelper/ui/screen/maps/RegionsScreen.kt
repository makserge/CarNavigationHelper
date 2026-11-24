package com.smsoft.carnavigationhelper.ui.screen.maps

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import com.smsoft.carnavigationhelper.data.maps.HaConnection
import com.smsoft.carnavigationhelper.data.maps.HaStatus
import com.smsoft.carnavigationhelper.data.maps.RegionSource
import com.smsoft.carnavigationhelper.data.maps.TokenRisk
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.maps.PackStatus
import com.smsoft.carnavigationhelper.data.maps.RegionFileKind
import com.smsoft.carnavigationhelper.data.maps.MapServerUrl
import com.smsoft.carnavigationhelper.data.maps.RegionDlRules
import com.smsoft.carnavigationhelper.data.maps.RegionDlState
import com.smsoft.carnavigationhelper.data.maps.RegionDownloadError
import com.smsoft.carnavigationhelper.data.maps.regionErrorMessage
import com.smsoft.carnavigationhelper.ui.screen.usb.UsbImportRow
import com.smsoft.carnavigationhelper.data.transfer.TransferHub
import com.smsoft.carnavigationhelper.data.transfer.TransferProgress
import com.smsoft.carnavigationhelper.ui.composable.SyncProgressBlock
import com.smsoft.carnavigationhelper.ui.sync.SyncKind
import com.smsoft.carnavigationhelper.ui.sync.SyncProgressRules

private const val MB = 1024L * 1024L
private const val GB = 1024L * MB

/** The offline maps and regions (the "Offline data" tab of the settings): server, mobile data, regions. */
@Composable
fun RegionsContent(modifier: Modifier = Modifier, onOpenSync: () -> Unit = {}, onOpenUsb: () -> Unit = {}) {
    val viewModel: RegionsViewModel = hiltViewModel()
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // The region whose delete the user is asked to confirm (its id)
    var deleteId by rememberSaveable { mutableStateOf<String?>(null) }
    // Speed, time left, streams and file names of the pack that is downloading now (one at a time), from the engine
    val transfer by TransferHub.regionProgress.collectAsStateWithLifecycle()

    run {
        Column(
            modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
        ) {
            Spacer(Modifier.height(16.dp))
            UsbImportRow(onClick = onOpenUsb)
            Spacer(Modifier.height(8.dp))
            SourceSection(
                ha = state.ha,
                updateCount = state.updateCount,
                tokenRisk = state.tokenRisk,
                haMobile = state.haMobile,
                onHaMobile = { viewModel.setHaMobile(it) },
                deviceName = state.deviceName,
                onDeviceName = { viewModel.setDeviceName(it) },
                onCheck = { viewModel.checkNow() },
                onOpenSync = onOpenSync,
            )
            ServerField(
                storedValue = state.serverUrl,
                onSave = { viewModel.saveServerUrl(it) },
            )
            Spacer(Modifier.height(8.dp))
            MobileDataRow(enabled = state.mobileData, onChange = { viewModel.setMobileData(it) })
            Spacer(Modifier.height(8.dp))
            if (state.batteryNotice) {
                BatteryNotice(onAnswered = { viewModel.answerBatteryNotice() })
                Spacer(Modifier.height(8.dp))
            }
            state.items.forEach { item ->
                RegionRow(
                    item = item,
                    anotherDownloading = state.downloading && !RegionDlRules.isActive(item.download),
                    mobileData = state.mobileData,
                    transfer = transfer,
                    onDownload = { viewModel.download(item.region) },
                    onCancel = { viewModel.cancel(item.region) },
                    onDelete = { deleteId = item.region.id },
                )
                HorizontalDivider()
            }
            if (state.catalogueFailed) {
                ErrorLine(stringResource(R.string.maps_error_catalogue))
            }
            state.items.forEach { item ->
                val failed = item.download as? RegionDlState.Failed
                if (failed != null) {
                    ErrorLine(
                        stringResource(R.string.maps_error_format, item.region.name, errorText(failed.error))
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
            Text(
                text = stringResource(R.string.maps_routing_limit),
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 18.sp,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.maps_licence),
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 18.sp,
            )
            Spacer(Modifier.height(16.dp))
        }
    }

    val toDeleteItem = state.items.firstOrNull { it.region.id == deleteId }
    val toDelete = toDeleteItem?.region
    if (toDelete != null) {
        AlertDialog(
            onDismissRequest = { deleteId = null },
            title = { Text(stringResource(R.string.maps_delete_title), fontSize = 22.sp) },
            text = {
                Column {
                    Text(stringResource(R.string.maps_pack_delete_message, toDelete.name), fontSize = 18.sp)
                    val shared = toDeleteItem.sharedWith
                    if (shared.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.maps_delete_shared, shared.joinToString(", ")), fontSize = 18.sp)
                    }
                    if (toDeleteItem.requested) {
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.maps_delete_requested), fontSize = 18.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.delete(toDelete)
                        deleteId = null
                    },
                    modifier = Modifier.heightIn(min = 56.dp),
                ) {
                    Text(stringResource(R.string.maps_delete), fontSize = 18.sp)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteId = null }, modifier = Modifier.heightIn(min = 56.dp)) {
                    Text(stringResource(R.string.maps_cancel), fontSize = 18.sp)
                }
            },
        )
    }
}

// Saved when the field loses focus. Text that is not an http:// or https:// address is marked and not saved
@Composable
private fun ServerField(
    storedValue: String,
    onSave: (String) -> Boolean,
) {
    // Only the typed text is kept here, the stored value is shown until the user types
    var text by rememberSaveable { mutableStateOf<String?>(null) }
    var hadFocus by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val typed = text
    val invalid = typed != null && MapServerUrl.normalize(typed) == null
    OutlinedTextField(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 16.dp)
            .onFocusChanged { focus ->
                if (hadFocus && !focus.isFocused) {
                    val current = text
                    if (current != null && onSave(current)) text = null
                }
                hadFocus = focus.isFocused
            },
        value = typed ?: storedValue,
        onValueChange = { text = it },
        label = { Text(stringResource(R.string.maps_server_label)) },
        placeholder = { Text("http://192.168.1.10:8080") },
        isError = invalid,
        supportingText = if (invalid) {
            { Text(stringResource(R.string.maps_server_invalid)) }
        } else {
            null
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
        singleLine = true,
    )
}

// "Keep the box awake while installing": opens the system page that exempts the app from battery optimisation (or the
// list of apps when the direct page is not there). Shown once
@Composable
private fun BatteryNotice(onAnswered: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text(
            text = stringResource(R.string.maps_battery_title),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = stringResource(R.string.maps_battery_text),
            style = MaterialTheme.typography.bodyMedium,
            fontSize = 18.sp,
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    onAnswered()
                    val direct = android.content.Intent(
                        android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        android.net.Uri.parse("package:" + context.packageName),
                    )
                    val list = android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    try {
                        context.startActivity(direct)
                    } catch (_: Exception) {
                        try {
                            context.startActivity(list)
                        } catch (_: Exception) {
                        }
                    }
                },
                modifier = Modifier.heightIn(min = 56.dp),
            ) { Text(stringResource(R.string.maps_battery_button)) }
            OutlinedButton(onClick = onAnswered, modifier = Modifier.heightIn(min = 56.dp)) {
                Text(stringResource(R.string.maps_battery_later))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RegionRow(
    item: RegionItem,
    anotherDownloading: Boolean,
    mobileData: Boolean,
    transfer: TransferProgress?,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    val download = item.download
    val progress = download as? RegionDlState.Downloading
    val waiting = download as? RegionDlState.Waiting
    val active = RegionDlRules.isActive(download)
    val status = item.status
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp)
    ) {
        Text(text = item.region.name, style = MaterialTheme.typography.titleMedium)
        if (item.onHa || item.updateAvailable || item.requested || item.removeRequested || item.declined) {
            FlowRow(
                modifier = Modifier.padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (item.declined) Badge(stringResource(R.string.maps_ha_declined_badge), MaterialTheme.colorScheme.error, large = true)
                if (item.requested && !item.declined) Badge(stringResource(R.string.maps_ha_requested_badge), MaterialTheme.colorScheme.primary, large = true)
                if (item.removeRequested) Badge(stringResource(R.string.maps_ha_remove_badge), MaterialTheme.colorScheme.error, large = true)
                if (item.onHa) Badge(stringResource(R.string.maps_ha_badge), MaterialTheme.colorScheme.secondary)
                if (item.updateAvailable) {
                    Badge(stringResource(R.string.maps_ha_update_badge), MaterialTheme.colorScheme.tertiary)
                }
            }
        }
        if (progress != null) {
            Spacer(Modifier.height(8.dp))
            // The same block as the music sync: percentage and time left in large type, the bar, sizes and speed,
            // streams and the measured link. The bytes are the pack's own (installed files included). Right under the
            // name, so it is on the screen without scrolling past the list of files
            SyncProgressBlock(
                progress = SyncProgressRules.regionProgress(
                    progress.copy(totalBytes = item.region.totalBytes),
                    transfer,
                ),
                kind = SyncKind.REGIONS,
            )
            Spacer(Modifier.height(8.dp))
        }
        Text(
            text = stringResource(
                R.string.maps_source_line,
                stringResource(
                    if (item.downloadSource == RegionSource.HOME_ASSISTANT) R.string.maps_source_ha
                    else R.string.maps_source_builtin
                ),
            ),
            style = MaterialTheme.typography.bodyMedium,
            fontSize = 18.sp,
        )
        Text(
            text = stringResource(R.string.maps_total_size, formatBytes(item.region.totalBytes)),
            style = MaterialTheme.typography.bodyMedium,
            fontSize = 18.sp,
        )
        item.region.files.forEach { file ->
            val have = file.kind in item.installedKinds
            Text(
                text = stringResource(
                    R.string.maps_part_line,
                    kindName(file.kind),
                    formatBytes(file.bytes),
                    stringResource(if (have) R.string.maps_part_installed else R.string.maps_part_missing),
                ),
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 18.sp,
            )
        }
        val missingText = item.missingKinds.map { kindName(it) }.joinToString(", ")
        // A running download says everything in its progress block under the name
        if (progress == null) Text(
            text = when {
                waiting != null && waiting.queuePosition > 0 -> stringResource(R.string.maps_dl_queued_position, waiting.queuePosition)
                // A connection lost while the car went to sleep is no error: it goes on by itself
                waiting != null && waiting.interrupted -> stringResource(R.string.maps_dl_interrupted)
                waiting != null -> stringResource(
                    if (waiting.needsUnmetered) R.string.maps_dl_waiting_wifi else R.string.maps_dl_waiting_network
                )
                status == PackStatus.COMPLETE -> stringResource(R.string.maps_installed)
                status == PackStatus.PARTIAL -> stringResource(
                    R.string.maps_partial,
                    missingText,
                )
                else -> stringResource(R.string.maps_not_installed)
            },
            style = MaterialTheme.typography.bodyMedium,
            fontSize = 18.sp,
        )
        if (item.requested && waiting != null) {
            Text(
                text = stringResource(if (waiting.needsUnmetered) R.string.maps_ha_queued_wifi else R.string.maps_ha_queued),
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 18.sp,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (item.declined) {
            Text(
                text = stringResource(R.string.maps_ha_declined),
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 18.sp,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (item.removeRequested && status != PackStatus.NOT_INSTALLED) {
            Text(
                text = stringResource(R.string.maps_ha_remove_pending),
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 18.sp,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (active) {
                OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 56.dp)) { Text(stringResource(R.string.maps_cancel)) }
            } else {
                if (status != PackStatus.COMPLETE) {
                    Button(
                        onClick = onDownload,
                        enabled = item.canStart,
                        modifier = Modifier.heightIn(min = 56.dp),
                    ) {
                        Text(
                            stringResource(
                                if (status == PackStatus.PARTIAL) R.string.maps_complete else R.string.maps_download
                            )
                        )
                    }
                }
                if (status == PackStatus.COMPLETE && item.updateAvailable) {
                    Button(
                        onClick = onDownload,
                        enabled = item.canStart,
                        modifier = Modifier.heightIn(min = 56.dp),
                    ) { Text(stringResource(R.string.maps_ha_update)) }
                }
                if (status != PackStatus.NOT_INSTALLED) {
                    OutlinedButton(onClick = onDelete, modifier = Modifier.heightIn(min = 56.dp)) { Text(stringResource(R.string.maps_delete)) }
                }
            }
        }
        // Bytes that are already here (the partial files), also right after the app was started
        if (waiting != null && waiting.queuePosition == 0 && waiting.bytesDone > 0) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(
                    R.string.maps_dl_progress,
                    formatBytes(waiting.bytesDone),
                    formatBytes(item.region.totalBytes),
                ),
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 18.sp,
            )
            LinearProgressIndicator(
                progress = { (waiting.bytesDone.toDouble() / item.region.totalBytes).coerceIn(0.0, 1.0).toFloat() },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if ((status != PackStatus.COMPLETE || item.updateAvailable) && !active && !item.canStart) {
            Text(
                modifier = Modifier.padding(top = 4.dp),
                text = stringResource(
                    if (item.downloadSource == RegionSource.HOME_ASSISTANT) R.string.maps_ha_need_reachable
                    else R.string.maps_need_server
                ),
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 18.sp,
            )
        }
    }
}

@Composable
private fun ErrorLine(text: String) {
    Text(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp),
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        fontSize = 18.sp,
        color = MaterialTheme.colorScheme.error,
    )
}

@Composable
private fun errorText(error: RegionDownloadError): String = regionErrorMessage(LocalContext.current, error)

@Composable
private fun MobileDataRow(enabled: Boolean, onChange: (Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 56.dp)) {
            Text(
                modifier = Modifier.weight(1f),
                text = stringResource(R.string.maps_dl_mobile_title),
                style = MaterialTheme.typography.bodyLarge,
                fontSize = 18.sp,
            )
            Switch(checked = enabled, onCheckedChange = onChange)
        }
        Text(
            text = stringResource(R.string.maps_dl_mobile_hint),
            style = MaterialTheme.typography.bodyMedium,
            fontSize = 18.sp,
        )
    }
}

// "Source: built-in / Home Assistant": state of the connection to the add-on, last check, the Check now button, and
// the number of regions with a newer version
@Composable
private fun SourceSection(
    ha: HaStatus,
    updateCount: Int,
    tokenRisk: TokenRisk,
    haMobile: Boolean,
    onHaMobile: (Boolean) -> Unit,
    deviceName: String,
    onDeviceName: (String) -> Unit,
    onCheck: () -> Unit,
    onOpenSync: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        Text(text = stringResource(R.string.maps_source_title), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        val (statusRes, statusColor) = when (ha.connection) {
            HaConnection.NOT_CONFIGURED -> R.string.maps_ha_not_configured to colors.onSurface
            HaConnection.CHECKING -> R.string.maps_ha_checking to colors.onSurface
            HaConnection.REACHABLE -> R.string.maps_ha_reachable to colors.primary
            HaConnection.UNREACHABLE -> R.string.maps_ha_unreachable to colors.error
            HaConnection.UNAUTHORIZED -> R.string.maps_ha_unauthorized to colors.error
        }
        Text(
            text = stringResource(statusRes),
            style = MaterialTheme.typography.bodyLarge,
            fontSize = 18.sp,
            color = statusColor,
        )
        val last = ha.lastCheckMs
        if (last != null && ha.connection != HaConnection.NOT_CONFIGURED) {
            Text(
                text = stringResource(R.string.maps_ha_last_check, formatTime(last)),
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 18.sp,
            )
        }
        if (ha.connection == HaConnection.NOT_CONFIGURED || ha.connection == HaConnection.UNAUTHORIZED) {
            Text(
                text = stringResource(R.string.maps_ha_hint_configure),
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 18.sp,
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (ha.connection == HaConnection.NOT_CONFIGURED || ha.connection == HaConnection.UNAUTHORIZED) {
                Button(onClick = onOpenSync, modifier = Modifier.heightIn(min = 56.dp)) {
                    Text(stringResource(R.string.maps_ha_open_sync))
                }
            }
            OutlinedButton(
                onClick = onCheck,
                enabled = ha.connection != HaConnection.NOT_CONFIGURED && ha.connection != HaConnection.CHECKING,
                modifier = Modifier.heightIn(min = 56.dp),
            ) { Text(stringResource(R.string.maps_ha_check_now)) }
        }
        if (tokenRisk == TokenRisk.CLEARTEXT_PUBLIC) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.maps_ha_cleartext_warning),
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 18.sp,
                color = colors.error,
            )
            Text(
                text = stringResource(R.string.maps_ha_cleartext_hint),
                style = MaterialTheme.typography.bodyMedium,
                fontSize = 18.sp,
            )
        }
        if (updateCount > 0) {
            Spacer(Modifier.height(8.dp))
            Badge(stringResource(R.string.maps_ha_updates_found, updateCount), colors.tertiary)
        }
        Spacer(Modifier.height(8.dp))
        DeviceNameField(storedValue = deviceName, onSave = onDeviceName)
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 56.dp)) {
            Text(
                modifier = Modifier.weight(1f),
                text = stringResource(R.string.maps_ha_mobile_title),
                style = MaterialTheme.typography.bodyLarge,
                fontSize = 18.sp,
            )
            Switch(checked = haMobile, onCheckedChange = onHaMobile)
        }
        Text(
            text = stringResource(R.string.maps_ha_mobile_hint),
            style = MaterialTheme.typography.bodyMedium,
            fontSize = 18.sp,
        )
        Spacer(Modifier.height(8.dp))
        HorizontalDivider()
    }
}

// The name of this device in the add-on's list of devices. Saved when the field loses focus; empty = the device model
@Composable
private fun DeviceNameField(storedValue: String, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf<String?>(null) }
    var hadFocus by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    OutlinedTextField(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .onFocusChanged { focus ->
                if (hadFocus && !focus.isFocused) {
                    text?.let {
                        onSave(it)
                        text = null
                    }
                }
                hadFocus = focus.isFocused
            },
        value = text ?: storedValue,
        onValueChange = { text = it.take(60) },
        textStyle = LocalTextStyle.current.copy(fontSize = 18.sp),
        label = { Text(stringResource(R.string.maps_ha_device_name), fontSize = 18.sp) },
        placeholder = { Text(android.os.Build.MODEL.orEmpty(), fontSize = 18.sp) },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
        singleLine = true,
    )
}

// A small label with a colored outline (the text stays high contrast)
@Composable
private fun Badge(text: String, color: Color, large: Boolean = false) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = color,
        fontSize = if (large) 18.sp else 14.sp,
        modifier = Modifier
            .border(2.dp, color, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

private fun formatTime(ms: Long): String =
    java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(ms))

@Composable
private fun kindName(kind: RegionFileKind): String = stringResource(kindNameRes(kind))

private fun kindNameRes(kind: RegionFileKind): Int = when (kind) {
    RegionFileKind.MAP -> R.string.maps_kind_map
    RegionFileKind.ROUTING -> R.string.maps_kind_routing
    RegionFileKind.PLACES -> R.string.maps_kind_places
}

@Composable
private fun formatBytes(bytes: Long): String =
    if (bytes >= GB) {
        stringResource(R.string.maps_size_gb, bytes.toDouble() / GB)
    } else {
        stringResource(R.string.maps_size_mb, bytes.toDouble() / MB)
    }
