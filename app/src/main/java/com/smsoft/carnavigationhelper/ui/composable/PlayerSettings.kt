package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.content.pm.PackageManager
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.smsoft.carnavigationhelper.data.wifi.WifiNetworks
import com.smsoft.carnavigationhelper.data.wifi.WifiRules
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.core.content.ContextCompat
import com.smsoft.carnavigationhelper.data.network.LocalNetworkPermission
import com.smsoft.carnavigationhelper.data.server.ServerState
import com.smsoft.carnavigationhelper.data.server.ServerStateRules
import com.smsoft.carnavigationhelper.data.sync.SyncFailure
import com.smsoft.carnavigationhelper.data.sync.SyncOutcome
import com.smsoft.carnavigationhelper.data.sync.SyncState
import com.smsoft.carnavigationhelper.data.transfer.TransferProgress
import com.smsoft.carnavigationhelper.ui.sync.SyncKind
import com.smsoft.carnavigationhelper.ui.sync.SyncProgressRules
import com.smsoft.carnavigationhelper.repository.AccessKeyRules
import com.smsoft.carnavigationhelper.repository.SyncAddressRules
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.DEFAULT_SERVER_ENABLED
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.DEFAULT_SERVER_KEY
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.DEFAULT_SERVER_PORT
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.DEFAULT_SYNC_WIFI
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.DEFAULT_PLAYER_GAIN_DB
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.DEFAULT_SYNC_AUTO
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.DEFAULT_SYNC_MAX_PERCENT
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.SYNC_MAX_PERCENT_RANGE
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.DEFAULT_SYNC_TOKEN
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.DEFAULT_SYNC_URL
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.DEFAULT_PLAYER_PLAYLIST_PATH
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.DEFAULT_VOLUME_NORMALIZATION
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.PLAYER_GAIN_DB_RANGE
import com.smsoft.carnavigationhelper.ui.screen.player_settings.PlayerSettingsViewModel
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

