package com.smsoft.carnavigationhelper.ui.sync

import androidx.annotation.StringRes
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.maps.RegionDlState
import com.smsoft.carnavigationhelper.data.transfer.TransferPhase
import com.smsoft.carnavigationhelper.data.transfer.TransferProgress
import java.util.Locale
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong

// Pure rules of the sync progress display (no Android types, unit-tested): what the bar shows, how sizes, speed and
// the time left are written, and how often the numbers may change on the screen.

/** What is being transferred: decides the wording ("Copying music" / "Downloading map data"). */
enum class SyncKind { MUSIC, REGIONS }

/** How the bar is drawn. */
enum class SyncBarState { INDETERMINATE, RUNNING, STALLED, DONE, STOPPED, FAILED }

/** The time left in a form a person says. */
sealed interface EtaPhrase {
    /** No estimate yet. */
    data object Calculating : EtaPhrase
    data object UnderMinute : EtaPhrase
    data class Minutes(val minutes: Int) : EtaPhrase
    /** [minutes] is 0..55 in steps of 5. */
    data class Hours(val hours: Int, val minutes: Int) : EtaPhrase
}

/** How the speed relates to the measured link. */
sealed interface LinkUse {
    /** The copy runs at (nearly) what the link gave in the measurement: the network is the limit. */
    data object AtLimit : LinkUse
    /** The copy uses this share of the measured link (1..79 %): something else is the limit (storage, server). */
    data class Share(val percent: Int) : LinkUse
}

/** The small line about streams and the link; null parts are left out. */
data class LinkInfo(val streams: Int, val ceilingBytesPerSecond: Double?, val use: LinkUse?)

/** The file(s) being copied: the first name and how many more run beside it. */
data class CurrentFiles(val first: String, val more: Int)

object SyncProgressRules {
    const val KB = 1024L
    const val MB = 1024L * KB
    const val GB = 1024L * MB

    /** Below this the copy counts as standing still (the engine's speed is an average of the last 15 s). */
    const val STALLED_BELOW_BPS = 1024.0

    /** From this share of the measured link on, the network is named as the limit. */
    const val AT_LIMIT_SHARE = 0.8

    /** The spoken summary changes at most this often while nothing but the numbers moves. */
    const val DESCRIPTION_INTERVAL_MS = 10_000L

    /** Bytes a finished run may be short of its plan and still count as complete (rounding of the counters). */
    const val INCOMPLETE_SLACK_BYTES = 64 * KB

    /** The notification is posted at most this often. */
    const val NOTIFICATION_INTERVAL_MS = 2_000L

    // ---- State ---------------------------------------------------------------------------------------------------

    /** A run is under way (anything but the three end states). */
    fun isActive(p: TransferProgress?): Boolean = p != null && !isEnded(p.phase)

    fun isEnded(phase: TransferPhase): Boolean =
        phase == TransferPhase.DONE || phase == TransferPhase.STOPPED || phase == TransferPhase.FAILED

    /** The run had something to copy (a run that found everything in place has no bar worth showing). */
    fun hadWork(p: TransferProgress): Boolean = p.bytesTotal > 0 || p.filesTotal > 0 || p.bytesDone > 0

    /** A block is shown for [p]: every running state, and an ended run that had something to copy. */
    fun showBlock(p: TransferProgress?): Boolean = p != null && (isActive(p) || hadWork(p))

    /** Bytes are being copied but none arrived lately. */
    fun isStalled(p: TransferProgress): Boolean =
        p.phase == TransferPhase.COPYING && p.bytesPerSecond != null && p.bytesPerSecond < STALLED_BELOW_BPS

    /** 0..1, or null while the total is not known. Never outside the range, whatever the counters say. */
    fun fraction(p: TransferProgress): Float? {
        if (!p.bytesTotalKnown || p.bytesTotal <= 0) return null
        if (p.bytesDone <= 0) return 0f
        if (p.bytesDone >= p.bytesTotal) return 1f
        return (p.bytesDone.toDouble() / p.bytesTotal).toFloat().coerceIn(0f, 1f)
    }

