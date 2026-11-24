package com.smsoft.carnavigationhelper.data.database.repository

import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import com.smsoft.carnavigationhelper.repository.PrivatePreferences
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import com.smsoft.carnavigationhelper.repository.privateDataStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

// What the folder scan reports: the counts so far (all songs found, their duration in ms and size in bytes)
data class ScanState(
    val running: Boolean = false,
    val count: Int = 0,
    val durationMs: Long = 0,
    val sizeBytes: Long = 0,
)

// Decisions of the scan as pure functions
object ScanRules {
    // One scan at a time: a second one would list the folder in parallel and the one that commits last wins
    fun canStart(state: ScanState): Boolean = !state.running

    fun started(state: ScanState): ScanState = state.copy(running = true)

    // Stop clears the flag itself: a job cancelled before its first line never reaches its finally
    fun stopped(state: ScanState): ScanState = state.copy(running = false)

    // Old music folders (tree URIs) whose persisted read grant can be given back. Only after a rescan has replaced the
    // playlist: no song may still use the old tree, and the folder must not be the current one (picked again). A
    // scan that found no songs leaves the old rows in place, so then nothing is released
    fun releasable(pending: Set<String>, current: String, songUris: List<String>): Set<String> {
        if (songUris.isEmpty()) return emptySet()
        return pending.filterTo(HashSet()) { old ->
            old != current && songUris.none { it.startsWith("$old/document/") }
        }
    }

    fun progress(state: ScanState, count: Int, durationMs: Long, sizeBytes: Long): ScanState =
        state.copy(count = count, durationMs = durationMs, sizeBytes = sizeBytes)

    // A stopped or failed scan leaves the old playlist, so its counts are dropped for those of the playlist table
    fun finished(state: ScanState, count: Int, durationMs: Long, sizeBytes: Long): ScanState =
        ScanState(running = false, count = count, durationMs = durationMs, sizeBytes = sizeBytes)
}

// Owns the one rescan of the music folder. It lives as long as the app, not as long as the settings screen, so the scan
// goes on after Back and a reopened screen shows its progress and can stop it
@Singleton
class PlaylistScanner @Inject constructor(
    private val playerRepository: PlayerRepository,
    private val userPreferencesRepository: UserPreferencesRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(ScanState())
    val state: StateFlow<ScanState> = _state.asStateFlow()
    private var job: Job? = null
    // Identifies the scan that owns the state. A cancelled scan's finally block runs late, after a newer scan may have
    // started, and must not overwrite that scan's running flag and progress
    private var currentToken: Any? = null
    // Folders the user replaced; their read grant is released once a rescan has swapped the playlist over. Also kept
    // in the private preferences, so a process death before that rescan does not leak the grant
    private val replacedFolders = HashSet<String>()

    // Called when a new folder was picked. The old rows keep the old tree URIs until the rescan, so nothing is released now
    suspend fun folderReplaced(context: Context, oldFolder: String) {
        if (oldFolder.isEmpty()) return
        synchronized(this) { replacedFolders.add(oldFolder) }
        PrivatePreferences.addPendingFolder(context.applicationContext.privateDataStore, oldFolder)
    }

    private fun isCurrent(token: Any): Boolean = synchronized(this) { currentToken === token }

    // Holds only the application context, never an Activity. Does nothing while a scan runs
    @Synchronized
    fun start(context: Context) {
        // A launched job that has not set running yet still counts as a scan, so two starts never overlap
        if (!ScanRules.canStart(_state.value) || job?.isActive == true) return
        val appContext = context.applicationContext
        val token = Any()
        currentToken = token
        job = scope.launch {
            // Set here, not before launch: a job cancelled before it starts never runs its finally, so the flag
            // would stay true forever
            if (isCurrent(token)) _state.update(ScanRules::started)
            try {
                val path = userPreferencesRepository.playerPlaylistPathFlow.first()
                if (path.isNotEmpty()) {
                    // A grant left over from an earlier process whose rescan did finish: no row uses it any more
                    releaseOldGrants(appContext, path)
                    playerRepository.updatePlaylist(appContext, path.toUri()) {
                        if (isCurrent(token)) _state.update { s -> ScanRules.progress(s, it.first, it.second, it.third) }
                    }
                    releaseOldGrants(appContext, path)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // e.g. SecurityException when the folder grant was revoked, the old playlist stays
            } finally {
                withContext(NonCancellable) {
                    val songs = playerRepository.getAll.first() + playerRepository.getBlacklisted.first()
                    // Only the newest scan reports; an older one leaves the state to it
                    synchronized(this@PlaylistScanner) {
                        if (currentToken === token) {
                            _state.value = ScanRules.finished(
                                _state.value, songs.size, songs.sumOf { it.duration }, songs.sumOf { it.fileSize }
                            )
                        }
                    }
                }
            }
        }
    }

    // The playlist is replaced only when a scan finishes (PlayerRepository.updatePlaylist), so a stopped one leaves
    // the old playlist in place
    @Synchronized
    fun stop() {
        job?.cancel()
        _state.update(ScanRules::stopped)
    }

    // Not @Synchronized: it suspends, and the lock must not be held across that
    private suspend fun releaseOldGrants(context: Context, current: String) {
        val store = context.applicationContext.privateDataStore
        val pending = synchronized(this) { replacedFolders.toSet() } + PrivatePreferences.getPendingFolders(store)
        if (pending.isEmpty()) return
        val songs = playerRepository.getAll.first() + playerRepository.getBlacklisted.first()
        for (old in ScanRules.releasable(pending, current, songs.map { it.contentUri })) {
            try {
                context.contentResolver.releasePersistableUriPermission(
                    old.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) {
                // No such grant (never taken, or already gone): nothing to give back
            }
            synchronized(this) { replacedFolders.remove(old) }
            PrivatePreferences.removePendingFolder(store, old)
        }
    }
}