@Composable
fun PlayerSettings(
    modifier: Modifier,
    viewModel: PlayerSettingsViewModel,
    onPickFolder: () -> Unit,
    onBlacklistAction: () -> Unit,
    part: PlayerSettingsPart = PlayerSettingsPart.ALL,
    afterSync: @Composable () -> Unit = {},
) {
    val context = LocalContext.current

    val playlistPath by viewModel.playlistPath.collectAsStateWithLifecycle(
        initialValue = DEFAULT_PLAYER_PLAYLIST_PATH
    )
    val volumeNormalization by viewModel.volumeNormalization.collectAsStateWithLifecycle(
        initialValue = DEFAULT_VOLUME_NORMALIZATION
    )
    val showNowPlaying by viewModel.showNowPlaying.collectAsStateWithLifecycle(initialValue = true)
    val playerGain by viewModel.playerGain.collectAsStateWithLifecycle(
        initialValue = DEFAULT_PLAYER_GAIN_DB
    )
    val blacklist by viewModel.blacklist.collectAsStateWithLifecycle(
        initialValue = emptyList()
    )
    val syncUrl by viewModel.syncUrl.collectAsStateWithLifecycle(initialValue = DEFAULT_SYNC_URL)
    val syncToken by viewModel.syncToken.collectAsStateWithLifecycle(initialValue = DEFAULT_SYNC_TOKEN)
    val syncAuto by viewModel.syncAuto.collectAsStateWithLifecycle(initialValue = DEFAULT_SYNC_AUTO)
    val syncMaxPercent by viewModel.syncMaxPercent.collectAsStateWithLifecycle(
        initialValue = DEFAULT_SYNC_MAX_PERCENT
    )
    val syncWifi by viewModel.syncWifi.collectAsStateWithLifecycle(initialValue = DEFAULT_SYNC_WIFI)
    val serverEnabled by viewModel.serverEnabled.collectAsStateWithLifecycle(initialValue = DEFAULT_SERVER_ENABLED)
    val serverPort by viewModel.serverPort.collectAsStateWithLifecycle(initialValue = DEFAULT_SERVER_PORT)
    val serverKey by viewModel.serverKey.collectAsStateWithLifecycle(initialValue = DEFAULT_SERVER_KEY)
    val serverState by viewModel.serverState.collectAsStateWithLifecycle()
    val syncState by viewModel.syncState.collectAsStateWithLifecycle()
    val heldRemovals by viewModel.heldRemovals.collectAsStateWithLifecycle(initialValue = 0)
    val transferProgress by viewModel.transferProgress.collectAsStateWithLifecycle()
    val transferLog by viewModel.transferLog.collectAsStateWithLifecycle()
    // Only ever set by the debug feeder of debug builds
    val previewReason by com.smsoft.carnavigationhelper.ui.sync.SyncProgressPreviewState.reason.collectAsStateWithLifecycle()

    val scrollState = rememberScrollState()
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(
                start = SettingsDimens.PagePad,
                end = SettingsDimens.PagePad,
                bottom = SettingsDimens.PagePad,
            )
    ) {
        if (part.library) {
        PlayerPlaylistPath(
            path = viewModel.getPathFromUri(playlistPath),
            onClick = onPickFolder,
        )
        UpdatePlayerContent(
            audioFilesCount = viewModel.audioFilesCount.intValue.toString(),
            audioFilesDuration = viewModel.audioFilesDuration.longValue,
            audioFilesSize = viewModel.audioFilesSize.longValue,
            isPlaylistUpdating = viewModel.isPlaylistUpdating.value,
            onClick = {
                // Without access to the folder the scan can not read it, so let the user pick it first
                if (viewModel.hasFolderAccess(context, playlistPath)) {
                    viewModel.rescanAudioFiles(context)
                } else {
                    onPickFolder()
                }
            },
            onStop = { viewModel.stopRescan() },
        )
        ShowNowPlaying(
            checked = showNowPlaying,
            onCheckedChange = { viewModel.setShowNowPlaying(it) }
        )
        VolumeNormalization(
            checked = volumeNormalization,
            onCheckedChange = { viewModel.setVolumeNormalization(it) }
        )
        PlayerGain(
            gainDb = playerGain,
            onGainChange = { viewModel.setPlayerGain(it) }
        )
        Blacklist(
            count = blacklist.size,
            onClick = onBlacklistAction
        )
        }
        if (part.sync) {
        ContentSync(
            url = syncUrl,
            token = syncToken,
            automatic = syncAuto,
            maxPercent = syncMaxPercent,
            onMaxPercentChange = { viewModel.saveSyncMaxPercent(it) },
            status = syncStatusText(syncState, heldRemovals),
            progress = transferProgress,
            automaticRun = syncState.automatic,
            endReason = syncEndReason(syncState) ?: previewReason,
            transferLog = transferLog,
            onLoadTransferLog = { viewModel.loadTransferLog(context) },
            // The last sync (also an automatic one that ran unseen) found the Local network permission missing
            localNetworkMissing = !syncState.running &&
                (syncState.outcome as? SyncOutcome.Failed)?.reason == SyncFailure.LOCAL_NETWORK_DENIED,
            // The engine's own state counts too: bytes that move can be stopped
            syncing = syncState.running || SyncProgressRules.isActive(transferProgress),
            onSave = { u, t -> viewModel.saveSyncSettings(u, t) },
            onAutomaticChange = { viewModel.setAutomaticSync(context, it) },
            onSyncNow = { u, t ->
                // The sync itself reports the missing write grant; the picker lets the user give it right away
                if (!viewModel.hasWriteAccess(context, playlistPath)) onPickFolder()
                viewModel.syncNow(context, u, t)
            },
            onStop = { viewModel.stopSync() },
            wifi = syncWifi,
            onWifiChange = { viewModel.setSyncWifi(it) },
            scanNetworks = { callback -> viewModel.loadNetworks(context, callback) },
        )
        afterSync()
        ContentServerSection(
            enabled = serverEnabled,
            port = serverPort,
            key = serverKey,
            state = serverState,
            onEnable = { port, key -> viewModel.enableServer(context, port, key) },
            onDisable = { viewModel.setServerEnabled(context, false) },
            onApply = { port, key -> viewModel.applyServer(context, port, key) },
            onStartNow = { viewModel.startServerNow(context) },
        )
        }
    }
}

/** Which rows [PlayerSettings] shows: the music library (folder, scan, volume, blacklist), the sync rows, or both. */
enum class PlayerSettingsPart(val library: Boolean, val sync: Boolean) {
    ALL(true, true),
    LIBRARY(true, false),
    SYNC(false, true),
}

// The informer with the playing song over the map; the whole row switches
@Composable
private fun ShowNowPlaying(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    SwitchRow(
        title = stringResource(R.string.settings_show_now_playing),
        checked = checked,
        onChange = onCheckedChange,
    )
}