    /** Whole percent, rounded down: 100 only when every byte is here. */
    fun percent(p: TransferProgress): Int? {
        if (fraction(p) == null) return null
        if (p.bytesDone >= p.bytesTotal) return 100
        return floor(p.bytesDone.toDouble() * 100.0 / p.bytesTotal).toInt().coerceIn(0, 99)
    }

    fun bytesLeft(p: TransferProgress): Long? =
        if (p.bytesTotalKnown && p.bytesTotal > 0) (p.bytesTotal - p.bytesDone.coerceAtLeast(0)).coerceAtLeast(0) else null

    /**
     * The run ended as done, but not every planned byte is here (the connection was lost, the storage is full, files
     * failed): it is shown as not finished, with the bar where it stopped, and never as a full "done".
     */
    fun incomplete(p: TransferProgress): Boolean =
        p.phase == TransferPhase.DONE && p.bytesTotalKnown && p.bytesTotal > 0 && p.bytesDone < p.bytesTotal - INCOMPLETE_SLACK_BYTES

    fun barState(p: TransferProgress): SyncBarState = when (p.phase) {
        TransferPhase.DONE -> if (incomplete(p)) SyncBarState.STOPPED else SyncBarState.DONE
        TransferPhase.STOPPED -> SyncBarState.STOPPED
        TransferPhase.FAILED -> SyncBarState.FAILED
        TransferPhase.LISTING, TransferPhase.PROBING -> if (fraction(p) != null && p.bytesDone > 0) SyncBarState.RUNNING else SyncBarState.INDETERMINATE
        // The files are here, only the check runs: nothing to count
        TransferPhase.VERIFYING, TransferPhase.FINISHING -> SyncBarState.INDETERMINATE
        TransferPhase.COPYING -> when {
            fraction(p) == null -> SyncBarState.INDETERMINATE
            isStalled(p) -> SyncBarState.STALLED
            else -> SyncBarState.RUNNING
        }
    }

    /** What the bar is filled to; null = the moving (indeterminate) bar. A finished run is always full. */
    fun barFraction(p: TransferProgress): Float? = when (barState(p)) {
        SyncBarState.INDETERMINATE -> null
        SyncBarState.DONE -> 1f
        else -> fraction(p) ?: 0f
    }

    /** The headline of the block: the phase, or "not finished" for a run that ended short ([incomplete]). */
    @StringRes
    fun phaseText(p: TransferProgress, kind: SyncKind): Int = when {
        incomplete(p) ->
            if (kind == SyncKind.MUSIC) R.string.sync_progress_phase_incomplete_music else R.string.sync_progress_phase_incomplete_regions
        else -> phaseText(p.phase, kind)
    }

    @StringRes
    fun phaseText(phase: TransferPhase, kind: SyncKind): Int = when (phase) {
        TransferPhase.LISTING -> R.string.sync_progress_phase_listing
        TransferPhase.PROBING -> R.string.sync_progress_phase_probing
        TransferPhase.COPYING ->
            if (kind == SyncKind.MUSIC) R.string.sync_progress_phase_copying_music else R.string.sync_progress_phase_copying_regions
        TransferPhase.VERIFYING -> R.string.sync_progress_phase_verifying
        TransferPhase.FINISHING -> R.string.sync_progress_phase_finishing
        TransferPhase.DONE ->
            if (kind == SyncKind.MUSIC) R.string.sync_progress_phase_done_music else R.string.sync_progress_phase_done_regions
        TransferPhase.STOPPED ->
            if (kind == SyncKind.MUSIC) R.string.sync_progress_phase_stopped_music else R.string.sync_progress_phase_stopped_regions
        TransferPhase.FAILED ->
            if (kind == SyncKind.MUSIC) R.string.sync_progress_phase_failed_music else R.string.sync_progress_phase_failed_regions
    }

    // ---- Numbers -------------------------------------------------------------------------------------------------

