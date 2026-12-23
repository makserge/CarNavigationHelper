package com.smsoft.carnavigationhelper.vehicle.ble

// What the app does with a Control write the adapter refused (ATT 0x83 rate, 0x84 wrong state). Pure, time is passed in.
//
// 0x83 and 0x84 on the poll / batch / cell / DTC opcodes (0x01..0x04) are no error of the link: the adapter was busy with a batch or not
// in a polling state at that moment. The app absorbs them: nothing is retried in a loop, no red line is shown, they are counted and
// written to the diag log once (first of each kind) and then as one summary per minute. Only a refusal the user must know about (other
// opcodes, other codes, e.g. 0x24 "update running") or a long run of refusals without one accepted write becomes an issue.
class ControlRefusals(
    private val summaryEveryMs: Long = 60_000,
    private val persistentAfter: Int = 6,
) {
    private val counts = LinkedHashMap<Pair<Int, Int>, Int>()
    private val seen = HashSet<Pair<Int, Int>>()
    private var lastSummaryMs: Long? = null
    private var inARow = 0

    /** True for a refusal that is only a busy / wrong-moment answer of a poll, batch, cell or DTC request. */
    fun absorbable(opcode: Int, status: Int): Boolean =
        (opcode in 0x01..0x04 && (status == 0x83 || status == 0x84)) || opcode == AdapterWire.OP_STOP_JOB // a STOP_JOB is never retried or shown

    class Verdict(
        /** A line for the diag log now (first refusal of this opcode and status, or the minute summary), else null. */
        val logLine: String?,
        /** The user is told (an issue is set): false for an absorbed refusal. */
        val showIssue: Boolean,
    )

    fun onRefused(opcode: Int, status: Int, nowMs: Long): Verdict {
        val key = opcode to status
        counts[key] = (counts[key] ?: 0) + 1
        inARow++
        var line: String? = null
        if (seen.add(key)) {
            line = "control write refused: opcode 0x${"%02X".format(opcode)} status 0x${"%02X".format(status)} (first; counted, summary every minute)"
            if (lastSummaryMs == null) lastSummaryMs = nowMs
        } else {
            line = summaryIfDue(nowMs)
        }
        val show = !absorbable(opcode, status) || inARow >= persistentAfter
        return Verdict(line, show)
    }

    /** An accepted write: the run of refusals is over. */
    fun onAccepted() {
        inARow = 0
    }

    /** The minute summary when one is due and there is something to say (call also from a timer). */
    fun summaryIfDue(nowMs: Long): String? {
        val last = lastSummaryMs ?: return null
        if (nowMs - last < summaryEveryMs || counts.isEmpty()) return null
        lastSummaryMs = nowMs
        val text = counts.entries.joinToString(", ") { (k, n) -> "0x%02X/0x%02X x%d".format(k.first, k.second, n) }
        counts.clear()
        return "control writes refused in the last minute (opcode/status): $text"
    }

    fun reset() {
        counts.clear(); seen.clear(); lastSummaryMs = null; inARow = 0
    }
}
