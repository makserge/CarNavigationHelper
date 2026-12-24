package com.smsoft.carnavigationhelper.data.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.smsoft.carnavigationhelper.data.database.repository.PlayerRepository
import com.smsoft.carnavigationhelper.data.network.LocalNetworkPermission
import com.smsoft.carnavigationhelper.data.transfer.AndroidTransferSignals
import com.smsoft.carnavigationhelper.data.transfer.FileQueueDownloader
import com.smsoft.carnavigationhelper.data.transfer.TransferCancel
import com.smsoft.carnavigationhelper.data.transfer.TransferHub
import com.smsoft.carnavigationhelper.data.transfer.TransferLocks
import com.smsoft.carnavigationhelper.data.transfer.TransferLog
import com.smsoft.carnavigationhelper.data.transfer.TransferPhase
import com.smsoft.carnavigationhelper.data.transfer.TransferProgress
import com.smsoft.carnavigationhelper.data.transfer.TransferSession
import com.smsoft.carnavigationhelper.data.transfer.followCoroutine
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import com.smsoft.carnavigationhelper.service.ContentSyncService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

// One way sync: add-on -> device.
// - Keeps the folder structure of the add-on: "Album/CD 1/01.mp3" is copied to the same place below the music folder.
//   Names Android can not store (FAT-invalid characters, too long) are mapped the way Android would, and a folder that
//   already exists under another case or Unicode form is reused (LocalIndex).
// - Keeps the newest files (by the add-on's file date, i.e. arrival time) that fit in the share of the storage set in
//   the settings. Strict FIFO: the first file that does not fit ends the window, older files never jump ahead.
//   A file larger than the whole share is skipped and reported (SyncRules.window).
// - Only files the sync itself added (tracked by local path) are ever removed:
//   - files the server still lists but that fell out of the window, oldest first and only to make room;
//   - files the server no longer lists. An empty list or a mass removal waits for a second sync that reports the same
//     files (SyncRules.absentRemoval), so a server outage can not wipe the synced music.
// - Files are never overwritten. A file with the same path but another size is a conflict and is left alone.
// - The music folder is checked before the add-on is asked anything. A folder the provider can not list (SD card taken
//   out, folder moved) is never taken for an empty one: the run ends as STORAGE_UNAVAILABLE and the records of the
//   synced files stay as they were. Errors of the storage while copying end the run the same way and are not counted
//   as a lost connection (StorageException, SyncStorage.kt).
// - The player's playlist follows song by song, and synced files missing from it (app killed after a copy) are added
//   at the next sync; it is rescanned only if one of those updates failed or many synced files are missing.
@Singleton
class ContentSyncRepository @Inject constructor(
    private val userPreferencesRepository: UserPreferencesRepository,
    private val playerRepository: PlayerRepository,
) {
    private val mutex = Mutex()

    // Automatic runs and the fallback of "Sync now" run here, and the state lives here and not in the settings
    // screen's ViewModel, so a screen opened later shows the sync and can stop it
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var manualJob: Job? = null

    // "Sync now" asked for, until the service that runs it has taken it (or it ended): address and token
    private val manualRequest = AtomicReference<Pair<String, String>?>(null)

    // Id of the ContentSyncService instance that took the request. A late onDestroy of an older instance must not
    // clear the request of a newer tap, so only the owner (or nobody, when nothing was claimed) may end it
    private var manualOwner: String? = null

    // A manual sync is starting or running: set from the tap until the service has ended it
    @Volatile
    private var manualActive = false

    // Set by the Stop button; the running sync (manual or automatic) ends after the current chunk
    @Volatile
    private var stopRequested = false

    // When Stop was pressed in this process (epoch ms). The stored copy (SyncBookkeeping.stoppedAt) covers a restart
    @Volatile
    private var stoppedAt = 0L

    private val _state = MutableStateFlow(SyncState())
    val state: StateFlow<SyncState> = _state.asStateFlow()

    // Bytes, speed, ETA, streams and current files of the running (or last) sync: the same numbers as state.progress,
    // as a flow of their own for the progress block
    val transferProgress: StateFlow<TransferProgress?> get() = TransferHub.music.progress

    // Cancels the connections of the running copy at once (Stop, or the end of the job)
    @Volatile
    private var activeCancel: TransferCancel? = null

    // Synced files that a held mass removal would remove at the next sync (0 = none). Read from the stored
    // bookkeeping, so the warning shows even when the automatic sync that held them ran in a process that is gone
    val heldRemovals: Flow<Int> = userPreferencesRepository.syncBookkeepingFlow
        .map { if (it.pendingRemovals.isEmpty()) 0 else it.pendingRemovalCount }
        .distinctUntilChanged()

    suspend fun autoSyncEnabled(): Boolean = userPreferencesRepository.syncAutoFlow.first()

    suspend fun selectedWifi(): String = userPreferencesRepository.syncWifiFlow.first()

    // Copying needs write access. Folders picked with an older version of the app have a read-only grant
    fun hasWriteAccess(context: Context, path: String): Boolean {
        val uri = path.toUri()
        return context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
    }

    // "Sync now": saves the address and token, then syncs inside ContentSyncService (a foreground service, so the
    // copy goes on when the user leaves the app). The result is shown through state. Ignored while a sync runs
    fun startManualSync(context: Context, url: String, token: String) {
        val appContext = context.applicationContext
        synchronized(this) {
            if (manualActive || manualJob?.isActive == true || _state.value.running) return
            manualActive = true
            manualRequest.set(url to token)
        }
        try {
            ContextCompat.startForegroundService(appContext, ContentSyncService.intent(appContext))
        } catch (e: Exception) {
            // The system refused the service: run as before, in this process, rather than not at all
            Log.w(TAG, "Sync service not started", e)
            manualJob = scope.launch { runManualSync(appContext) }
        }
    }

    // Called by ContentSyncService as soon as it starts: marks the pending request as taken by that instance
    fun claimManualRequest(ownerId: String) {
        synchronized(this) {
            if (manualRequest.get() != null && manualOwner == null) manualOwner = ownerId
        }
    }

    // Called by ContentSyncService once it is in the foreground: runs the requested manual sync to its end
    suspend fun runManualSync(context: Context) {
        // The owner is cleared together with the request: once the request is used, a late onDestroy of the old
        // instance must not pass the owner check and clear a request that a newer tap has set
        val request = synchronized(this) {
            manualOwner = null
            manualRequest.getAndSet(null)
        }
        try {
            if (request == null) return
            userPreferencesRepository.setSyncSettings(request.first, request.second)
            syncNow(context.applicationContext, automatic = false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Already in state.outcome; nothing may escape the service's scope
        } finally {
            manualActive = false
        }
    }

    // The service ended without (or before) running the request, for example the system stopped it
    fun manualServiceEnded(ownerId: String) {
        synchronized(this) {
            // Another instance owns the request, or a newer tap has set one this instance never claimed: leave it
            if (manualOwner != ownerId && (manualOwner != null || manualRequest.get() != null)) return
            manualOwner = null
            manualRequest.set(null)
            if (!_state.value.running) manualActive = false
        }
    }

    // True when an automatic run must not start now: a sync runs or is about to (an automatic run never waits for
    // one), or the user pressed Stop a moment ago
    suspend fun automaticBlocked(): Boolean {
        if (manualActive || _state.value.running || mutex.isLocked) return true
        val stored = userPreferencesRepository.syncBookkeepingFlow.first().stoppedAt
        return !SyncRules.automaticAllowed(System.currentTimeMillis(), maxOf(stoppedAt, stored))
    }

    // An automatic sync that did not start (for example the chosen Wi-Fi could not be checked) is shown like a failed
    // run. A sync that is running keeps its own status
    fun reportAutomaticSkipped(reason: SyncFailure) {
        _state.update {
            when {
                it.running -> it
                // The last finished result stays; the skip is shown beside it as its own line
                reason == SyncFailure.WIFI_MISMATCH -> it.copy(wifiSkipped = true)
                else -> SyncState(automatic = true, outcome = SyncOutcome.Failed(reason))
            }
        }
    }

    // Files already copied stay, and the playlist already has them
    fun stopSync() {
        if (_state.value.running) {
            stoppedAt = System.currentTimeMillis()
            stopRequested = true
            activeCancel?.cancel()
        }
    }

    // Runs one sync and keeps state up to date. Throws SyncException (setup or server problem) or IOException
    // (server not reachable); any other error is wrapped as SyncException(UNEXPECTED) so callers need no catch-all
    suspend fun syncNow(context: Context, automatic: Boolean): SyncResult {
        // An automatic run never queues behind a manual one (it would start the moment that one ends, and could
        // confirm the removal the manual run just held). The worker's next period catches up
        if (automatic) {
            if (!mutex.tryLock()) return NOT_RUN
        } else {
            mutex.lock()
        }
        try {
            return runLocked(context, automatic)
        } finally {
            mutex.unlock()
        }
    }

    private suspend fun runLocked(context: Context, automatic: Boolean): SyncResult {
        // A stop in the last minutes pauses automatic runs
        if (automatic && !SyncRules.automaticAllowed(
                System.currentTimeMillis(),
                maxOf(stoppedAt, userPreferencesRepository.syncBookkeepingFlow.first().stoppedAt)
            )
        ) return NOT_RUN
        stopRequested = false
        _state.value = SyncState(running = true, automatic = automatic)
        var outcome: SyncOutcome = SyncOutcome.Cancelled
        TransferLog.install(context.applicationContext.getExternalFilesDir(null) ?: context.applicationContext.filesDir)
        val tracker = TransferHub.music
        tracker.begin(TransferPhase.LISTING)
        // The progress of the transfer is also part of the state, for the callers that read only that
        val progressJob = scope.launch {
            tracker.progress.collect { p -> _state.update { if (it.running) it.copy(progress = p) else it } }
        }
        try {
            // Android 17+ blocks the local network until the user allows it, and a blocked connection only times out
            // (it would read as "Cannot reach the server"). Reported like the other setup problems, before any network
            // or storage work; not retried, because only the user can fix it
            if (!LocalNetworkPermission.isGranted(context)) {
                throw SyncException(SyncFailure.LOCAL_NETWORK_DENIED, retryable = false)
            }
            val result = withContext(Dispatchers.IO) { sync(context.applicationContext, automatic) }
            outcome = SyncOutcome.Finished(result)
            if (!result.stopped) {
                SyncWorker.updateHeldRemovalsNotification(
                    context.applicationContext, result.removalsHeld, post = automatic
                )
            }
            return result
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncException) {
            outcome = SyncOutcome.Failed(e.reason)
            throw e
        } catch (e: IOException) {
            outcome = SyncOutcome.Failed(SyncFailure.UNREACHABLE)
            throw e
        } catch (e: Exception) {
            // For example a provider error: this sync ends with a message instead of crashing the app
            Log.w(TAG, "Sync failed", e)
            outcome = SyncOutcome.Failed(SyncFailure.UNEXPECTED)
            throw SyncException(SyncFailure.UNEXPECTED, retryable = false, cause = e)
        } finally {
            activeCancel = null
            progressJob.cancel()
            tracker.end(
                when (val o = outcome) {
                    is SyncOutcome.Finished -> if (o.result.stopped) TransferPhase.STOPPED else TransferPhase.DONE
                    is SyncOutcome.Failed -> TransferPhase.FAILED
                    SyncOutcome.Cancelled -> TransferPhase.STOPPED
                }
            )
            _state.value = SyncState(automatic = automatic, outcome = outcome, progress = tracker.progress.value)
            // Stored after the run's own writes, so they can not overwrite it
            if (stopRequested) persistStopTime()
        }
    }

    private suspend fun persistStopTime() {
        withContext(NonCancellable) {
            val stored = userPreferencesRepository.syncBookkeepingFlow.first()
            userPreferencesRepository.setSyncBookkeeping(stored.copy(stoppedAt = stoppedAt))
        }
    }

    private suspend fun sync(context: Context, automatic: Boolean): SyncResult {
        val url = userPreferencesRepository.syncUrlFlow.first()
        val token = userPreferencesRepository.syncTokenFlow.first()
        if (url.isBlank() || token.isBlank()) {
            throw SyncException(SyncFailure.NOT_CONFIGURED, retryable = false)
        }
        val folderPath = userPreferencesRepository.playerPlaylistPathFlow.first()
        if (!hasWriteAccess(context, folderPath)) {
            throw SyncException(SyncFailure.NO_FOLDER_ACCESS, retryable = false)
        }
        val folder = folderPath.toUri()
        val maxPercent = userPreferencesRepository.syncMaxPercentFlow.first()
        var tracked = userPreferencesRepository.syncTrackedFlow.first()
        var bookkeeping = userPreferencesRepository.syncBookkeepingFlow.first()
        // The records belong to one music folder. Another folder: the old records are dropped (those files are the
        // user's files from now on, never removed) and the new folder is stored at once
        val folderChanged = SyncRules.folderChange(bookkeeping.folderUri, folderPath) == SyncRules.FolderChange.CHANGED
        if (folderChanged) {
            tracked = emptySet()
            bookkeeping = SyncBookkeeping(stoppedAt = bookkeeping.stoppedAt, folderUri = folderPath)
            withContext(NonCancellable) {
                userPreferencesRepository.setSyncTracked(tracked)
                userPreferencesRepository.setSyncBookkeeping(bookkeeping)
            }
        } else if (bookkeeping.folderUri != folderPath) {
            // Records of an older version: made in the folder chosen now
            bookkeeping = bookkeeping.copy(folderUri = folderPath)
            // Saved at once: otherwise an early failure loses it and the next run adopts again
            withContext(NonCancellable) { userPreferencesRepository.setSyncBookkeeping(bookkeeping) }
        }
        val signals = AndroidTransferSignals(context)
        val client = SyncClient(url, token, signals)
        val transferCancel = TransferCancel()
        activeCancel = transferCancel
        val tracker = TransferHub.music
        val tmpDir = File(context.getExternalFilesDir(null) ?: context.filesDir, TMP_DIR_NAME)
        val syncStarted = System.currentTimeMillis()

        // Before the add-on is asked anything: the grant of a folder outlives the folder (an SD card taken out, a
        // folder moved or renamed), so the folder must still list. This costs no network, so retrying soon is cheap.
        // It comes after the setup checks (address, token, grant), which only the user can fix
        folderAccess { children(context, folder, DocumentsContract.getTreeDocumentId(folder), "") }

        // Fail closed: the share of the storage and the reserve need the volume's size and free space. If neither the
        // provider nor the volume can tell, nothing is copied or removed
        val space = readSpace(context, folder)
            ?: throw SyncException(SyncFailure.SPACE_UNKNOWN, retryable = true)

        // Network errors here propagate as IOException; the worker retries later
        val remote = client.listFiles().filter { SyncRules.isSafeAudioName(it.name) }.distinctBy { it.name }
        if (stopRequested) return SyncResult(0, 0, 0, 0, 0, noSpace = false, stopped = true, folderChanged = folderChanged)

        // All or nothing: a folder that fails to list ends the run here, before anything is changed or stored
        val nodes = folderAccess { listTree(context, folder) }

        // Leftovers of an interrupted copy are removed, also those an older version left as "x.mp3.sync.part.mp3"
        nodes.filter { !it.isDir && SyncRules.isSyncTemp(it.name) }.forEach { node ->
            deleteQuietly(context, node.uri)
        }
        val fileNodes = nodes.filter { !it.isDir && !SyncRules.isSyncTemp(it.name) }.associateBy { it.relPath }
        val index = LocalIndex(fileNodes.mapValues { it.value.size }, nodes.filter { it.isDir }.map { it.relPath })
        // Local folder path -> (document id, real path); also gets the folders this sync creates
        val dirIds = nodes.filter { it.isDir }.associateTo(ConcurrentHashMap()) { it.relPath to (it.docId to it.relPath) }

        // The storage share is taken from the volume the music folder is on
        val quota: Long? = space.total * maxPercent / 100
        val window = SyncRules.window(remote, quota)

        // Where each listed file is, or would go, on the device
        val aliases = bookkeeping.localNames.toMutableMap()
        val targets = remote.associate { it.name to index.resolve(it.name, aliases[it.name]) }
        val listedPaths = targets.values.mapTo(HashSet()) { it.path }
        val windowPaths = window.files.mapTo(HashSet()) { targets.getValue(it.name).path }
        val mtimeByPath = remote.associate { targets.getValue(it.name).path to it.mtime }

        // Synced files that are on the device. A tracked path that is not (removed by hand, or tracked ahead of a
        // copy that never finished) is ignored
        val trackedPresent = tracked.filter { index.size(it) != null }
        val trackedNow = tracked.toMutableSet()
        var used = trackedPresent.sumOf { index.size(it) ?: 0L }

        val absent = trackedPresent.filter { it !in listedPaths }
        val absentDecision = SyncRules.absentRemoval(
            absent, trackedPresent.size, remote.isEmpty(), bookkeeping.pendingRemovals,
            previousHeldSince = bookkeeping.pendingSince, now = System.currentTimeMillis(), automatic = automatic,
        )
        // A held removal is stored with its size, so the settings warn about it even if this process ends before
        // anyone opens them (heldRemovals)
        val pendingCount = if (absentDecision.pendingKey.isNotEmpty()) absent.size else 0
        val hashMismatches = SyncRules.keptMismatches(bookkeeping.hashMismatches, remote).toMutableMap()
        // Still listed but outside the window: removed oldest first, only when room is needed
        val evictable = trackedPresent
            .filter { it in listedPaths && it !in windowPaths }
            .sortedBy { mtimeByPath[it] ?: 0L }
            .map { it to (index.size(it) ?: 0L) }
            .toMutableList()

        var removed = 0
        var downloaded = 0
        var alreadyThere = 0
        var conflicts = 0
        var failed = 0
        var noSpace = false
        var quotaFull = false
        var stopped = false
        // The storage of the music folder failed during this run (see the finally block)
        var storageFailed = false
        var interruptedBy: SyncFailure? = null
        val interrupted = SyncRules.interruptedCounts(bookkeeping.interruptedCounts, bookkeeping.interrupted, remote)
            .toMutableMap()
        // Synced files this run removed: their folders are checked at the end and removed if nothing is left in them
        val removedPaths = mutableListOf<String>()
        val playlistStale = AtomicBoolean(false)
        val persistedTracked = tracked.toMutableSet()

        // Tags are read and the playlist rows are inserted here, in batches, while the next files download
        val playlistScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val playlistAdds = Channel<PlaylistAdd>(Channel.UNLIMITED)
        val playlistJob = playlistScope.launch {
            val batch = ArrayList<PlaylistAdd>()
            for (first in playlistAdds) {
                batch.clear()
                batch += first
                while (batch.size < PLAYLIST_BATCH) batch += playlistAdds.tryReceive().getOrNull() ?: break
                // Not cancellable: the files are on disk and tracked, so a stop must not leave them out of the playlist.
                // Reading tags is bounded
                try {
                    withContext(NonCancellable) {
                        playerRepository.addSongs(context, batch.map { Triple(it.uri, it.name, it.size) })
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    playlistStale.set(true)
                }
            }
        }

        suspend fun persistTracking() {
            withContext(NonCancellable) {
                userPreferencesRepository.setSyncTracked(trackedNow.toSet())
                userPreferencesRepository.setSyncBookkeeping(
                    bookkeeping.copy(
                        pendingRemovals = absentDecision.pendingKey,
                        interrupted = "",
                        interruptedCounts = interrupted.toMap(),
                        localNames = aliases.toMap(),
                        pendingRemovalCount = pendingCount,
                        hashMismatches = hashMismatches.toMap(),
                        pendingSince = absentDecision.heldSince,
                    )
                )
            }
            persistedTracked.clear()
            persistedTracked += trackedNow
        }

        suspend fun removeLocal(path: String, damaged: Boolean = false) {
            currentCoroutineContext().ensureActive()
            val node = fileNodes[path] ?: return
            if (!deleteQuietly(context, node.uri)) return
            used -= index.size(path) ?: 0L
            index.removeFile(path)
            trackedNow.remove(path)
            // A damaged copy is replaced below, it does not count as removed
            if (!damaged) removed++
            removedPaths += path
            try {
                playerRepository.removeSong(node.uri)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                playlistStale.set(true)
            }
        }

        // Removes the oldest evictable files until incoming bytes fit in the quota. false = they do not fit
        suspend fun makeRoom(incoming: Long): Boolean {
            val plan = SyncRules.evictions(evictable, used, incoming, quota)
            for (path in plan.paths) {
                evictable.removeAll { it.first == path }
                removeLocal(path)
            }
            return quota == null || used + incoming <= quota
        }

        // The Wi-Fi radio and the CPU stay awake while files move (the screen is usually off)
        val locks = TransferLocks(context, "music_sync")
        locks.acquire()
        // A cancelled run closes the connections at once, also while the run's thread is blocked in the listing or a probe
        // (Job.invokeOnCompletion would fire only when the run has already ended). Closed in the finally below
        val completionHandle = transferCancel.followCoroutine()
        try {
            // 1. Synced files the server no longer lists (deleted or renamed there), unless held back by the guard
            if (absentDecision.remove) absent.forEach { removeLocal(it) }

            // 2. A lowered limit takes effect: old synced files leave until the synced music fits again
            makeRoom(0L)

            // 3. Synced files that never reached the playlist: the process was killed between a copy and its insert.
            // A few are added one by one; many (for example a playlist never scanned) make the folder rescan below
            val notInPlaylist = try {
                val uris = playerRepository.songUris()
                trackedNow.filter { path -> fileNodes[path]?.let { it.uri.toString() !in uris } == true }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Playlist check failed", e)
                emptyList()
            }
            if (notInPlaylist.size > MAX_PLAYLIST_REPAIRS) {
                playlistStale.set(true)
            } else {
                for (path in notInPlaylist) {
                    val node = fileNodes.getValue(path)
                    try {
                        playerRepository.addSong(context, node.uri, node.name, node.size)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        playlistStale.set(true)
                    }
                }
            }

            // Synced copies that lost their end to a power cut go, so that step 4 copies them again. The length is asked from
            // the file itself: a listing may leave it out
            for (file in window.files) {
                val target = index.resolve(file.name, aliases[file.name])
                if (!SyncRules.isDamagedCopy(target.path in tracked, target.size ?: continue, file.size)) continue
                val real = fileNodes[target.path]?.let { fileLength(context, it.uri) } ?: continue
                if (!SyncRules.isDamagedCopy(true, real, file.size)) continue
                Log.w(TAG, "Synced copy is cut short, copied again: ${file.name}")
                removeLocal(target.path, damaged = true)
            }

            // 4. Only files that are not on the device yet are copied. Files copied so far are kept, even if stopped.
            // Resolved again after the removals: a file renamed only in case on the server is a twin of its old copy
            // until that copy is gone
            val inWindow = window.files.associate { it.name to index.resolve(it.name, aliases[it.name]) }
            for (file in window.files) {
                val target = inWindow.getValue(file.name)
                when {
                    target.size != null ->
                        if (target.size == file.size || file.size <= 0) alreadyThere++ else conflicts++
                    // Another spelling of this name is on the device: copying would make "x (1).mp3" on every sync
                    target.twin != null -> conflicts++
                }
            }
            val missing = SyncRules.copyOrder(
                window.files.filter { inWindow.getValue(it.name).let { t -> t.size == null && t.twin == null } },
                interrupted,
            )
            _state.update { it.copy(total = missing.size) }
            val totalBytes = missing.sumOf { it.size.coerceAtLeast(0L) }
            // A big file is put together in sync-tmp and then copied: on the same volume it needs its size twice
            val tmpSharesVolume = SyncRules.tmpSharesVolume(
                runCatching { DocumentsContract.getTreeDocumentId(folder).substringBefore(':') }.getOrDefault("")
            )
            tracker.plan(missing.size, totalBytes, missing.all { it.size > 0 })
            TransferLog.log("music", "plan files=${missing.size} bytes=$totalBytes window=${window.files.size} alreadyThere=$alreadyThere")
            // Partial copies of big files stay for the next run only while the file is still wanted
            pruneTmp(tmpDir, missing.filter { it.size > SyncClient.LARGE_FILE_BYTES }.mapTo(HashSet()) { SyncClient.partKey(it) })
            if (missing.isNotEmpty()) {
                // A big run (over 200 MB) first measures the link (the add-on's /api/probe), unless the network is metered or
                // navigation runs; the result is reused for a few hours. An older add-on without it just starts with the
                // default number of streams, and the controller finds the best one while copying
                val probe = if (SyncRules.shouldProbe(totalBytes, isMetered(context), signals.current().restricted)) {
                    tracker.setPhase(TransferPhase.PROBING)
                    runCatching { client.probe(transferCancel) }.getOrNull()?.takeIf { it.supported && it.cNet > 0 }
                } else {
                    null
                }
                tracker.setPhase(TransferPhase.COPYING)
                val kMax = minOf(client.config.kMax, client.serverMaxStreams ?: LEGACY_FILE_STREAMS).coerceAtLeast(1)
                val session = TransferSession("music", client.config, signals, tracker, kMax, startRamp = probe == null)
                probe?.let { session.controller.ceiling = it.cNet }
                session.limitStreams(kMax)
                session.start(minOf(probe?.k0 ?: client.config.startStreams, kMax))
                val onBytes: (Long) -> Unit = { n ->
                    session.noteBytes(n)
                    tracker.addBytes(n)
                }
                val pool = FileQueueDownloader<CopyJob, CopyOutcome>(session, transferCancel, workers = kMax) { job ->
                    copyFile(context, client, job, folder, dirIds, transferCancel, tmpDir, onBytes, session)
                }
                pool.start()

                var next = 0
                var inFlight = 0
                var inFlightBytes = 0L
                val inFlightPaths = HashSet<String>()
                val inFlightNames = LinkedHashMap<String, String>()
                var admitting = true
                var largeInFlight = false
                var finishedFiles = 0
                // Free space is read at the start and again after every 500 MB admitted or 30 s; what the running
                // copies will take is reserved against it
                var freeSnap = space.free
                var admittedSinceSnap = 0L
                var snapAt = 0L
                var networkErrors = 0

                // The bookkeeping of one finished copy (also for copies that finished while the run was ending)
                suspend fun recorded(job: CopyJob, outcome: CopyOutcome): Boolean {
                    val file = job.file
                    outcome.setMismatch?.let { hashMismatches[file.name] = it }
                    if (outcome.clearMismatch) hashMismatches.remove(file.name)
                    val copy = outcome.copied ?: return false
                    downloaded++
                    interrupted.remove(file.name)
                    index.addFile(copy.path, copy.bytes)
                    trackedNow += copy.path
                    used += copy.bytes
                    if (copy.path != job.path) {
                        // The provider chose another name: remembered, or the file would be copied again every sync
                        aliases[file.name] = copy.path
                        persistTracking()
                    }
                    // The playlist follows the sync song by song (in the background), so playback, ids and the blacklist
                    // stay as they are
                    playlistAdds.trySend(PlaylistAdd(copy.uri, copy.path.substringAfterLast('/'), file.size))
                    return true
                }

                suspend fun admit() {
                    while (admitting && next < missing.size && inFlight < maxOf(1, pool.allowed) && !largeInFlight) {
                        currentCoroutineContext().ensureActive()
                        if (stopRequested) {
                            stopped = true
                            admitting = false
                            break
                        }
                        val file = missing[next]
                        val large = file.size > SyncClient.LARGE_FILE_BYTES
                        // A big file runs alone: it has streams of its own
                        if (large && inFlight > 0) break
                        next++
                        _state.update { it.copy(done = (finishedFiles + 1).coerceAtMost(missing.size), total = missing.size) }
                        // Resolved again: an earlier copy of this run may have taken the name (twins in the list)
                        val target = index.resolve(file.name, aliases[file.name])
                        if (target.size != null || target.twin != null || target.path in inFlightPaths) {
                            conflicts++
                            finishedFiles++
                            tracker.fileFinished()
                            continue
                        }
                        val size = file.size.coerceAtLeast(0L)
                        // What the music volume must have free: a big file also holds its partial file there (see
                        // SyncRules.reserveBytes), less what an earlier run already downloaded
                        val need = SyncRules.reserveBytes(
                            size, large, tmpSharesVolume, if (large) SyncClient.resumedBytes(file, tmpDir) else 0L,
                        )
                        if (!makeRoom(size + inFlightBytes)) {
                            quotaFull = true
                            admitting = false
                            break
                        }
                        val now = System.currentTimeMillis()
                        if (now - snapAt > SPACE_REFRESH_MS || admittedSinceSnap > SPACE_REFRESH_BYTES) {
                            val free = readSpace(context, folder)?.free
                            if (free == null) {
                                noSpace = true
                                admitting = false
                                break
                            }
                            freeSnap = free
                            admittedSinceSnap = inFlightBytes
                            snapAt = now
                        }
                        if (!SyncRules.hasRoom(freeSnap - admittedSinceSnap, need, MIN_FREE_BYTES)) {
                            noSpace = true
                            admitting = false
                            break
                        }
                        admittedSinceSnap += need
                        // Tracked before the copy starts (a batch at a time), so a copy finished just before the process is
                        // killed is still a synced file next time and counts against the limit
                        if (target.path !in persistedTracked) {
                            missing.drop(next - 1).take(TRACK_AHEAD)
                                .forEach { trackedNow += index.resolve(it.name, aliases[it.name]).path }
                            persistTracking()
                        }
                        inFlight++
                        inFlightBytes += size
                        inFlightPaths += target.path
                        inFlightNames[target.path] = file.name
                        tracker.setCurrentFiles(inFlightNames.values.toList())
                        if (large) largeInFlight = true
                        pool.submit(CopyJob(file, target.path, hashMismatches[file.name]))
                    }
                }

                try {
                    while (true) {
                        admit()
                        if (inFlight == 0) break
                        // Polled, not awaited with a timeout: a cancelled receive can lose the element it just got
                        val completed = pool.results.tryReceive().getOrNull()
                        // The wake lock lasts 10 minutes: renewed here (cheap, throttled), not only when a file ends, or one
                        // file that takes longer would run without it
                        locks.refresh()
                        if (completed == null) {
                            delay(RESULT_POLL_MS)
                            continue
                        }
                        val job = completed.job
                        inFlight--
                        inFlightBytes -= job.file.size.coerceAtLeast(0L)
                        inFlightPaths -= job.path
                        inFlightNames.remove(job.path)
                        if (job.large) largeInFlight = false
                        finishedFiles++
                        tracker.fileFinished()
                        tracker.setCurrentFiles(inFlightNames.values.toList())
                        val outcome = try {
                            completed.result.getOrThrow()
                        } catch (e: CancellationException) {
                            if (stopRequested && currentCoroutineContext().isActive) {
                                stopped = true
                                admitting = false
                                continue
                            }
                            // Stopped by the system (time limit): this file goes last next time, so it can not block the rest
                            interrupted[job.file.name] = (interrupted[job.file.name] ?: 0) + 1
                            throw e
                        } catch (_: SecurityException) {
                            throw SyncException(SyncFailure.NO_FOLDER_ACCESS, retryable = false)
                        } catch (e: SyncException) {
                            if (e.reason == SyncFailure.WRONG_TOKEN) throw e
                            if (stopRequested) {
                                stopped = true
                                admitting = false
                                continue
                            }
                            if (e.retryable) {
                                // 5xx: the server has a problem; keep what was copied and try the rest later
                                interruptedBy = SyncFailure.SERVER_ERROR
                                admitting = false
                                continue
                            }
                            // 404 and the like concern this file only (deleted or renamed on the server meanwhile)
                            failed++
                            continue
                        } catch (e: StorageException) {
                            // The music folder can not be used any more (card taken out, folder moved, write error). The
                            // network is fine, so this is not counted as a lost connection: the run ends, and what was
                            // copied so far stays tracked
                            Log.w(TAG, "Music folder storage failed", e)
                            storageFailed = true
                            throw storageUnavailable(e)
                        } catch (_: IOException) {
                            // Only the network gets here: errors of the storage are StorageException. After Stop the
                            // closed connections of the files in flight end here too: they are the stop, not failures
                            if (stopRequested) {
                                stopped = true
                                admitting = false
                                continue
                            }
                            failed++
                            // A few in a row: the connection is gone, so do not try every remaining file
                            if (++networkErrors >= MAX_NETWORK_ERRORS) {
                                interruptedBy = SyncFailure.UNREACHABLE
                                admitting = false
                            }
                            continue
                        } catch (e: RuntimeException) {
                            // A provider error for this file, for example IllegalStateException when the storage is full
                            Log.w(TAG, "Copy failed: ${job.file.name}", e)
                            if (stopRequested) {
                                stopped = true
                                admitting = false
                                continue
                            }
                            failed++
                            continue
                        }
                        networkErrors = 0
                        if (!recorded(job, outcome)) failed++
                    }
                } finally {
                    withContext(NonCancellable) {
                        val finalStreams = session.controller.streams
                        pool.close()
                        session.close()
                        // Copies that finished while the run was ending are on the disk: they are tracked and listed too
                        for (late in pool.results) {
                            val done = late.result.getOrNull() ?: continue
                            recorded(late.job, done)
                        }
                        TransferLog.log(
                            "music",
                            "copy stage files=$downloaded failed=$failed streams_end=$finalStreams kMax=$kMax " +
                                "probe=${probe?.let { "k0=${it.k0} ceiling=${"%.1f".format(it.cNet / 1048576.0)}MB/s" } ?: "none"} " +
                                "server_max_streams=${client.serverMaxStreams ?: "none"}",
                        )
                    }
                }
            }
        } finally {
            completionHandle.close()
            activeCancel = null
            locks.close()
            // The tags of the copied files are read and inserted before the run ends, also after a stop
            withContext(NonCancellable) {
                tracker.setPhase(TransferPhase.FINISHING)
                playlistAdds.close()
                playlistJob.join()
                playlistScope.cancel()
            }
            // Runs on every exit, including a stop: tracking must match the files on disk. The listing this run started
            // from completed without an error (a failed one ends the run before anything is stored), so a stored path
            // that is not in it is really gone. After a storage failure the stored paths stay (trackedAfterRun)
            val kept = SyncRules.trackedAfterRun(trackedNow, tracked, listingTrusted = !storageFailed) {
                index.size(it) != null
            }
            trackedNow.retainAll(kept)
            if (!storageFailed) removeEmptiedFolders(context, folder, removedPaths, dirIds)
            aliases.values.retainAll { it in trackedNow }
            persistTracking()
            TransferLog.log(
                "music",
                "run files=$downloaded failed=$failed removed=$removed conflicts=$conflicts ms=${System.currentTimeMillis() - syncStarted} " +
                    "bytes=${tracker.bytesDone} stopped=$stopped",
            )
        }

        // Only if adding or removing a song failed, or many synced files were missing from the playlist, and never
        // after a stop, does the whole folder get rescanned. A stopped run leaves it to the next sync's check (step 3)
        if (playlistStale.get() && !stopped) {
            try {
                playerRepository.updatePlaylist(context, folder) { }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Rescan after sync failed", e)
            }
        }
        return SyncResult(
            downloaded = downloaded,
            removed = removed,
            alreadyThere = alreadyThere,
            conflicts = conflicts,
            failed = failed,
            noSpace = noSpace,
            removalsHeld = if (absentDecision.remove) 0 else absent.size,
            tooLarge = window.tooLarge.size,
            quotaFull = quotaFull,
            stopped = stopped,
            interruptedBy = interruptedBy,
            folderChanged = folderChanged,
        )
    }

    private class Space(val total: Long, val free: Long)

    // Capacity and free bytes of the storage the music folder is on, or null when they can not be read. Asks the
    // document provider first (its root of this tree), then the volume itself. Never guesses a value
    private fun readSpace(context: Context, folder: Uri): Space? {
        val volume = runCatching { DocumentsContract.getTreeDocumentId(folder).substringBefore(':') }.getOrDefault("")
        return spaceFromProvider(context, folder, volume) ?: spaceFromVolume(context, volume)
    }

    private fun spaceFromProvider(context: Context, folder: Uri, volume: String): Space? =
        runCatching {
            val authority = folder.authority ?: return null
            val projection = arrayOf(
                DocumentsContract.Root.COLUMN_ROOT_ID,
                DocumentsContract.Root.COLUMN_DOCUMENT_ID,
                DocumentsContract.Root.COLUMN_CAPACITY_BYTES,
                DocumentsContract.Root.COLUMN_AVAILABLE_BYTES,
            )
            val treeId = DocumentsContract.getTreeDocumentId(folder)
            context.contentResolver.query(DocumentsContract.buildRootsUri(authority), projection, null, null, null)
                ?.use { c ->
                    while (c.moveToNext()) {
                        val rootId = c.getString(0)
                        val docId = c.getString(1)
                        val ours = (volume.isNotEmpty() && rootId == volume) || docId == treeId ||
                            (volume.isNotEmpty() && docId?.substringBefore(':') == volume)
                        if (!ours) continue
                        val total = if (c.isNull(2)) null else c.getLong(2)
                        val free = if (c.isNull(3)) null else c.getLong(3)
                        SyncRules.usableSpace(total, free)?.let { return Space(it.first, it.second) }
                    }
                }
            null
        }.getOrNull()

    private fun spaceFromVolume(context: Context, volume: String): Space? =
        runCatching {
            val dir = when {
                volume.isEmpty() -> null
                volume == "primary" -> android.os.Environment.getExternalStorageDirectory()
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                    context.getSystemService(StorageManager::class.java).storageVolumes
                        .firstOrNull { it.uuid.equals(volume, ignoreCase = true) }?.directory
                else -> java.io.File("/storage/$volume")
            }
            dir?.let {
                val stat = StatFs(it.path)
                SyncRules.usableSpace(stat.totalBytes, stat.availableBytes)?.let { s -> Space(s.first, s.second) }
            }
        }.getOrNull()

    // A metered network (mobile data, a hotspot) is no place for a bandwidth probe. Unknown counts as metered
    private fun isMetered(context: Context): Boolean =
        runCatching { context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered }.getOrNull() ?: true

    // Keeps a reserve free for the system and the other apps. Free space that can not be read now counts as no room
    private fun hasRoomFor(context: Context, folder: Uri, bytes: Long): Boolean {
        val free = readSpace(context, folder)?.free ?: return false
        return SyncRules.hasRoom(free, bytes, MIN_FREE_BYTES)
    }

    // Removes the folders the removal of synced files may have emptied, but only those that hold nothing on the storage
    // right now (hidden files and the user's own folders count). A folder this run did not touch is never listed
    private fun removeEmptiedFolders(
        context: Context,
        folder: Uri,
        removedPaths: List<String>,
        dirIds: MutableMap<String, Pair<String, String>>,
    ) {
        for (dir in SyncRules.foldersToTry(removedPaths)) {
            val docId = dirIds[dir]?.first ?: continue
            // A folder that can not be listed is left alone
            val empty = runCatching { children(context, folder, docId, "$dir/").isEmpty() }.getOrDefault(false)
            if (empty && deleteQuietly(context, DocumentsContract.buildDocumentUriUsingTree(folder, docId))) {
                dirIds.remove(dir)
            }
        }
    }

    private fun deleteQuietly(context: Context, uri: Uri): Boolean =
        runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }.getOrDefault(false)

    // The real length of a document, null when it can not be told
    private fun fileLength(context: Context, uri: Uri): Long? =
        runCatching { context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } }.getOrNull()?.takeIf { it >= 0 }

    // Forces a written document to the disk. A provider that gives no such descriptor is left alone; a failed sync means
    // the bytes are not safe, which is a storage failure
    private fun syncToDisk(context: Context, uri: Uri) {
        val descriptor = runCatching { context.contentResolver.openFileDescriptor(uri, "rw") }.getOrNull() ?: return
        storageCall { descriptor.use { it.fileDescriptor.sync() } }
    }

    // The name the provider shows for a document, null if it can not be read
    private fun displayName(context: Context, uri: Uri): String? =
        runCatching {
            context.contentResolver.query(
                uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null
            )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        }.getOrNull()

    // A finished copy: its document and the local path it really got
    private data class Copied(val uri: Uri, val path: String, val bytes: Long)

    // One file for a worker: the listed file, the path it goes to, and the last hash mismatch of this file (read here,
    // changed only by the run's single consumer)
    private class CopyJob(val file: RemoteFile, val path: String, val previous: HashMismatch?) {
        val large = file.size > SyncClient.LARGE_FILE_BYTES
    }

    // What a worker found out: the copy (null = incomplete or damaged) and what the consumer must note about the hash
    private class CopyOutcome(
        val copied: Copied?,
        val setMismatch: HashMismatch? = null,
        val clearMismatch: Boolean = false,
    )

    // One song for the playlist worker
    private class PlaylistAdd(val uri: Uri, val name: String, val size: Long)

    // Removes the partial copies of big files that are not wanted any more (or are a week old)
    private fun pruneTmp(tmpDir: File, keepKeys: Set<String>) {
        val files = tmpDir.listFiles() ?: return
        val old = System.currentTimeMillis() - TMP_MAX_AGE_MS
        for (f in files) {
            val key = f.name.substringBefore('.')
            if (key !in keepKeys || f.lastModified() < old) runCatching { f.delete() }
        }
    }

    // Copies one file to the job's path below the music folder, creating the folders it needs. Runs on a worker thread
    // (several at once); it changes no state of the run. The outcome's copy is null if the copy was incomplete or
    // damaged. Written under a temporary name first and renamed when complete, so a broken copy is never a song.
    // Throws StorageException when the storage of the music folder fails; an IOException is the network's
    private fun copyFile(
        context: Context,
        client: SyncClient,
        job: CopyJob,
        folder: Uri,
        dirIds: MutableMap<String, Pair<String, String>>,
        cancel: TransferCancel,
        tmpDir: File,
        onBytes: (Long) -> Unit,
        session: TransferSession,
    ): CopyOutcome {
        val file = job.file
        val resolver = context.contentResolver
        val baseName = job.path.substringAfterLast('/')
        val t0 = System.nanoTime()
        val (dirDocId, realDir) = ensureDirectory(context, folder, job.path.substringBeforeLast('/', ""), dirIds)
        val dirMs = (System.nanoTime() - t0) / 1_000_000
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(folder, dirDocId)
        var tempUri: Uri? = null
        var createMs = 0L
        var openMs = 0L
        var finished = false
        // Opens the temporary file. Not the audio type: the provider would append ".mp3" and an orphaned temp would look
        // like a song
        fun openTemp(): OutputStream {
            val c0 = System.nanoTime()
            val created = storageCall {
                DocumentsContract.createDocument(resolver, parentUri, SyncRules.TEMP_MIME, baseName + SyncRules.PART_SUFFIX)
            } ?: throw IllegalStateException("The provider could not create the temporary file")
            tempUri = created
            createMs = (System.nanoTime() - c0) / 1_000_000
            val o0 = System.nanoTime()
            val out = storageCall { resolver.openOutputStream(created, "wt") }
                ?: throw IllegalStateException("The provider could not open the temporary file")
            openMs = (System.nanoTime() - o0) / 1_000_000
            // The download reads the add-on and writes the file in one loop: the wrapper keeps a failing file apart
            // from a failing network
            return StorageOutputStream(out)
        }
        try {
            val n0 = System.nanoTime()
            val got = if (job.large) {
                client.downloadLarge(
                    file, ::openTemp, tmpDir, cancel, onBytes, maxStreams = session.controller.kMax, onBusy = session::note503,
                )
            } else {
                openTemp().use { stream -> client.download(file, stream, cancel, onBytes, onBusy = session::note503) }
            }
            val netMs = (System.nanoTime() - n0) / 1_000_000
            var clearMismatch = false
            when (SyncRules.checkCopy(file, got.bytes, got.sha256, job.previous)) {
                SyncRules.CopyCheck.OK -> clearMismatch = true
                SyncRules.CopyCheck.STALE_HASH -> {
                    Log.w(TAG, "Kept ${file.name}: same bytes twice, the server's SHA-256 is out of date")
                    clearMismatch = true
                }
                SyncRules.CopyCheck.HASH_MISMATCH ->
                    // Remembered: if the next download gives the same bytes again, the server's hash is wrong
                    return CopyOutcome(null, setMismatch = HashMismatch(SyncRules.expectedSha256(file).orEmpty(), got.sha256.orEmpty()))
                SyncRules.CopyCheck.INCOMPLETE -> return CopyOutcome(null)
            }
            // On the disk before it gets its name: a power cut must not leave a song without its end
            tempUri?.let { syncToDisk(context, it) }
            // The provider answers with the renamed document, so the folder is not listed again to find it
            val r0 = System.nanoTime()
            val temp = tempUri ?: return CopyOutcome(null)
            val finalUri = storageCall { DocumentsContract.renameDocument(resolver, temp, baseName) }
                ?: return CopyOutcome(null)
            finished = true
            val renameMs = (System.nanoTime() - r0) / 1_000_000
            // Normally the name asked for; recorded as it really is in case the provider changed it
            val q0 = System.nanoTime()
            val realName = displayName(context, finalUri) ?: baseName
            // Built like the folder listing and the player's scan build it, so the playlist row has the same uri a
            // rescan or the next sync's playlist check (step 3) finds
            val uri = runCatching {
                DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getDocumentId(finalUri))
            }.getOrDefault(finalUri)
            val nameMs = (System.nanoTime() - q0) / 1_000_000
            TransferLog.log(
                "music",
                "copied ${file.name} size=${got.bytes} dir_ms=$dirMs create_ms=$createMs open_ms=$openMs net_ms=$netMs " +
                    "rename_ms=$renameMs name_ms=$nameMs total_ms=${(System.nanoTime() - t0) / 1_000_000} streams=${session.streams}",
            )
            return CopyOutcome(Copied(uri, join(realDir, realName), got.bytes), clearMismatch = clearMismatch)
        } finally {
            if (!finished) tempUri?.let { deleteQuietly(context, it) }
        }
    }

    // Document id and real path of the folder with the given local path below the music folder, created if missing.
    // dirIds holds every folder seen or created by this sync, so each one is looked up once and never listed again.
    // A folder the provider created under another name is kept under the asked path too, so its other files follow it
    private fun ensureDirectory(
        context: Context,
        folder: Uri,
        dirPath: String,
        dirIds: MutableMap<String, Pair<String, String>>,
    ): Pair<String, String> {
        if (dirPath.isEmpty()) return DocumentsContract.getTreeDocumentId(folder) to ""
        dirIds[dirPath]?.let { return it }
        // Parallel copies of one album must not create its folder twice
        synchronized(dirLock) {
            dirIds[dirPath]?.let { return it }
            val (parentDocId, parentReal) = ensureDirectory(context, folder, dirPath.substringBeforeLast('/', ""), dirIds)
            val name = dirPath.substringAfterLast('/')
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(folder, parentDocId)
            val created = storageCall {
                DocumentsContract.createDocument(
                    context.contentResolver, parentUri, DocumentsContract.Document.MIME_TYPE_DIR, name
                )
            } ?: error("cannot create folder $dirPath")
            val entry = DocumentsContract.getDocumentId(created) to join(parentReal, displayName(context, created) ?: name)
            dirIds[dirPath] = entry
            dirIds[entry.second] = entry
            return entry
        }
    }

    private val dirLock = Any()

    private fun join(dir: String, name: String) = if (dir.isEmpty()) name else "$dir/$name"

    private data class Node(
        val relPath: String,
        val name: String,
        val docId: String,
        val size: Long,
        val isDir: Boolean,
        val uri: Uri,
    )

    // Direct children of one folder. prefix is the path of that folder ("" for the music folder itself, else "Album/").
    // Throws StorageException when the provider can not list it: that is not an empty folder (FolderListing)
    private fun children(context: Context, folder: Uri, parentDocId: String, prefix: String): List<Node> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(folder, parentDocId)
        val cursor = context.contentResolver.query(childrenUri, FolderListing.PROJECTION, null, null, null)
        return FolderListing.read(cursor) { docId, name, size, isDir ->
            Node(
                relPath = prefix + name,
                name = name,
                docId = docId,
                size = size,
                isDir = isDir,
                uri = DocumentsContract.buildDocumentUriUsingTree(folder, docId),
            )
        }
    }

    // Folder access of this run. A folder the provider can not list is a storage problem that may pass (card back,
    // folder picked again); a grant that is gone is not
    private inline fun <T> folderAccess(block: () -> T): T =
        try {
            block()
        } catch (_: SecurityException) {
            throw SyncException(SyncFailure.NO_FOLDER_ACCESS, retryable = false)
        } catch (e: StorageException) {
            throw storageUnavailable(e)
        }

    // Every file and folder below the music folder, with its path. Hidden names are skipped
    private fun listTree(context: Context, folder: Uri): List<Node> {
        val result = mutableListOf<Node>()
        val pending = mutableListOf(DocumentsContract.getTreeDocumentId(folder) to "")
        while (pending.isNotEmpty()) {
            val (docId, prefix) = pending.removeAt(0)
            for (node in children(context, folder, docId, prefix)) {
                if (node.name.startsWith(".")) continue
                result.add(node)
                if (node.isDir) pending.add(node.docId to "${node.relPath}/")
            }
        }
        return result
    }

    companion object {
        private const val TAG = "ContentSync"
        // Returned by an automatic run that did not start; nothing happened
        private val NOT_RUN = SyncResult(0, 0, 0, 0, 0, noSpace = false)
        // Free space the sync never uses up
        private const val MIN_FREE_BYTES = 300L * 1024 * 1024
        // Files tracked ahead of their copy with one preferences write
        private const val TRACK_AHEAD = 20
        // Failed downloads in a row after which the server counts as unreachable
        private const val MAX_NETWORK_ERRORS = 3
        // Synced files missing from the playlist that are added one by one; more make the folder rescan instead
        private const val MAX_PLAYLIST_REPAIRS = 20
        // Copied files whose tags are read and inserted together
        private const val PLAYLIST_BATCH = 20
        // Free space of the music folder is read again after this much admitted or this long
        private const val SPACE_REFRESH_BYTES = 500L * 1024 * 1024
        private const val SPACE_REFRESH_MS = 30_000L
        // File streams assumed for an older add-on that sends no X-Max-Streams
        private const val LEGACY_FILE_STREAMS = 3
        private const val TMP_DIR_NAME = "sync-tmp"
        // How often the copy stage looks for finished files and for a change in the allowed streams
        private const val RESULT_POLL_MS = 40L
        private const val TMP_MAX_AGE_MS = 7L * 24 * 3600 * 1000
    }
}