    /**
     * A size for the pair "done of total": two decimals in GB ("1.44 GB"), one in MB below 1 GB ("120.3 MB"), whole
     * kB below 1 MB. [unitOf] picks the unit (the total, so both numbers of a pair share it).
     */
    fun formatBytes(bytes: Long, locale: Locale, unitOf: Long = bytes): String {
        val b = bytes.coerceAtLeast(0)
        return when {
            unitOf >= GB -> String.format(locale, "%.2f GB", b.toDouble() / GB)
            unitOf >= MB -> String.format(locale, "%.1f MB", b.toDouble() / MB)
            else -> String.format(locale, "%d kB", (b.toDouble() / KB).roundToLong())
        }
    }

    /** What is left, a little coarser: "1.9 GB", "320 MB", "12 kB". */
    fun formatLeft(bytes: Long, locale: Locale): String {
        val b = bytes.coerceAtLeast(0)
        return when {
            b >= GB -> String.format(locale, "%.1f GB", b.toDouble() / GB)
            b >= MB -> String.format(locale, "%d MB", (b.toDouble() / MB).roundToLong())
            else -> String.format(locale, "%d kB", (b.toDouble() / KB).roundToLong())
        }
    }

    /** "38 MB/s" from 10 MB/s on, "8.3 MB/s" below, "850 kB/s" (in steps of 10) below 1 MB/s. */
    fun formatSpeed(bytesPerSecond: Double, locale: Locale): String {
        val bps = bytesPerSecond.coerceAtLeast(0.0)
        // Rounded first, so 9.96 MB/s reads "10 MB/s" and not "10.0 MB/s"
        val tenths = (bps / MB * 10).roundToLong()
        return when {
            tenths >= 100 -> String.format(locale, "%d MB/s", (bps / MB).roundToLong())
            tenths >= 10 -> String.format(locale, "%.1f MB/s", tenths / 10.0)
            bps >= 100 * KB -> String.format(locale, "%d kB/s", (bps / KB / 10).roundToLong() * 10)
            else -> String.format(locale, "%d kB/s", (bps / KB).roundToLong())
        }
    }

    /**
     * The time left as a phrase. Null (not known) is "calculating"; under 45 s "under a minute"; then whole minutes;
     * from an hour on hours and minutes in steps of 5, so the text does not change every few seconds.
     */
    fun etaPhrase(seconds: Long?): EtaPhrase {
        if (seconds == null || seconds < 0) return EtaPhrase.Calculating
        if (seconds < 45) return EtaPhrase.UnderMinute
        val minutes = ((seconds + 30) / 60).toInt().coerceAtLeast(1)
        if (minutes < 60) return EtaPhrase.Minutes(minutes)
        val fives = ((seconds + 150) / 300).toInt()
        return EtaPhrase.Hours(fives / 12, (fives % 12) * 5)
    }

    /** Seconds left at [bytesPerSecond]; null when it cannot be known (no total, no speed, standing still). */
    fun etaSeconds(bytesLeft: Long?, bytesPerSecond: Double?): Long? {
        if (bytesLeft == null || bytesPerSecond == null || bytesPerSecond < STALLED_BELOW_BPS) return null
        if (bytesLeft <= 0) return 0
        return (bytesLeft / bytesPerSecond).toLong() + 1
    }

    /** Files finished, never more than planned; null when no files were planned. */
    fun filesDone(p: TransferProgress): Int? = if (p.filesTotal > 0) p.filesDone.coerceIn(0, p.filesTotal) else null

    /** The first file in progress by its own name (without the folders) and the count of the others. */
    fun currentFiles(names: List<String>): CurrentFiles? {
        val clean = names.map { fileName(it) }.filter { it.isNotEmpty() }
        if (clean.isEmpty()) return null
        return CurrentFiles(clean.first(), clean.size - 1)
    }

    /** "Album/CD 1/01 Song.mp3" -> "01 Song.mp3" */
    fun fileName(path: String): String = path.trim().trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')