@Composable
private fun VolumeNormalization(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    SwitchRow(
        title = stringResource(R.string.volume_normalization),
        checked = checked,
        onChange = onCheckedChange,
        description = stringResource(R.string.volume_normalization_hint),
    )
}

// Extra gain for all songs, saved to 0.1 dB when the slider is released. It moves while dragging
@Composable
private fun PlayerGain(
    gainDb: Double,
    onGainChange: (Double) -> Unit
) {
    // Follows the stored value, but keeps the dragged value until it is saved
    val sliderValue = remember(gainDb) { mutableFloatStateOf(gainDb.toFloat()) }
    SliderRow(
        title = stringResource(R.string.player_gain),
        valueText = stringResource(R.string.gain_value, sliderValue.floatValue),
        value = sliderValue.floatValue,
        range = PLAYER_GAIN_DB_RANGE.start.toFloat()..PLAYER_GAIN_DB_RANGE.endInclusive.toFloat(),
        steps = 0,
        onValueChange = { sliderValue.floatValue = it },
        onValueChangeFinished = {
            onGainChange((sliderValue.floatValue * 10).roundToInt() / 10.0)
        },
        description = stringResource(R.string.player_gain_hint),
    )
}

// Blacklisted by Next or the dislike button, the list itself is on its own screen. A rescan keeps it for files that are still there
@Composable
private fun Blacklist(
    count: Int,
    onClick: () -> Unit
) {
    NavRow(title = stringResource(R.string.blacklist, count), onClick = onClick)
}

