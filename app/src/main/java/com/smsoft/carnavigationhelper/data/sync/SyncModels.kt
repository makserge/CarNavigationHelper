package com.smsoft.carnavigationhelper.data.sync

import androidx.annotation.StringRes
import com.smsoft.carnavigationhelper.R
import kotlinx.serialization.Serializable

// One file as listed by the add-on's sync API (GET /api/v1/files)
@Serializable
data class RemoteFile(
    val name: String,
    val size: Long,
    val mtime: Long = 0,
    val sha256: String? = null,
)

// Why a sync failed, with the text shown in the settings screen
enum class SyncFailure(@StringRes val messageRes: Int) {
    NOT_CONFIGURED(R.string.sync_not_configured),
    BAD_ADDRESS(R.string.sync_bad_address),
    WRONG_TOKEN(R.string.sync_wrong_token),
    NO_FOLDER_ACCESS(R.string.sync_no_folder_access),
    SERVER_ERROR(R.string.sync_server_error),
    BAD_ANSWER(R.string.sync_bad_answer),
    UNREACHABLE(R.string.sync_unreachable),
    UNEXPECTED(R.string.sync_unexpected),
    // Automatic sync with a chosen Wi-Fi, but Android hid the network name: the sync did not run
    WIFI_UNKNOWN(R.string.sync_wifi_unknown),
    // Android 17+: the user has not allowed the local network, so every connection to the add-on would only time out
    LOCAL_NETWORK_DENIED(R.string.sync_local_network_denied),
    // The music folder can not be listed or written (SD card taken out, folder moved): the sync's records are kept
    STORAGE_UNAVAILABLE(R.string.sync_storage_unavailable),
    // Automatic sync with a chosen Wi-Fi, but the phone is on another network: the sync did not run
    WIFI_MISMATCH(R.string.sync_wifi_mismatch),
    // Capacity or free space of the music folder's storage could not be read: the limits could not be applied
    SPACE_UNKNOWN(R.string.sync_space_unknown),
}

// retryable = worth trying again later (server down, server error, music folder not available); otherwise the setup
// must be fixed
class SyncException(
    val reason: SyncFailure,
    val retryable: Boolean,
    cause: Throwable? = null,
) : Exception(reason.name, cause)

data class SyncResult(
    val downloaded: Int,
    val removed: Int,
    val alreadyThere: Int,
    val conflicts: Int,
    val failed: Int,
    // Stopped early: the device storage would fall below the reserve
    val noSpace: Boolean,
    // Synced files the server no longer lists, kept until the next sync reports the same ones (mass-removal guard)
    val removalsHeld: Int = 0,
    // Listed files larger than the whole limit for synced music: never synced
    val tooLarge: Int = 0,
    // Stopped early: the next file did not fit in the limit, even after removing old synced files
    val quotaFull: Boolean = false,
    // Stopped with the Stop button
    val stopped: Boolean = false,
    // Stopped early by a server error or a lost connection (UNREACHABLE, SERVER_ERROR): the rest follows at the next try
    val interruptedBy: SyncFailure? = null,
    // This run found another music folder than the records belong to and dropped the records
    val folderChanged: Boolean = false,
)

// How the last sync ended
sealed interface SyncOutcome {
    data class Finished(val result: SyncResult) : SyncOutcome
    data class Failed(val reason: SyncFailure) : SyncOutcome
    // Stopped by the system (for example WorkManager's time limit)
    data object Cancelled : SyncOutcome
}

// The running or last sync, kept by the singleton ContentSyncRepository so it outlives the settings screen
data class SyncState(
    val running: Boolean = false,
    // The running or last sync was the automatic one
    val automatic: Boolean = false,
    // Files copied so far and files to copy; total == 0 while the lists are read
    val done: Int = 0,
    val total: Int = 0,
    val outcome: SyncOutcome? = null,
    // The last automatic run did not start because the phone is on another Wi-Fi than the chosen one. outcome keeps
    // the last finished sync; cleared by the next run that is not skipped
    val wifiSkipped: Boolean = false,
    // Bytes, speed, ETA, streams and current files of the copy (null before the first run); done/total above stay
    // for callers that only count files
    val progress: com.smsoft.carnavigationhelper.data.transfer.TransferProgress? = null,
)

// A download whose bytes did not have the SHA-256 the list sent: the listed hash and the one the bytes had
@Serializable
data class HashMismatch(val listed: String, val got: String)

// What the sync remembers between runs, besides the set of files it added. Stored as one JSON value.
// New fields need defaults, so a value written by an older version still reads
@Serializable
data class SyncBookkeeping(
    // SyncRules.removalKey of the removals held back by the last sync ("" = none)
    val pendingRemovals: String = "",
    // Remote name of the file whose copy the system cut off in the last run ("" = none)
    val interrupted: String = "",
    // Remote name -> local path, only for copies that came back under another name than the sync asked for
    val localNames: Map<String, String> = emptyMap(),
    // How many synced files the held removal (pendingRemovals) would remove, so the warning is shown even after the
    // process that ran the holding sync is gone
    val pendingRemovalCount: Int = 0,
    // Remote name -> last hash mismatch, so a hash the server has out of date does not fail the file every sync
    val hashMismatches: Map<String, HashMismatch> = emptyMap(),
    // When the removal in pendingRemovals was first held (epoch ms, 0 = unknown): an automatic run confirms it only
    // after SyncRules.HOLD_MIN_AGE_MS
    val pendingSince: Long = 0,
    // When the user last pressed Stop (epoch ms, 0 = never): automatic runs wait SyncRules.AUTO_PAUSE_AFTER_STOP_MS
    val stoppedAt: Long = 0,
    // Tree URI of the music folder that the tracked files, localNames and pendingRemovals belong to ("" = not stored yet)
    val folderUri: String = "",
    // Remote name -> how many runs the system cut its copy off. interrupted above is only read, for values written by
    // the previous version (it counts as one)
    val interruptedCounts: Map<String, Int> = emptyMap(),
)