    /** Streams and the measured link; null when there is nothing to say (no stream, no measurement). */
    fun linkInfo(p: TransferProgress, shownSpeed: Double?): LinkInfo? {
        val ceiling = p.ceilingBytesPerSecond?.takeIf { it >= STALLED_BELOW_BPS }
        if (p.streams <= 0 && ceiling == null) return null
        val use = if (ceiling != null && shownSpeed != null && shownSpeed >= STALLED_BELOW_BPS && p.phase == TransferPhase.COPYING) {
            val share = shownSpeed / ceiling
            if (share >= AT_LIMIT_SHARE) LinkUse.AtLimit else LinkUse.Share((share * 100).roundToInt().coerceIn(1, 79))
        } else {
            null
        }
        return LinkInfo(p.streams.coerceAtLeast(0), ceiling, use)
    }

    // ---- The regions screen --------------------------------------------------------------------------------------

    /**
     * The progress of a region row. The row's own byte counters stay the truth (the percentage above the bar is made
     * from them); speed, time left, streams, link and file names come from the transfer engine ([hub]) while it runs,
     * else from the row.
     */
    fun regionProgress(dl: RegionDlState.Downloading, hub: TransferProgress?): TransferProgress {
        val live = hub?.takeIf { isActive(it) }
        val speed = live?.bytesPerSecond ?: dl.bytesPerSecond.takeIf { it > 0.0 }
        return TransferProgress(
            phase = if (dl.verifying) TransferPhase.VERIFYING else TransferPhase.COPYING,
            filesDone = live?.filesDone ?: 0,
            filesTotal = live?.filesTotal ?: 0,
            bytesDone = dl.bytesDone,
            bytesTotal = dl.totalBytes,
            bytesTotalKnown = dl.totalBytes > 0,
            bytesPerSecond = speed,
            etaSeconds = live?.etaSeconds ?: dl.etaSeconds,
            currentFiles = live?.currentFiles ?: emptyList(),
            streams = live?.streams ?: 0,
            ceilingBytesPerSecond = live?.ceilingBytesPerSecond,
            startedAtMs = live?.startedAtMs ?: 0L,
        )
    }

    // ---- The card on the map -------------------------------------------------------------------------------------

    /** The transfer the map card shows: the running one, the music sync first. Null = no card. */
    fun mapCardSource(music: TransferProgress?, regions: TransferProgress?): SyncKind? = when {
        isActive(music) -> SyncKind.MUSIC
        isActive(regions) -> SyncKind.REGIONS
        else -> null
    }

    /**
     * The card is on the idle map only: never while navigating, under the start dialog, behind another screen or
     * under an open search / trip panel.
     */
    fun mapCardAllowed(mapInFront: Boolean, navigating: Boolean, startDialogShown: Boolean, panelOpen: Boolean): Boolean =
        mapInFront && !navigating && !startDialogShown && !panelOpen

    /** The longest of [candidates] (ordered from the fullest to the shortest) that fits [widthDp]; else the last. */
    fun <T> firstThatFits(candidates: List<T>, widthDp: Float, measure: (T) -> Float): T? =
        candidates.firstOrNull { measure(it) <= widthDp } ?: candidates.lastOrNull()
}

/**
 * The speed as it is written on the screen: an average over [tauMs] of the engine's values, and the number shown only
 * moves once per [minIntervalMs] and only by a visible amount, so it never jumps or flickers between two values.
 */
class SpeedReadout(
    private val tauMs: Long = 3_000,
    private val minIntervalMs: Long = 1_000,
    private val minChange: Double = 0.03,
) {
    private var smoothed: Double? = null
    private var shown: Double? = null
    private var lastMs = 0L
    private var shownAtMs = 0L

    /** Feeds one value of the engine (null = not known) and returns the value to show (null = show none). */
    fun update(nowMs: Long, bytesPerSecond: Double?): Double? {
        if (bytesPerSecond == null) {
            reset()
            return null
        }
        val value = bytesPerSecond.coerceAtLeast(0.0)
        val before = smoothed
        val stalled = value < SyncProgressRules.STALLED_BELOW_BPS
        if (before == null || stalled || before < SyncProgressRules.STALLED_BELOW_BPS || nowMs < lastMs) {
            // The first value, a standstill and the first value after one are taken as they are
            smoothed = value
            shown = value
            shownAtMs = nowMs
        } else {
            val dt = (nowMs - lastMs).coerceAtLeast(0)
            val k = 1.0 - Math.exp(-dt.toDouble() / tauMs)
            val next = before + (value - before) * k
            smoothed = next
            val current = shown ?: next
            val moved = abs(next - current) >= minChange * maxOf(current, 1.0)
            if (moved && nowMs - shownAtMs >= minIntervalMs) {
                shown = next
                shownAtMs = nowMs
            }
        }
        lastMs = nowMs
        return shown
    }

    fun reset() {
        smoothed = null
        shown = null
        lastMs = 0L
        shownAtMs = 0L
    }
}