// One way sync from the add-on: new files are copied into the music folder and added to the playlist one by one.
// Address and token are saved when their field loses focus, or together with "Sync now"
@Composable
private fun ContentSync(
    url: String,
    token: String,
    automatic: Boolean,
    maxPercent: Int,
    onMaxPercentChange: (Int) -> Unit,
    status: String,
    progress: TransferProgress?,
    automaticRun: Boolean,
    endReason: String?,
    transferLog: List<String>,
    onLoadTransferLog: () -> Unit,
    localNetworkMissing: Boolean,
    syncing: Boolean,
    onSave: (String, String) -> Unit,
    onAutomaticChange: (Boolean) -> Unit,
    onSyncNow: (String, String) -> Unit,
    onStop: () -> Unit,
    wifi: String,
    onWifiChange: (String) -> Unit,
    scanNetworks: ((List<String>) -> Unit) -> Unit,
) {
    val context = LocalContext.current
    // Android 17+: the add-on is on the local network, so turning the automatic sync on and Sync now ask for the Local
    // network permission first. Each has its own note, right under the control that was refused
    val automaticAccess = rememberLocalNetworkAccess()
    val syncNowAccess = rememberLocalNetworkAccess()
    // Automatic sync posts the held-removal notice; on Android 13+ that needs the notification permission
    val notifications = rememberNotificationAccess()
    var urlText by remember(url) { mutableStateOf(url) }
    var tokenText by remember(token) { mutableStateOf(token) }
    // Only a value the user typed is saved, so a screen opened before the stored values load cannot blank them
    var edited by remember { mutableStateOf(false) }
    // An address that is no address is not saved (the stored one stays); a missing "http://" is added
    val addressNormalized = SyncAddressRules.normalize(urlText)
    val addressOk = addressNormalized != null
    val saveIfEdited = { if (edited) onSave(addressNormalized ?: url, tokenText) }
    // Leaving the screen saves even if a field still has focus; the latest values are read at that moment
    val latestSaveIfEdited by rememberUpdatedState(saveIfEdited)
    DisposableEffect(Unit) {
        onDispose { latestSaveIfEdited() }
    }
    var showToken by remember { mutableStateOf(false) }
    // The token travels in an HTTP header, so only printable ASCII works; an invalid one is not saved
    val tokenOk = AccessKeyRules.isValidSyncToken(tokenText)
    val syncShare = remember(maxPercent) { mutableFloatStateOf(maxPercent.toFloat()) }
    val blockShown = progress != null && SyncProgressRules.showBlock(progress)
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    Column(modifier = Modifier.fillMaxWidth()) {
        SettingsHeader(stringResource(R.string.sync_connection_title))
        SettingsTextField(
            value = urlText,
            onValueChange = { urlText = it; edited = true },
            label = stringResource(R.string.sync_server),
            isError = !addressOk,
            supportingText = if (addressOk) null else stringResource(R.string.sync_bad_address),
            placeholder = "http://192.168.1.10:8100",
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
            modifier = Modifier.onFocusChanged { if (!it.isFocused) saveIfEdited() },
        )
        SettingsTextField(
            value = tokenText,
            onValueChange = { tokenText = it; edited = true },
            label = stringResource(R.string.sync_token),
            isError = !tokenOk,
            supportingText = if (tokenOk) null else stringResource(R.string.sync_token_invalid),
            visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { showToken = !showToken }) {
                    Icon(
                        imageVector = if (showToken) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                        contentDescription = stringResource(
                            if (showToken) R.string.sync_token_hide else R.string.sync_token_show
                        )
                    )
                }
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
            modifier = Modifier.onFocusChanged { if (!it.isFocused) saveIfEdited() },
        )

        SettingsHeader(stringResource(R.string.sync_title))
        // The running sync (or how the last one ended) right under the heading, so it is seen without scrolling: how
        // far, how long, how fast. Stop sits in the block; the Sync now / Stop button further down stays as it was
        if (progress != null && blockShown) {
            SyncProgressBlock(
                progress = progress,
                kind = SyncKind.MUSIC,
                modifier = Modifier.padding(top = 8.dp, bottom = 8.dp),
                caption = if (automaticRun) stringResource(R.string.sync_progress_automatic) else null,
                reason = endReason,
                action = if (syncing) {
                    {
                        SettingsButton(text = stringResource(R.string.sync_progress_stop), onClick = onStop)
                    }
                } else {
                    null
                },
            )
        }
        SettingsDescription(stringResource(R.string.sync_hint))
        SwitchRow(
            title = stringResource(R.string.sync_auto),
            checked = automatic,
            description = stringResource(R.string.sync_auto_hint),
            onChange = { on ->
                // Refused: the switch stays off, as it is only drawn from the stored value
                if (on) {
                    automaticAccess.withPermission { notifications.withPermission { onAutomaticChange(true) } }
                } else {
                    onAutomaticChange(false)
                }
            },
        )
        LocalNetworkNote(automaticAccess)
        if (notifications.tapAgain) {
            StatusLine(stringResource(R.string.permission_answered))
        }
        if (automatic && notifications.off) {
            StatusLine(stringResource(R.string.notifications_off_note), SettingsTone.Notice)
        }
        WifiChoice(wifi = wifi, automatic = automatic, onWifiChange = onWifiChange, scanNetworks = scanNetworks)
        // The automatic sync sends the token on every Wi-Fi the phone joins; over http anyone there can read it
        if (automatic && WifiRules.tokenSentInClear(urlText, wifi)) {
            StatusLine(stringResource(R.string.sync_cleartext_warning), SettingsTone.Error)
        }
        // Share of the storage that synced music may use, saved when the slider is released. The oldest synced
        // files make room for new ones (FIFO). Only files the sync added are ever removed
        SliderRow(
            title = stringResource(R.string.sync_quota_title),
            valueText = stringResource(R.string.sync_quota_value, syncShare.floatValue.roundToInt()),
            value = syncShare.floatValue,
            range = SYNC_MAX_PERCENT_RANGE.first.toFloat()..SYNC_MAX_PERCENT_RANGE.last.toFloat(),
            steps = 0,
            onValueChange = { syncShare.floatValue = it },
            onValueChangeFinished = { onMaxPercentChange(syncShare.floatValue.roundToInt()) },
            description = stringResource(R.string.sync_quota_hint),
        )
        ActionButtons {
            SettingsButton(
                text = stringResource(if (syncing) R.string.sync_stop else R.string.sync_now),
                onClick = {
                    if (syncing) onStop() else syncNowAccess.withPermission { onSyncNow(addressNormalized ?: url, tokenText) }
                },
                primary = true,
                enabled = syncing || (tokenOk && addressOk),
            )
            // The status says the permission is missing; the button leads to where it is allowed
            if (localNetworkMissing) {
                SettingsButton(
                    text = stringResource(R.string.sync_wifi_open_settings),
                    onClick = { openAppSettings(context) },
                )
            }
        }
        // While the block above shows the running copy, the one-line "Copying 3 of 20" would only repeat it
        if (status.isNotEmpty() && !(syncing && blockShown)) {
            StatusLine(status, if (localNetworkMissing) SettingsTone.Error else SettingsTone.Neutral)
        }
        LocalNetworkNote(syncNowAccess)
        TransferLogViewer(lines = transferLog, onLoad = onLoadTransferLog, modifier = Modifier.padding(top = 8.dp))
    }
}

