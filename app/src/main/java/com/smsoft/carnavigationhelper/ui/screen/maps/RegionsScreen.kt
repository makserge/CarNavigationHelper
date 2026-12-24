package com.smsoft.carnavigationhelper.ui.screen.maps

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import com.smsoft.carnavigationhelper.ui.composable.SettingsTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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
import com.smsoft.carnavigationhelper.data.maps.HaConnection
import com.smsoft.carnavigationhelper.data.maps.HaStatus
import com.smsoft.carnavigationhelper.ui.composable.HideSystemBarsInDialog
import com.smsoft.carnavigationhelper.data.maps.PackStatus
import com.smsoft.carnavigationhelper.data.maps.RegionFileKind
import com.smsoft.carnavigationhelper.data.maps.MapServerUrl
import com.smsoft.carnavigationhelper.data.maps.RegionDlRules
import com.smsoft.carnavigationhelper.data.maps.RegionDlState
import com.smsoft.carnavigationhelper.data.maps.RegionDownloadError
import com.smsoft.carnavigationhelper.data.maps.RegionSource
import com.smsoft.carnavigationhelper.data.maps.TokenRisk
import com.smsoft.carnavigationhelper.data.maps.regionErrorMessage
import com.smsoft.carnavigationhelper.data.transfer.TransferHub
import com.smsoft.carnavigationhelper.data.transfer.TransferProgress
import com.smsoft.carnavigationhelper.ui.composable.ActionButtons
import com.smsoft.carnavigationhelper.ui.composable.SettingsBadge
import com.smsoft.carnavigationhelper.ui.composable.SettingsButton
import com.smsoft.carnavigationhelper.ui.composable.SettingsDescription
import com.smsoft.carnavigationhelper.ui.composable.SettingsDimens
import com.smsoft.carnavigationhelper.ui.composable.SettingsHeader
import com.smsoft.carnavigationhelper.ui.composable.SettingsTone
import com.smsoft.carnavigationhelper.ui.composable.StatusLine
import com.smsoft.carnavigationhelper.ui.composable.SwitchRow
import com.smsoft.carnavigationhelper.data.maps.ResourceDownloadState
import com.smsoft.carnavigationhelper.data.maps.ResourcePending
import com.smsoft.carnavigationhelper.ui.composable.SyncProgressBlock
import com.smsoft.carnavigationhelper.ui.composable.ThickProgressBar
import com.smsoft.carnavigationhelper.ui.screen.usb.UsbImportRow
import com.smsoft.carnavigationhelper.ui.sync.SyncKind
import com.smsoft.carnavigationhelper.ui.sync.SyncProgressRules

private const val MB = 1024L * 1024L
private const val GB = 1024L * MB
private const val SEPARATOR = " · "

