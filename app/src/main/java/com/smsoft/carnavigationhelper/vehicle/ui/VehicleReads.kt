package com.smsoft.carnavigationhelper.vehicle.ui

import com.smsoft.carnavigationhelper.vehicle.CellBlock
import com.smsoft.carnavigationhelper.vehicle.CellBlockState
import com.smsoft.carnavigationhelper.vehicle.CellCheckState
import com.smsoft.carnavigationhelper.vehicle.DtcResult

/**
 * The cells the screen shows during and after a check. The link gives one block per chunk (all cells of the pass so far) and
 * goes through Loading between two chunks: the grid must not blank at that moment, so the last block read is held. A check that
 * starts keeps showing the old result (a partial one of a stopped check too) until its first chunk replaces it, and ignores the old
 * block that the link still holds; a check that is stopped or fails keeps what it read.
 */
class CellHold {
    private var held: CellBlock? = null
    private var prevCheck: CellCheckState = CellCheckState.Idle
    private var stale: CellBlock? = null

    /** Feeds the current states, returns the block to show (null = nothing read yet). */
    fun update(cells: CellBlockState, check: CellCheckState): CellBlock? {
        val running = check is CellCheckState.Running
        if (running && prevCheck !is CellCheckState.Running) {
            // A new check: what the link still holds is the previous result, not part of this check
            stale = (cells as? CellBlockState.Ready)?.block
        }
        if (!running) stale = null
        when (cells) {
            is CellBlockState.Ready -> if (cells.block !== stale) held = cells.block
            CellBlockState.Idle -> if (!running) held = null
            // Loading (next chunk on its way) and Failed: keep what is shown
            else -> {}
        }
        prevCheck = check
        return held
    }
}

/** What the Cells page and the Battery tab tell about the check, besides the progress text. */
object CellCheckView {
    /** Cells read of a block that is not the complete pass (a stopped or failed check), else null. */
    fun partialCells(block: CellBlock?, check: CellCheckState): Int? {
        if (block == null || block.complete || check is CellCheckState.Running) return null
        return block.cellMv.count { it != null }
    }

    /** Back on the Battery tab and its pages: a running check is stopped first. */
    fun backStopsCheck(check: CellCheckState): Boolean = check is CellCheckState.Running

    /** Whether the back key is handled by the screen (a page is open, or a check runs on the main page). */
    fun backConsumed(pageOpen: Boolean, check: CellCheckState): Boolean = pageOpen || backStopsCheck(check)
}

/** The fault code list as the screen shows it: the selected control unit, the wait, the answer of that unit only. */
data class DtcUi(
    val selected: Int? = null,
    val waiting: Boolean = false,
    val result: DtcResult? = null,
    /** The wait ended without an answer. */
    val noAnswer: Boolean = false,
    /** The adapter refused the request as busy, also after the link's retries: "try again", never a stale error. */
    val busy: Boolean = false,
)

/**
 * One fault code read at a time. Selecting another control unit while one is read stops the first (its answer is ignored, nothing
 * is written for it again) and asks the selected one; only an answer of the selected unit that came after the request counts.
 * [send] writes the request. [seq] of an answer orders the answers of the link (an equal answer of a repeated read is still new).
 */
class DtcSession(private val send: (Int) -> Unit) {
    var ui: DtcUi = DtcUi()
        private set
    private var baseline = 0L
    private var readId = 0

    /** What the link already holds (an old answer from before the screen): never shown. */
    fun seed(seq: Long) {
        baseline = maxOf(baseline, seq)
    }

    /** Starts the read of [ecu]. Returns its id for [onTimeout], or null when that very unit is already being read. */
    fun request(ecu: Int): Int? {
        if (ui.waiting && ui.selected == ecu) return null
        readId++
        ui = DtcUi(selected = ecu, waiting = true)
        send(ecu)
        return readId
    }

    /** The newest answer of the link. */
    fun onAnswer(r: DtcResult?) {
        if (r == null) return
        val fresh = ui.waiting && r.seq > baseline
        val accept = fresh && r.ecu == ui.selected
        // Whatever it was, it is not a candidate for a later read any more
        baseline = maxOf(baseline, r.seq)
        if (accept) ui = ui.copy(waiting = false, result = r, noAnswer = false, busy = false)
        // 10v: the read of the unit that was selected before ended while the new selection still waits (the link serialises the reads): its result stays on the screen
        else if (fresh) ui = ui.copy(result = r)
    }

    /** The adapter said "busy" to the request of [ecu] after the retries: shown as such, only while that unit is the awaited one. */
    fun onBusy(ecu: Int) {
        if (!ui.waiting || ui.selected != ecu) return
        ui = ui.copy(waiting = false, busy = true)
    }

    /** The screen is left: a read that waits is given up (its answer would arrive at a screen that does not ask). */
    fun abandon() {
        if (ui.waiting) ui = ui.copy(waiting = false)
    }

    /** The wait of read [id] ran out (a later read has its own id). */
    fun onTimeout(id: Int) {
        if (id != readId || !ui.waiting) return
        ui = ui.copy(waiting = false, noAnswer = true)
    }

    companion object {
        /** How long a read waits for the unit. */
        const val TIMEOUT_MS = 15_000L

        /** The adapter allows one fault code request per 5 s (counted when the write arrives); the link keeps this spacing (with a 1 s margin) by queueing, but only after a read that ENDED. */
        const val SPACING_MS = 6_000L

        /** 10v: extra wait of a request that is held behind a running read (that read may take up to the link's 12 s). */
        const val SERIAL_EXTRA_MS = 6_000L

        /**
         * When a request made at [now] leaves the link, given when the one before it leaves or left ([last], null = none). A request that
         * is still queued ([last] after [now]) is replaced by this one, which takes its place.
         */
        fun sendAt(last: Long?, now: Long, superseding: Boolean = false): Long = when {
            superseding -> now + SERIAL_EXTRA_MS // 10v: a read of ours still runs on the adapter: the new request is written when that read ends (serialised)
            last == null -> now
            last > now -> last
            else -> maxOf(now, last + SPACING_MS)
        }
    }
}