// Why the last sync did not end as a plain success, in one line for the progress block: the failure, or what stopped
// the run early. Null while a sync runs and after a run without a problem
@Composable
private fun syncEndReason(state: SyncState): String? {
    if (state.running) return null
    return when (val outcome = state.outcome) {
        null -> null
        is SyncOutcome.Failed -> stringResource(outcome.reason.messageRes)
        SyncOutcome.Cancelled -> stringResource(R.string.sync_cancelled)
        is SyncOutcome.Finished -> {
            val result = outcome.result
            when {
                result.interruptedBy == SyncFailure.SERVER_ERROR -> stringResource(R.string.sync_interrupted_server)
                result.interruptedBy != null -> stringResource(R.string.sync_interrupted_network)
                result.noSpace -> stringResource(R.string.sync_no_space)
                result.quotaFull -> stringResource(R.string.sync_quota_full)
                else -> null
            }
        }
    }
}

// The running or last sync as text: progress, or the result with any warnings on their own lines.
// heldRemovals is the stored held mass removal: shown also when the sync that held it ran in an earlier process
// (an automatic sync in the background), whose result is not in state
@Composable
private fun syncStatusText(state: SyncState, heldRemovals: Int): String {
    val last = lastSyncText(state)
    val alreadyShown = ((state.outcome as? SyncOutcome.Finished)?.result?.removalsHeld ?: 0) > 0
    if (state.running || heldRemovals <= 0 || alreadyShown) return last
    val warning = stringResource(R.string.sync_removals_held, heldRemovals)
    return if (last.isEmpty()) warning else "$last\n$warning"
}

@Composable
private fun lastSyncText(state: SyncState): String {
    val text = when {
        state.running && state.total == 0 -> stringResource(R.string.sync_syncing)
        state.running -> stringResource(R.string.sync_progress, state.done, state.total)
        else -> when (val outcome = state.outcome) {
            null -> if (state.wifiSkipped) return stringResource(R.string.sync_wifi_skipped) else return ""
            is SyncOutcome.Failed -> stringResource(outcome.reason.messageRes)
            SyncOutcome.Cancelled -> stringResource(R.string.sync_cancelled)
            is SyncOutcome.Finished -> {
                val result = outcome.result
                buildList {
                    if (result.folderChanged) add(stringResource(R.string.sync_folder_changed))
                    if (result.stopped) add(stringResource(R.string.sync_stopped))
                    add(
                        stringResource(
                            R.string.sync_done,
                            result.downloaded, result.removed, result.alreadyThere, result.conflicts, result.failed
                        )
                    )
                    if (result.removalsHeld > 0) add(stringResource(R.string.sync_removals_held, result.removalsHeld))
                    if (result.tooLarge > 0) add(stringResource(R.string.sync_too_large, result.tooLarge))
                    if (result.quotaFull) add(stringResource(R.string.sync_quota_full))
                    if (result.noSpace) add(stringResource(R.string.sync_no_space))
                    when (result.interruptedBy) {
                        null -> {}
                        SyncFailure.SERVER_ERROR -> add(stringResource(R.string.sync_interrupted_server))
                        else -> add(stringResource(R.string.sync_interrupted_network))
                    }
                }.joinToString("\n")
            }
        }
    }
    val shown = if (state.automatic) stringResource(R.string.sync_automatic, text) else text
    // Its own line: the last finished sync (outcome) stays, the skipped automatic run is news on top of it
    if (state.wifiSkipped && !state.running) {
        val skipped = stringResource(R.string.sync_wifi_skipped)
        return if (shown.isEmpty()) skipped else "$shown\n$skipped"
    }
    return shown
}


// Why the app can not read Wi-Fi names yet, shown under the Wi-Fi choice
private enum class LocationProblem { DENIED, APPROXIMATE_ONLY }