/**
 * Holds the time left that is on the screen: a new estimate replaces it at most every [minIntervalMs], at once only
 * when it differs a lot ([jumpShare]) or an estimate appears or goes away.
 */
class EtaReadout(private val minIntervalMs: Long = 5_000, private val jumpShare: Double = 0.25) {
    private var shown: Long? = null
    private var shownAtMs = 0L
    private var has = false

    fun update(nowMs: Long, seconds: Long?): Long? {
        val current = shown
        val replace = when {
            !has -> true
            (seconds == null) != (current == null) -> true
            seconds == null || current == null -> false
            nowMs < shownAtMs -> true
            nowMs - shownAtMs >= minIntervalMs -> true
            else -> abs(seconds - current) > jumpShare * maxOf(current, 60L)
        }
        if (replace) {
            shown = seconds
            shownAtMs = nowMs
            has = true
        }
        return shown
    }
}

/**
 * The spoken summary (content description) of the block. It follows the screen only every [intervalMs]; a new state
 * ([key]: phase, kind, bar state) is taken at once. So a screen reader is not fed a new text every second.
 */
class DescriptionHold(private val intervalMs: Long = SyncProgressRules.DESCRIPTION_INTERVAL_MS) {
    private var key: Any? = null
    private var text: String? = null
    private var atMs = 0L

    fun update(nowMs: Long, key: Any, text: String): String {
        val held = this.text
        if (held == null || key != this.key || nowMs - atMs >= intervalMs || nowMs < atMs) {
            this.key = key
            this.text = text
            atMs = nowMs
            return text
        }
        return held
    }
}

/**
 * Hands the states of [states] to [post], paced by [pacer]. [render] gives the key (phase) and the text of a state, or
 * null for a state that is not shown. A state held back by the interval is posted when the interval is over, unless a
 * newer one came: the last change before a pause (the speed falling to "waiting for the connection") must not be
 * lost, because nothing more is emitted while no byte arrives.
 */
suspend fun <T> postPaced(
    states: Flow<T>,
    pacer: NotificationPacer,
    intervalMs: Long,
    clock: () -> Long,
    render: (T, Long) -> Pair<Any, String>?,
    post: suspend (T, String) -> Unit,
) {
    states.collectLatest { state ->
        val (key, text) = render(state, clock()) ?: return@collectLatest
        if (!pacer.shouldPost(clock(), key, text)) {
            delay(intervalMs)
            if (!pacer.shouldPost(clock(), key, text)) return@collectLatest
        }
        // A newer state must not cut a post in the middle
        withContext(NonCancellable) { post(state, text) }
    }
}

/**
 * When the notification of a running transfer is posted again: a new text at most every [intervalMs]; a new state
 * (phase) at once; the same text never twice.
 */
class NotificationPacer(private val intervalMs: Long = SyncProgressRules.NOTIFICATION_INTERVAL_MS) {
    private var lastText: String? = null
    private var lastKey: Any? = null
    private var lastMs = 0L

    fun shouldPost(nowMs: Long, key: Any, text: String): Boolean {
        if (text == lastText && key == lastKey) return false
        val first = lastText == null
        if (!first && key == lastKey && nowMs >= lastMs && nowMs - lastMs < intervalMs) return false
        lastText = text
        lastKey = key
        lastMs = nowMs
        return true
    }
}