/** The offline maps and regions (the "Offline data" tab of the settings): Home Assistant, downloads, regions. */
@Composable
fun RegionsContent(modifier: Modifier = Modifier, onOpenSync: () -> Unit = {}, onOpenUsb: () -> Unit = {}) {
    val viewModel: RegionsViewModel = hiltViewModel()
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // The region whose delete the user is asked to confirm (its id)
    var deleteId by rememberSaveable { mutableStateOf<String?>(null) }
    // Speed, time left, streams and file names of the pack that is downloading now (one at a time), from the engine
    val transfer by TransferHub.regionProgress.collectAsStateWithLifecycle()

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = SettingsDimens.PagePad),
    ) {
        Spacer(Modifier.height(16.dp))
        UsbImportRow(onClick = onOpenUsb)
        SourceSection(
            ha = state.ha,
            updateCount = state.updateCount,
            tokenRisk = state.tokenRisk,
            deviceName = state.deviceName,
            onDeviceName = { viewModel.setDeviceName(it) },
            onCheck = { viewModel.checkNow() },
            onOpenSync = onOpenSync,
        )
        val chargers by viewModel.chargerUpdate.collectAsStateWithLifecycle()
        val chargerDownload by viewModel.chargerDownload.collectAsStateWithLifecycle()
        chargers?.let { ChargerUpdateRow(it, chargerDownload, onDownload = { viewModel.downloadChargers() }) }
        SettingsHeader(stringResource(R.string.maps_downloads_title))
        ServerField(
            storedValue = state.serverUrl,
            onSave = { viewModel.saveServerUrl(it) },
        )
        SwitchRow(
            title = stringResource(R.string.maps_dl_mobile_title),
            description = stringResource(R.string.maps_dl_mobile_hint),
            checked = state.mobileData,
            onChange = { viewModel.setMobileData(it) },
        )
        SwitchRow(
            title = stringResource(R.string.maps_ha_mobile_title),
            description = stringResource(R.string.maps_ha_mobile_hint),
            checked = state.haMobile,
            onChange = { viewModel.setHaMobile(it) },
        )
        if (state.batteryNotice) {
            BatteryNotice(onAnswered = { viewModel.answerBatteryNotice() })
        }
        SettingsHeader(stringResource(R.string.maps_regions_title))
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
            StatusLine(stringResource(R.string.maps_error_catalogue), SettingsTone.Error)
        }
        state.items.forEach { item ->
            val failed = item.download as? RegionDlState.Failed
            if (failed != null) {
                StatusLine(
                    stringResource(R.string.maps_error_format, item.region.name, errorText(failed.error)),
                    SettingsTone.Error,
                )
            }
        }
        Spacer(Modifier.height(SettingsDimens.SectionTop))
        SettingsDescription(stringResource(R.string.maps_routing_limit), maxLines = Int.MAX_VALUE)
        Spacer(Modifier.height(SettingsDimens.RowGap))
        SettingsDescription(stringResource(R.string.maps_licence), maxLines = Int.MAX_VALUE)
        Spacer(Modifier.height(16.dp))
    }

    val toDeleteItem = state.items.firstOrNull { it.region.id == deleteId }
    val toDelete = toDeleteItem?.region
    if (toDelete != null) {
        AlertDialog(
            onDismissRequest = { deleteId = null },
            title = { HideSystemBarsInDialog(); Text(stringResource(R.string.maps_delete_title), fontSize = 22.sp) },
            text = {
                Column {
                    Text(stringResource(R.string.maps_pack_delete_message, toDelete.name))
                    val shared = toDeleteItem.sharedWith
                    if (shared.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.maps_delete_shared, shared.joinToString(", ")))
                    }
                    if (toDeleteItem.requested) {
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.maps_delete_requested))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.delete(toDelete)
                        deleteId = null
                    },
                    modifier = Modifier.heightIn(min = SettingsDimens.ButtonMin),
                ) {
                    Text(stringResource(R.string.maps_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteId = null }, modifier = Modifier.heightIn(min = SettingsDimens.ButtonMin)) {
                    Text(stringResource(R.string.maps_cancel))
                }
            },
        )
    }
}

// Newer charger databases on the add-on: downloaded only with this button
@Composable
private fun ChargerUpdateRow(pending: ResourcePending, state: ResourceDownloadState, onDownload: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        SettingsHeader(stringResource(R.string.maps_chargers_title))
        SettingsDescription(stringResource(R.string.maps_chargers_update, pending.count, formatBytes(pending.bytes)), maxLines = 3)
        when (state) {
            ResourceDownloadState.DOWNLOADING -> StatusLine(stringResource(R.string.maps_chargers_downloading), SettingsTone.Neutral)
            ResourceDownloadState.FAILED -> StatusLine(stringResource(R.string.maps_chargers_failed), SettingsTone.Error)
            ResourceDownloadState.NEEDS_NETWORK -> StatusLine(stringResource(R.string.maps_dl_waiting_wifi), SettingsTone.Notice)
            ResourceDownloadState.IDLE -> Unit
        }
        ActionButtons {
            SettingsButton(
                text = stringResource(R.string.maps_ha_update),
                onClick = onDownload,
                primary = true,
                enabled = state != ResourceDownloadState.DOWNLOADING,
            )
        }
    }
}

// Saved when the field loses focus. Text that is not an http:// or https:// address is marked and not saved.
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
    SettingsTextField(
        modifier = Modifier.onFocusChanged { focus ->
            if (hadFocus && !focus.isFocused) {
                val current = text
                if (current != null && onSave(current)) text = null
            }
            hadFocus = focus.isFocused
        },
        value = typed ?: storedValue,
        onValueChange = { text = it },
        label = stringResource(R.string.maps_server_label),
        placeholder = "http://192.168.1.10:8080",
        isError = invalid,
        supportingText = if (invalid) stringResource(R.string.maps_server_invalid) else null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
    )
}