// Choose the Wi-Fi network for automatic sync. The list shows the networks in range (needs precise location).
// With a network chosen, the automatic sync checks it in the background, which Android 10+ allows only with
// location "Allow all the time"; without it the sync does not run (SyncWorker), so the user is led to grant it
@Composable
private fun WifiChoice(
    wifi: String,
    automatic: Boolean,
    onWifiChange: (String) -> Unit,
    scanNetworks: ((List<String>) -> Unit) -> Unit,
) {
    val context = LocalContext.current
    var showList by remember { mutableStateOf(false) }
    var networks by remember { mutableStateOf<List<String>>(emptyList()) }
    var locationProblem by remember { mutableStateOf<LocationProblem?>(null) }
    var backgroundGranted by remember { mutableStateOf(WifiNetworks.hasBackgroundLocationPermission(context)) }
    // Refused before: Android shows no request any more, only the app's settings page can grant it
    var backgroundToSettings by remember { mutableStateOf(false) }
    // Background location can only be asked for once foreground location is granted
    var backgroundAfterForeground by remember { mutableStateOf(false) }
    // Granted or revoked in the system settings while this screen was in the background
    LifecycleResumeEffect(Unit) {
        backgroundGranted = WifiNetworks.hasBackgroundLocationPermission(context)
        if (WifiNetworks.hasLocationPermission(context)) locationProblem = null
        onPauseOrDispose { }
    }
    fun showNetworks() {
        scanNetworks { found ->
            networks = found
            showList = true
        }
    }
    // Android 10 shows "Allow all the time" in the request dialog; Android 11+ opens the app's location
    // settings page for this request instead
    val backgroundLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        backgroundGranted = granted || WifiNetworks.hasBackgroundLocationPermission(context)
        if (!backgroundGranted) backgroundToSettings = true
    }
    // Android 12+ ignores a request for precise location alone, so both are asked for. If only approximate is
    // granted, Wi-Fi names stay hidden: say so instead of doing nothing
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val askBackground = backgroundAfterForeground
        backgroundAfterForeground = false
        when {
            result[Manifest.permission.ACCESS_FINE_LOCATION] == true -> {
                locationProblem = null
                if (askBackground) {
                    backgroundLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                } else {
                    showNetworks()
                }
            }
            result[Manifest.permission.ACCESS_COARSE_LOCATION] == true -> locationProblem = LocationProblem.APPROXIMATE_ONLY
            else -> locationProblem = LocationProblem.DENIED
        }
    }
    fun requestLocation() {
        permissionLauncher.launch(
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        )
    }
    fun pick() {
        if (WifiNetworks.hasLocationPermission(context)) showNetworks() else requestLocation()
    }
    fun allowInBackground() {
        when {
            !WifiNetworks.hasLocationPermission(context) -> {
                backgroundAfterForeground = true
                requestLocation()
            }
            backgroundToSettings -> openAppSettings(context)
            else -> backgroundLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        NavRow(
            title = stringResource(R.string.sync_wifi_title),
            description = if (wifi.isBlank()) stringResource(R.string.sync_wifi_any) else wifi,
            onClick = { pick() },
        )
        SettingsDescription(stringResource(R.string.sync_wifi_hint))
    }
    locationProblem?.let { problem ->
        ProblemNote(
            text = stringResource(
                when (problem) {
                    LocationProblem.APPROXIMATE_ONLY -> R.string.sync_wifi_precise_needed
                    LocationProblem.DENIED -> R.string.sync_wifi_location_denied
                }
            ),
            actionLabel = stringResource(R.string.sync_wifi_open_settings),
            onAction = { openAppSettings(context) },
        )
    }
    // Only matters while the automatic sync is on
    if (automatic && wifi.isNotBlank() && !backgroundGranted) {
        ProblemNote(
            text = stringResource(R.string.sync_wifi_background),
            actionLabel = stringResource(
                if (backgroundToSettings) R.string.sync_wifi_open_settings else R.string.sync_wifi_background_allow
            ),
            onAction = { allowInBackground() },
        )
    }

    if (showList) {
        // Shows the cached scan at once and asks for a fresh one; the list follows when its results arrive.
        // Scan results are a protected system broadcast, which a not-exported receiver still gets
        DisposableEffect(Unit) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(receiverContext: Context?, intent: Intent?) {
                    scanNetworks { found -> networks = found }
                }
            }
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            WifiNetworks.requestScan(context)
            onDispose { context.unregisterReceiver(receiver) }
        }
        AlertDialog(
            onDismissRequest = { showList = false },
            title = { HideSystemBarsInDialog(); Text(stringResource(R.string.sync_wifi_title)) },
            text = {
                if (networks.isEmpty()) {
                    Text(stringResource(R.string.sync_wifi_none))
                } else {
                    LazyColumn {
                        items(networks) { name ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 56.dp)
                                    .clickable(role = Role.Button) {
                                        onWifiChange(name)
                                        showList = false
                                    },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(text = name, style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showList = false }) {
                    Text(stringResource(R.string.sync_wifi_close))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    onWifiChange("")
                    showList = false
                }) {
                    Text(stringResource(R.string.sync_wifi_any))
                }
            },
        )
    }
}

