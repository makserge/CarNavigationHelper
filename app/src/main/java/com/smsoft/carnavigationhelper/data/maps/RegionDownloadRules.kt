package com.smsoft.carnavigationhelper.data.maps

// Pure logic of the background region downloads (no Android): what the screen shows, which network a download needs,
// which errors are worth another try.

// State of one region's download as the screen shows it
sealed interface RegionDlState {
    data object Idle : RegionDlState

    // Queued or waiting for the network (also between two retries). needsUnmetered: only Wi-Fi will start it.
    // interrupted: it was running and the connection was lost (the car went to sleep); bytesDone / totalBytes (only
    // set when something is already here) are the pack's bytes on the disk
    data class Waiting(
        val needsUnmetered: Boolean,
        val interrupted: Boolean = false,
        val bytesDone: Long = 0L,
        val totalBytes: Long = 0L,
        // Place in the install queue behind the running region (1 = next); 0 = not in the queue (waits for the network)
        val queuePosition: Int = 0,
    ) : RegionDlState

    // Bytes of the whole pack that are here (installed files included)
    data class Downloading(
        val bytesDone: Long,
        val totalBytes: Long,
        val verifying: Boolean = false,
        // Seconds left at the current speed, null while it is not known
        val etaSeconds: Long? = null,
        // Smoothed transfer rate (bytes per second), 0 when it is not known; goes into the report to the add-on
        val bytesPerSecond: Double = 0.0,
    ) : RegionDlState

    // Files installed before the failure stay installed; the next download continues with the rest
    data class Failed(val error: RegionDownloadError) : RegionDlState

    data object Complete : RegionDlState
}

// ANY: any connected network (manual downloads the user allowed on mobile data). NOT_ROAMING: owner-requested regions
// with the mobile setting on (a validated network that is not roaming, so a metered hotspot is fine)
enum class NetworkRequirement { UNMETERED, ANY, NOT_ROAMING }

// What WorkManager knows about the unique work of a region
enum class WorkPhase { NONE, QUEUED, RUNNING }

enum class RetryDecision { RETRY, FAIL }

object RegionDlRules {
    // After this many attempts a network problem is reported as a failure; the user can start again
    const val MAX_ATTEMPTS = 8

    // Wi-Fi (any unmetered network) only, unless the user allowed mobile data
    fun requirement(mobileDataAllowed: Boolean): NetworkRequirement =
        if (mobileDataAllowed) NetworkRequirement.ANY else NetworkRequirement.UNMETERED

    // Owner-requested installs: Wi-Fi (unmetered), or with "Allow mobile data for owner-requested regions" every
    // network that is not roaming
    fun ownerRequirement(mobileDataAllowed: Boolean): NetworkRequirement =
        if (mobileDataAllowed) NetworkRequirement.NOT_ROAMING else NetworkRequirement.UNMETERED

    // True when a retry can help: lost connections and server trouble. Wrong size or checksum (the bad part file is
    // already deleted), no space, a bad address, a client error or a file that can not be written: no
    fun isRetryable(error: RegionDownloadError): Boolean = when (error) {
        RegionDownloadError.Network -> true
        is RegionDownloadError.Http -> error.code >= 500 || error.code == 408 || error.code == 429
        RegionDownloadError.InvalidServerUrl,
        is RegionDownloadError.NotEnoughSpace,
        RegionDownloadError.SizeMismatch,
        RegionDownloadError.HashMismatch,
        RegionDownloadError.Storage -> false
    }

    // attempt counts from 0 (WorkManager's runAttemptCount)
    fun decide(error: RegionDownloadError, attempt: Int): RetryDecision =
        if (isRetryable(error) && attempt + 1 < MAX_ATTEMPTS) RetryDecision.RETRY else RetryDecision.FAIL

    // The state after one event of the pack downloader
    fun reduce(previous: RegionDlState, event: PackDownloadState): RegionDlState = when (event) {
        is PackDownloadState.Progress -> RegionDlState.Downloading(event.bytesDone, event.totalBytes)
        is PackDownloadState.Verifying -> {
            val before = previous as? RegionDlState.Downloading
            RegionDlState.Downloading(before?.bytesDone ?: 0L, before?.totalBytes ?: 0L, verifying = true)
        }
        PackDownloadState.Done -> RegionDlState.Complete
        is PackDownloadState.Failed -> RegionDlState.Failed(event.error)
    }

    // The job ended without a result (cancelled by the user, the system or a lost network): a download that was
    // running or waiting is idle, a finished result stays
    fun cancelled(previous: RegionDlState): RegionDlState = when (previous) {
        is RegionDlState.Downloading, is RegionDlState.Waiting -> RegionDlState.Idle
        else -> previous
    }

    // What the screen shows: the live state of the holder checked against the work. After a process restart the
    // holder is empty while the work still runs or waits, and a state of a job that is gone must not stay
    // partBytes: the pack's bytes on the disk (finished files and .part files), so a screen opened after a restart
    // shows the real progress and not 0 %
    fun merge(
        held: RegionDlState,
        phase: WorkPhase,
        mobileDataAllowed: Boolean,
        totalBytes: Long,
        partBytes: Long = 0L,
        // 1-based place among the waiting regions of the install queue, 0 = not in it
        queuePosition: Int = 0,
    ): RegionDlState = when {
        // Waiting in the queue behind the running region (it has no work yet, or waits for its turn): no progress shown
        phase != WorkPhase.RUNNING && queuePosition > 0 -> RegionDlState.Waiting(
            needsUnmetered = !mobileDataAllowed,
            interrupted = (held as? RegionDlState.Waiting)?.interrupted == true,
            // (the bytes are for the report to the add-on, the screen shows progress only for the running region)
            bytesDone = partBytes,
            totalBytes = if (partBytes > 0) totalBytes else 0L,
            queuePosition = queuePosition,
        )
        else -> mergeWork(held, phase, mobileDataAllowed, totalBytes, partBytes)
    }

