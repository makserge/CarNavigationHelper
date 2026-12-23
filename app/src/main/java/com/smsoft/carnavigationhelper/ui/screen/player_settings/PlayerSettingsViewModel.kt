package com.smsoft.carnavigationhelper.ui.screen.player_settings

import android.content.Context
import android.provider.DocumentsContract
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.net.toUri
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.smsoft.carnavigationhelper.data.database.repository.PlayerRepository
import com.smsoft.carnavigationhelper.data.database.repository.PlaylistScanner
import com.smsoft.carnavigationhelper.data.server.ServerState
import com.smsoft.carnavigationhelper.data.sync.ContentSyncRepository
import com.smsoft.carnavigationhelper.data.sync.SyncScheduler
import com.smsoft.carnavigationhelper.data.sync.SyncState
import com.smsoft.carnavigationhelper.data.wifi.WifiNetworks
import com.smsoft.carnavigationhelper.service.ContentServerService
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import com.smsoft.carnavigationhelper.data.database.entity.Song
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class PlayerSettingsViewModel @Inject constructor(
    private val userPreferencesRepository: UserPreferencesRepository,
    private val playerRepository: PlayerRepository,
    private val contentSyncRepository: ContentSyncRepository,
    private val playlistScanner: PlaylistScanner,
) : ViewModel() {
    val playlistPath: Flow<String>
        get() = userPreferencesRepository.playerPlaylistPathFlow

    val volumeNormalization: Flow<Boolean>
        get() = userPreferencesRepository.volumeNormalizationFlow

    val showNowPlaying: Flow<Boolean>
        get() = userPreferencesRepository.showNowPlayingFlow

    fun setShowNowPlaying(enabled: Boolean) {
        CoroutineScope(Dispatchers.IO).launch {
            userPreferencesRepository.setShowNowPlaying(enabled)
        }
    }

    val playerGain: Flow<Double>
        get() = userPreferencesRepository.playerGainFlow

    val blacklist: Flow<List<Song>>
        get() = playerRepository.getBlacklisted

    var audioFilesCount = mutableIntStateOf(0)
    var audioFilesDuration = mutableLongStateOf(0)
    var audioFilesSize = mutableLongStateOf(0)
    // Follows the scanner, which outlives this screen: a reopened screen shows a scan that is still running
    var isPlaylistUpdating = mutableStateOf(playlistScanner.state.value.running)

    val syncUrl: Flow<String>
        get() = userPreferencesRepository.syncUrlFlow

    val syncToken: Flow<String>
        get() = userPreferencesRepository.syncTokenFlow

    val syncAuto: Flow<Boolean>
        get() = userPreferencesRepository.syncAutoFlow

    val syncMaxPercent: Flow<Int>
        get() = userPreferencesRepository.syncMaxPercentFlow

    val syncWifi: Flow<String>
        get() = userPreferencesRepository.syncWifiFlow

    val serverEnabled: Flow<Boolean>
        get() = userPreferencesRepository.serverEnabledFlow

    val serverPort: Flow<Int>
        get() = userPreferencesRepository.serverPortFlow

    val serverKey: Flow<String>
        get() = userPreferencesRepository.serverKeyFlow

    // What the server really does: the switch (serverEnabled) stays on when Android refused a start in the background
    val serverState: StateFlow<ServerState>
        get() = ContentServerService.state

    fun setSyncWifi(ssid: String) {
        CoroutineScope(Dispatchers.IO).launch { userPreferencesRepository.setSyncWifi(ssid) }
    }

    // Networks in range from the last Wi-Fi scan. Needs location permission; calls back on the main thread with the
    // list. Tied to this ViewModel, so a closed screen gets no callback and its context is not kept
    fun loadNetworks(context: Context, onResult: (List<String>) -> Unit) {
        val appContext = context.applicationContext
        viewModelScope.launch {
            onResult(withContext(Dispatchers.IO) { WifiNetworks.visibleNetworks(appContext) })
        }
    }

    fun setServerEnabled(context: Context, enabled: Boolean) {
        CoroutineScope(Dispatchers.IO).launch {
            userPreferencesRepository.setServerEnabled(enabled)
            if (enabled) {
                ContentServerService.start(context.applicationContext)
            } else {
                ContentServerService.stop(context.applicationContext)
            }
        }
    }

    // Turning the switch on also saves the port and key typed so far, so the server never starts with a key the
    // user has not applied yet. A key the server would refuse leaves the switch off
    fun enableServer(context: Context, port: Int, key: String) {
        CoroutineScope(Dispatchers.IO).launch {
            if (!userPreferencesRepository.setServer(port, key)) return@launch
            userPreferencesRepository.setServerEnabled(true)
            ContentServerService.start(context.applicationContext)
        }
    }

    // Saves port and key; restarts the server if it is on
    fun applyServer(context: Context, port: Int, key: String) {
        CoroutineScope(Dispatchers.IO).launch {
            if (!userPreferencesRepository.setServer(port, key)) return@launch
            if (userPreferencesRepository.serverEnabledFlow.first()) {
                ContentServerService.start(context.applicationContext)
            }
        }
    }

    // The switch is on but the server does not run (Android refused a start in the background): starts it now, while
    // the app is visible. The stored port and key are used, as at every start
    fun startServerNow(context: Context) {
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                ContentServerService.start(appContext)
            } catch (_: Exception) {
                // Refused again: the settings keep showing "not running" with the button
            }
        }
    }

    // Applied at the next sync: the oldest synced files are removed if the new limit is smaller
    fun saveSyncMaxPercent(percent: Int) {
        CoroutineScope(Dispatchers.IO).launch {
            userPreferencesRepository.setSyncMaxPercent(percent)
        }
    }

    // The running or last sync (manual or automatic). It lives in the singleton repository, so it survives this
    // screen: a sync started earlier still shows its progress and can be stopped
    val syncState: StateFlow<SyncState>
        get() = contentSyncRepository.state

    // Bytes, speed, time left, streams and current files of the running or last music sync (null before the first run).
    // Straight from the transfer engine, so the block follows the copy itself
    val transferProgress: StateFlow<com.smsoft.carnavigationhelper.data.transfer.TransferProgress?>
        get() = contentSyncRepository.transferProgress

    // The newest lines of the transfer log (debug viewer); empty until the viewer is opened
    private val _transferLog = kotlinx.coroutines.flow.MutableStateFlow<List<String>>(emptyList())
    val transferLog: StateFlow<List<String>> = _transferLog

    // Reads the log file off the main thread. The folder is the one the transfers write to
    fun loadTransferLog(context: Context) {
        val appContext = context.applicationContext
        viewModelScope.launch(Dispatchers.IO) {
            com.smsoft.carnavigationhelper.data.transfer.TransferLog.install(appContext.getExternalFilesDir(null) ?: appContext.filesDir)
            _transferLog.value = com.smsoft.carnavigationhelper.data.transfer.TransferLog.tail(
                com.smsoft.carnavigationhelper.ui.sync.TransferLogRules.MAX_LINES,
            )
        }
    }

    // Synced files a held mass removal would remove; stored, so it is shown after an app restart too
    val heldRemovals: Flow<Int>
        get() = contentSyncRepository.heldRemovals

    init {
        // The totals follow the playlist table, so they change during a sync as songs are added.
        // Tied to this ViewModel, so the collector ends when the screen is closed
        viewModelScope.launch(Dispatchers.IO) {
            combine(playerRepository.playlist, playerRepository.getBlacklisted) { active, blacklisted ->
                active + blacklisted
            }.collect { items -> applySummary(items) }
        }
        viewModelScope.launch {
            playlistScanner.state.collect { scan ->
                isPlaylistUpdating.value = scan.running
                if (scan.running) {
                    audioFilesCount.intValue = scan.count
                    audioFilesDuration.longValue = scan.durationMs
                    audioFilesSize.longValue = scan.sizeBytes
                } else {
                    // Idle or just ended (a stopped scan too): the counts are those of the playlist that is there
                    applySummary(withContext(Dispatchers.IO) {
                        playerRepository.getAll.first() + playerRepository.getBlacklisted.first()
                    })
                }
            }
        }
    }

    // All songs of the folder like the rescan counts them, blacklisted ones included
    private fun applySummary(items: List<Song>) {
        var totalDuration = 0L
        var totalSize = 0L
        for (item in items) {
            totalDuration += item.duration
            totalSize += item.fileSize
        }
        audioFilesCount.intValue = items.count()
        audioFilesDuration.longValue = totalDuration
        audioFilesSize.longValue = totalSize
    }

    suspend fun updateField(key: Preferences.Key<out Any>, value: String) {
        if (value.isNotEmpty()) {
            userPreferencesRepository.setValue(key, value)
        }
    }

    // The player applies it to the playing song at once
    fun setVolumeNormalization(enabled: Boolean) {
        CoroutineScope(Dispatchers.IO).launch {
            userPreferencesRepository.setVolumeNormalization(enabled)
        }
    }

    // Saved when the slider is released, the player applies it to the playing song at once
    fun setPlayerGain(gainDb: Double) {
        CoroutineScope(Dispatchers.IO).launch {
            userPreferencesRepository.setPlayerGain(gainDb)
        }
    }

    // The folder can only be read with the grant persisted when it was picked. A fresh install (default path)
    // or a backup restore has no grant
    fun hasFolderAccess(context: Context, path: String): Boolean {
        val uri = path.toUri()
        return context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
    }

    // The scan runs in PlaylistScanner, so it goes on after Back and is never started twice
    fun rescanAudioFiles(context: Context) {
        playlistScanner.start(context)
    }

    fun stopRescan() {
        playlistScanner.stop()
    }

    // Saves the new music folder. A running second sync server keeps the folder it was started with, so it restarts
    fun saveFolder(context: Context, uri: String) {
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            // The old folder's grant is released by the scanner after a rescan has replaced the playlist, not now:
            // the playlist rows still use the old tree URIs until then
            val old = userPreferencesRepository.playerPlaylistPathFlow.first()
            if (old != uri) playlistScanner.folderReplaced(appContext, old)
            updateField(UserPreferencesRepository.PLAYER_PLAYLIST_PATH, uri)
            if (userPreferencesRepository.serverEnabledFlow.first()) {
                try {
                    ContentServerService.start(appContext)
                } catch (_: Exception) {
                    // Refused in the background: the settings show "not running" with the start button
                }
            }
        }
    }

    // Turns the automatic sync on or off; the schedule is kept by WorkManager
    fun setAutomaticSync(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            userPreferencesRepository.setAutoSync(enabled)
            SyncScheduler.setAutomatic(appContext, enabled)
        }
    }

    fun saveSyncSettings(url: String, token: String) {
        CoroutineScope(Dispatchers.IO).launch {
            userPreferencesRepository.setSyncSettings(url, token)
        }
    }

    // Copying needs a write grant; folders picked with an older version of the app only have a read grant
    fun hasWriteAccess(context: Context, path: String): Boolean =
        contentSyncRepository.hasWriteAccess(context, path)

    // Saves the address and token, then copies new files from the add-on. Runs in the repository, not here, so
    // leaving the screen does not lose it; the result is shown through syncState
    fun syncNow(context: Context, url: String, token: String) {
        contentSyncRepository.startManualSync(context.applicationContext, url, token)
    }

    // Stops the running sync, manual or automatic. Files already copied stay and are already in the playlist
    fun stopSync() {
        contentSyncRepository.stopSync()
    }

    fun getPathFromUri(path: String): String {
        val docId = DocumentsContract.getTreeDocumentId(path.toUri()) // Returns "1234-ABCD:Music"
        val split = docId.split(":")
        val volumeId = split[0]
        val relativePath = if (split.size > 1) split[1] else ""
        return if (volumeId == "primary") {
            "/storage/emulated/0/$relativePath"
        } else {
            "/storage/$volumeId/$relativePath"
        }
    }
}