// "Keep the box awake while installing": opens the system page that exempts the app from battery optimisation (or the
// list of apps when the direct page is not there). Shown once
@Composable
private fun BatteryNotice(onAnswered: () -> Unit) {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth()) {
        SettingsHeader(stringResource(R.string.maps_battery_title))
        SettingsDescription(stringResource(R.string.maps_battery_text), maxLines = 4)
        ActionButtons {
            SettingsButton(
                text = stringResource(R.string.maps_battery_button),
                primary = true,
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
            )
            SettingsButton(text = stringResource(R.string.maps_battery_later), onClick = onAnswered)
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
        Text(text = item.region.name, style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
        if (item.onHa || item.updateAvailable || item.requested || item.removeRequested || item.declined) {
            FlowRow(
                modifier = Modifier.padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (item.declined) SettingsBadge(stringResource(R.string.maps_ha_declined_badge), SettingsTone.Error)
                if (item.requested && !item.declined) SettingsBadge(stringResource(R.string.maps_ha_requested_badge), SettingsTone.Ok)
                if (item.removeRequested) SettingsBadge(stringResource(R.string.maps_ha_remove_badge), SettingsTone.Error)
                if (item.onHa) SettingsBadge(stringResource(R.string.maps_ha_badge))
                if (item.updateAvailable) SettingsBadge(stringResource(R.string.maps_ha_update_badge), SettingsTone.Notice)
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
        // One line: size, source and (when no progress block says it) the state
        val missingText = item.missingKinds.map { kindName(it) }.joinToString(", ")
        val sourceName = stringResource(
            if (item.downloadSource == RegionSource.HOME_ASSISTANT) R.string.maps_source_ha else R.string.maps_source_builtin
        )
        val stateText = when {
            progress != null -> null
            waiting != null && waiting.queuePosition > 0 -> stringResource(R.string.maps_dl_queued_position, waiting.queuePosition)
            // A connection lost while the car went to sleep is no error: it goes on by itself
            waiting != null && waiting.interrupted -> stringResource(R.string.maps_dl_interrupted)
            waiting != null -> stringResource(
                if (waiting.needsUnmetered) R.string.maps_dl_waiting_wifi else R.string.maps_dl_waiting_network
            )
            status == PackStatus.COMPLETE -> stringResource(R.string.maps_installed)
            status == PackStatus.PARTIAL -> stringResource(R.string.maps_partial, missingText)
            else -> stringResource(R.string.maps_not_installed)
        }
        SettingsDescription(
            listOfNotNull(
                stringResource(R.string.maps_total_size, formatBytes(item.region.totalBytes)),
                if (item.downloadSource == RegionSource.HOME_ASSISTANT) stringResource(R.string.maps_source_line, sourceName) else null,
                stateText,
            ).joinToString(SEPARATOR),
            maxLines = 3,
        )
        // The parts of the pack in one line; what is missing is named in the state above
        SettingsDescription(
            item.region.files.map { file -> kindName(file.kind) + " " + formatBytes(file.bytes) }.joinToString(SEPARATOR),
            maxLines = 3,
        )
        if (item.declined) {
            StatusLine(stringResource(R.string.maps_ha_declined), SettingsTone.Error)
        }
        if (item.removeRequested && status != PackStatus.NOT_INSTALLED) {
            StatusLine(stringResource(R.string.maps_ha_remove_pending), SettingsTone.Error)
        }
        ActionButtons {
            if (active) {
                SettingsButton(text = stringResource(R.string.maps_cancel), onClick = onCancel)
            } else {
                if (status != PackStatus.COMPLETE) {
                    SettingsButton(
                        text = stringResource(
                            when {
                                item.updateAvailable -> R.string.maps_ha_update
                                status == PackStatus.PARTIAL -> R.string.maps_complete
                                else -> R.string.maps_download
                            }
                        ),
                        onClick = onDownload,
                        primary = true,
                        enabled = item.canStart,
                    )
                }
                if (status == PackStatus.COMPLETE && item.updateAvailable) {
                    SettingsButton(
                        text = stringResource(R.string.maps_ha_update),
                        onClick = onDownload,
                        primary = true,
                        enabled = item.canStart,
                    )
                }
                if (status != PackStatus.NOT_INSTALLED) {
                    SettingsButton(text = stringResource(R.string.maps_delete), onClick = onDelete)
                }
            }
        }
        // Bytes that are already here (the partial files), also right after the app was started
        if (waiting != null && waiting.queuePosition == 0 && waiting.bytesDone > 0) {
            Spacer(Modifier.height(8.dp))
            SettingsDescription(
                stringResource(
                    R.string.maps_dl_progress,
                    formatBytes(waiting.bytesDone),
                    formatBytes(item.region.totalBytes),
                ),
            )
            Spacer(Modifier.height(4.dp))
            ThickProgressBar((waiting.bytesDone.toDouble() / item.region.totalBytes).coerceIn(0.0, 1.0).toFloat())
        }
        // The built-in server address is asked once in the server field above, not under every region
        if ((status != PackStatus.COMPLETE || item.updateAvailable) && !active && !item.canStart && item.downloadSource == RegionSource.HOME_ASSISTANT) {
            StatusLine(
                stringResource(
                    if (item.downloadSource == RegionSource.HOME_ASSISTANT) R.string.maps_ha_need_reachable
                    else R.string.maps_need_server
                ),
                SettingsTone.Notice,
            )
        }
    }
}

@Composable
private fun errorText(error: RegionDownloadError): String = regionErrorMessage(LocalContext.current, error)

// "Home Assistant": state of the connection to the add-on, last check, the Check now button, and the number of
// regions with a newer version
@Composable
private fun SourceSection(
    ha: HaStatus,
    updateCount: Int,
    tokenRisk: TokenRisk,
    deviceName: String,
    onDeviceName: (String) -> Unit,
    onCheck: () -> Unit,
    onOpenSync: () -> Unit,
) {
    val needsSetup = ha.connection == HaConnection.NOT_CONFIGURED || ha.connection == HaConnection.UNAUTHORIZED
    Column(Modifier.fillMaxWidth()) {
        SettingsHeader(stringResource(R.string.maps_source_title))
        val (statusRes, tone) = when (ha.connection) {
            HaConnection.NOT_CONFIGURED -> R.string.maps_ha_not_configured to SettingsTone.Neutral
            HaConnection.CHECKING -> R.string.maps_ha_checking to SettingsTone.Neutral
            HaConnection.REACHABLE -> R.string.maps_ha_reachable to SettingsTone.Ok
            HaConnection.UNREACHABLE -> R.string.maps_ha_unreachable to SettingsTone.Error
            HaConnection.UNAUTHORIZED -> R.string.maps_ha_unauthorized to SettingsTone.Error
        }
        StatusLine(stringResource(statusRes), tone)
        val last = ha.lastCheckMs
        if (last != null && ha.connection != HaConnection.NOT_CONFIGURED) {
            StatusLine(stringResource(R.string.maps_ha_last_check, formatTime(last)))
        }
        if (needsSetup) {
            SettingsDescription(stringResource(R.string.maps_ha_hint_configure))
        }
        ActionButtons {
            if (needsSetup) {
                SettingsButton(text = stringResource(R.string.maps_ha_open_sync), onClick = onOpenSync, primary = true)
            }
            SettingsButton(
                text = stringResource(R.string.maps_ha_check_now),
                onClick = onCheck,
                enabled = ha.connection != HaConnection.NOT_CONFIGURED && ha.connection != HaConnection.CHECKING,
            )
        }
        if (tokenRisk == TokenRisk.CLEARTEXT_PUBLIC) {
            StatusLine(stringResource(R.string.maps_ha_cleartext_warning), SettingsTone.Error)
            SettingsDescription(stringResource(R.string.maps_ha_cleartext_hint))
        }
        if (updateCount > 0) {
            Spacer(Modifier.height(SettingsDimens.RowGap))
            SettingsBadge(stringResource(R.string.maps_ha_updates_found, updateCount), SettingsTone.Notice)
        }
        DeviceNameField(storedValue = deviceName, onSave = onDeviceName)
    }
}

// The name of this device in the add-on's list of devices. Saved when the field loses focus; empty = the device model
@Composable
private fun DeviceNameField(storedValue: String, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf<String?>(null) }
    var hadFocus by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    SettingsTextField(
        modifier = Modifier.onFocusChanged { focus ->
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
        label = stringResource(R.string.maps_ha_device_name),
        placeholder = android.os.Build.MODEL.orEmpty(),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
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