    private fun mergeWork(
        held: RegionDlState,
        phase: WorkPhase,
        mobileDataAllowed: Boolean,
        totalBytes: Long,
        partBytes: Long,
    ): RegionDlState = when (phase) {
        WorkPhase.QUEUED -> {
            val before = held as? RegionDlState.Waiting
            val done = if (partBytes > 0) partBytes else before?.bytesDone ?: 0L
            RegionDlState.Waiting(
                needsUnmetered = !mobileDataAllowed,
                // A queued pack that already has bytes was interrupted: it goes on by itself
                interrupted = before?.interrupted == true || done > 0,
                bytesDone = done,
                totalBytes = if (done > 0) totalBytes else 0L,
            )
        }
        WorkPhase.RUNNING -> when (held) {
            is RegionDlState.Downloading, is RegionDlState.Failed, RegionDlState.Complete -> held
            else -> RegionDlState.Downloading(partBytes, totalBytes)
        }
        WorkPhase.NONE -> cancelled(held)
    }

    fun percent(state: RegionDlState.Downloading): Int =
        if (state.totalBytes <= 0) 0 else (state.bytesDone * 100 / state.totalBytes).toInt().coerceIn(0, 100)

    // A download that is queued, waiting or running (the screen allows one at a time)
    fun isActive(state: RegionDlState): Boolean =
        state is RegionDlState.Downloading || state is RegionDlState.Waiting
}

// Lets an update through at most once per interval (notification and screen updates during a fast transfer)
class UpdateThrottle(private val minIntervalMs: Long) {
    private var last = Long.MIN_VALUE

    fun allow(nowMs: Long, force: Boolean = false): Boolean {
        if (force || last == Long.MIN_VALUE || nowMs - last >= minIntervalMs) {
            last = nowMs
            return true
        }
        return false
    }
}

// What counts as a failed attempt of a pack download. A run that moved the pack forward (more bytes on the disk than at
// its start, or a finished file) is never a failed attempt, and it resets the counters: the car sleeps again and again,
// each wake-up adds a piece, and the pack must not be parked as failed after eight pieces. Only runs without progress
// count; a missing network and a stop by the system are no failure at all.
object RegionAttemptRules {
    // startBytes / endBytes: the bytes of the pack on the disk before and after the run (partial files included)
    fun progressed(startBytes: Long, endBytes: Long, filesFinished: Int): Boolean =
        filesFinished > 0 || endBytes > startBytes

    // The run failed without moving the pack forward, and not only because there was no network at all
    fun countsAsFailure(error: RegionDownloadError, progressed: Boolean, networkUp: Boolean): Boolean =
        !progressed && !(error == RegionDownloadError.Network && !networkUp)

    // A lost connection is an interruption, not an error: the screen says "interrupted" while the work is queued
    fun isInterruption(error: RegionDownloadError): Boolean = error == RegionDownloadError.Network

    // The failure record with its 15 min / 1 h / 6 h backoff is for real server errors; a lost connection never waits
    // out a backoff (the next network or app start continues at once)
    fun recordsOwnerBackoff(error: RegionDownloadError): Boolean = !isInterruption(error)

    // attemptsBefore: failed attempts so far (without this run)
    fun decide(error: RegionDownloadError, attemptsBefore: Int, progressed: Boolean, networkUp: Boolean): RetryDecision = when {
        !RegionDlRules.isRetryable(error) -> RetryDecision.FAIL
        progressed || !countsAsFailure(error, progressed, networkUp) -> RetryDecision.RETRY
        else -> RegionDlRules.decide(error, attemptsBefore)
    }

    // The failed attempts after a run that ended with a retryable error
    fun attemptsAfter(attemptsBefore: Int, error: RegionDownloadError, progressed: Boolean, networkUp: Boolean): Int = when {
        progressed -> 0
        countsAsFailure(error, progressed, networkUp) -> attemptsBefore + 1
        else -> attemptsBefore
    }

    // A transfer that goes on at once with a fresh connection (no WorkManager backoff): the last pass moved bytes, the
    // connection was lost, the network is there, and the pass limit is not reached
    fun continueInProcess(error: RegionDownloadError, progressed: Boolean, networkUp: Boolean, pass: Int): Boolean =
        isInterruption(error) && progressed && networkUp && pass < MAX_PASSES

    const val MAX_PASSES = 200
    const val PASS_DELAY_MS = 2_000L
}

// A clock that ran on while the monotonic clock (it stands still in suspend) did not: the device was suspended, so the
// open connection is dead even if the socket does not know it yet
object SuspendDetector {
    const val JUMP_MS = 4_000L

    fun jumped(prevWallMs: Long, prevMonoMs: Long, nowWallMs: Long, nowMonoMs: Long, thresholdMs: Long = JUMP_MS): Boolean =
        (nowWallMs - prevWallMs) - (nowMonoMs - prevMonoMs) > thresholdMs
}