// The app's page in the system settings, where any permission can still be granted after it was refused
private fun openAppSettings(context: Context) {
    context.startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())
    )
}

// The Local network step in front of an action that talks to a device on the LAN (Sync now, switching the automatic
// sync or the second sync server on). denied: the user just refused it, so the screen shows where to allow it
private class LocalNetworkAccess(
    val denied: Boolean,
    // The permission was granted but the action that asked for it was lost (the screen was recreated while the system
    // dialog was open), so the user is asked to tap again
    val tapAgain: Boolean,
    val withPermission: (action: () -> Unit) -> Unit,
    // Drops the note of an earlier refusal, for an action that needs no permission and has just run
    val forget: () -> Unit,
)

// Android 17+ blocks the local network for an app that targets API 37 until the user allows it, and a blocked
// connection only times out: the add-on never answers, cyp never reaches the server. So the action runs only with
// the permission: it is asked for first, and a refusal runs nothing (no sync starts, the switch stays off) and sets
// denied. Earlier Android has no such permission: the action runs at once
@Composable
private fun rememberLocalNetworkAccess(): LocalNetworkAccess {
    val context = LocalContext.current
    var denied by remember { mutableStateOf(false) }
    var tapAgain by remember { mutableStateOf(false) }
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pendingAction
        pendingAction = null
        val allowed = granted || LocalNetworkPermission.isGranted(context)
        denied = !allowed
        // Granted with no action left: the activity was recreated while the dialog was open. After a refusal nothing
        // is granted, so the hint would be false (the denied note shows instead)
        tapAgain = allowed && action == null
        if (allowed) action?.invoke()
    }
    // Allowed in the app settings while this screen was in the background: the note is no longer true
    LifecycleResumeEffect(Unit) {
        if (LocalNetworkPermission.isGranted(context)) denied = false
        onPauseOrDispose { }
    }
    return LocalNetworkAccess(
        denied = denied,
        tapAgain = tapAgain,
        withPermission = { action ->
            tapAgain = false
            if (LocalNetworkPermission.isGranted(context)) {
                denied = false
                action()
            } else {
                pendingAction = action
                launcher.launch(LocalNetworkPermission.PERMISSION)
            }
        },
        forget = { denied = false; tapAgain = false },
    )
}

// The notification permission step (Android 13+) in front of an action. The action runs whether or not it is granted:
// the server and the sync work without it, only their notifications are skipped. off: notifications are not allowed now
private class NotificationAccess(
    val off: Boolean,
    // The permission result came with no pending action (the screen was recreated while the dialog was open)
    val tapAgain: Boolean,
    val withPermission: (action: () -> Unit) -> Unit,
)

@Composable
private fun rememberNotificationAccess(): NotificationAccess {
    val context = LocalContext.current
    fun allowed() = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    var off by remember { mutableStateOf(!allowed()) }
    var tapAgain by remember { mutableStateOf(false) }
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
        val nowAllowed = allowed()
        off = !nowAllowed
        val action = pendingAction
        pendingAction = null
        // No action left: the activity was recreated while the dialog was open. The hint is neutral so it is true
        // for a grant and for a refusal; otherwise a refused tap would silently do nothing
        tapAgain = action == null
        action?.invoke()
    }
    // Allowed or refused in the system settings while this screen was in the background
    LifecycleResumeEffect(Unit) {
        off = !allowed()
        onPauseOrDispose { }
    }
    return NotificationAccess(
        off = off,
        tapAgain = tapAgain,
        withPermission = { action ->
            tapAgain = false
            if (allowed()) {
                action()
            } else {
                pendingAction = action
                launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        },
    )
}

// What the user sees after refusing: why nothing started, and the button to the page where it can be allowed.
// Android shows no request again after a second refusal, so the app's settings page is the way
@Composable
private fun LocalNetworkNote(access: LocalNetworkAccess) {
    if (access.tapAgain) {
        StatusLine(stringResource(R.string.permission_granted_tap_again))
    }
    if (!access.denied) return
    val context = LocalContext.current
    ProblemNote(
        text = stringResource(R.string.local_network_denied),
        actionLabel = stringResource(R.string.sync_wifi_open_settings),
        onAction = { openAppSettings(context) },
    )
}

// Second sync server: serves every audio file of the music folder to another system. Off by default; needs a key
// of at least 16 printable ASCII characters. state is what the server really does: the switch stays on when Android
// refused a start in the background
@Composable
private fun ContentServerSection(
    enabled: Boolean,
    port: Int,
    key: String,
    state: ServerState,
    onEnable: (Int, String) -> Unit,
    onDisable: () -> Unit,
    onApply: (Int, String) -> Unit,
    onStartNow: () -> Unit,
) {
    var portText by remember(port) { mutableStateOf(port.toString()) }
    var keyText by remember(key) { mutableStateOf(key) }
    var showKey by remember { mutableStateOf(false) }
    val portValue = portText.toIntOrNull()
    val portOk = portValue != null && portValue in 1024..65535
    val keyOk = AccessKeyRules.isValidServerKey(keyText)
    // An empty field is not an error yet: the red state starts once something was typed or the field was left
    var keyTouched by remember { mutableStateOf(false) }
    var keyHadFocus by remember { mutableStateOf(false) }
    val keyError = !keyOk && (keyTouched || keyText.isNotEmpty())
    val notifications = rememberNotificationAccess()
    // Starting the server needs the Local network permission first (Android 17+: cyp's connections would time out
    // without it), then the notification permission, then the action. Used by the switch, Apply and Start now
    val localNetwork = rememberLocalNetworkAccess()
    fun withServerPermissions(action: () -> Unit) {
        localNetwork.withPermission { notifications.withPermission(action) }
    }
    // A normal start takes a moment, so the warning waits a few seconds and counts again from every change
    var graceOver by remember { mutableStateOf(false) }
    LaunchedEffect(enabled, state) {
        graceOver = false
        if (enabled && state != ServerState.RUNNING) {
            delay(ServerStateRules.NOT_RUNNING_GRACE_MS)
            graceOver = true
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        SettingsHeader(stringResource(R.string.server_title))
        // The whole row is the switch, so TalkBack reads the title with it. Turning on needs a valid port and key
        // (they are saved with it); off always works
        val toggleAllowed = enabled || (portOk && keyOk)
        SwitchRow(
            title = stringResource(R.string.server_switch),
            checked = enabled,
            description = stringResource(R.string.server_hint),
            enabled = toggleAllowed,
            onChange = { on ->
                if (on) {
                    // Refused: nothing is saved or started, so the switch stays off
                    withServerPermissions { onEnable(portValue ?: DEFAULT_SERVER_PORT, keyText.trim()) }
                } else {
                    onDisable()
                }
            },
        )
        LocalNetworkNote(localNetwork)
        if (notifications.tapAgain) {
            StatusLine(stringResource(R.string.permission_answered))
        }
        if (ServerStateRules.showNotRunningHint(enabled, state, graceOver)) {
            ProblemNote(
                text = stringResource(R.string.server_not_running),
                actionLabel = stringResource(R.string.server_start_now),
                onAction = { withServerPermissions { onStartNow() } },
            )
        } else if (enabled && state == ServerState.RUNNING) {
            StatusLine(stringResource(R.string.server_running, port), SettingsTone.Ok)
        }
        SettingsTextField(
            value = portText,
            onValueChange = { portText = it.filter { c -> c.isDigit() }.take(5) },
            label = stringResource(R.string.server_port_label),
            isError = !portOk,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        SettingsTextField(
            value = keyText,
            onValueChange = { keyText = it; keyTouched = true },
            label = stringResource(R.string.server_key_label),
            isError = keyError,
            supportingText = if (keyOk) null else stringResource(R.string.server_key_hint),
            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { showKey = !showKey }) {
                    Icon(
                        imageVector = if (showKey) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                        contentDescription = stringResource(
                            if (showKey) R.string.server_key_hide else R.string.server_key_show
                        )
                    )
                }
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.onFocusChanged {
                if (it.isFocused) keyHadFocus = true else if (keyHadFocus) keyTouched = true
            },
        )
        ActionButtons {
            SettingsButton(
                text = stringResource(R.string.server_apply),
                onClick = {
                    val applyChange = { onApply(portValue ?: DEFAULT_SERVER_PORT, keyText.trim()) }
                    // Server off: Apply only saves, so it must not ask for permissions or be lost by a refusal
                    if (ServerStateRules.applyNeedsLocalNetwork(enabled)) {
                        withServerPermissions(applyChange)
                    } else {
                        // The note of an earlier refusal would contradict this save
                        localNetwork.forget()
                        applyChange()
                    }
                },
                primary = true,
                enabled = portOk && keyOk,
            )
        }
    }
}
