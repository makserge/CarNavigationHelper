package com.smsoft.carnavigationhelper.vehicle.ble

// The adapter refuses Control writes above its rate (ATT 0x83, WIRE.md): more than 5 writes per second (any opcode), more than
// one 0x24 (web switch) per 2 s, one batch / cell request per 2 s, one fault code request (0x04) per 5 s (not between a read and the one that supersedes it or follows its STOP_JOB, 10o); ten refusals within 10 s make it drop the link. The app stays well below: at most [perSecond]
// writes in any second, 0x24 at most once per [webSpacingMs], and after a refusal nothing is sent for [holdAfterRefusalMs].
// Pure (time is passed in): [delayMs] says how long a write has to wait, [recordSent] / [recordRefused] keep the books.
class ControlRateLimiter(
    private val perSecond: Int = 4,
    private val webSpacingMs: Long = 2_500,
    private val holdAfterRefusalMs: Long = 2_500,
    /** First spacing of two batch requests (0x01); doubled after each 0x83 of one, up to [maxBatchSpacingMs]. */
    private val batchSpacingMs: Long = BATCH_SPACING_MS,
    private val maxBatchSpacingMs: Long = 16_000,
    /** The adapter allows one cell request (0x03) per 2 s and one fault code request (0x04) per 5 s (not between a read and the one that supersedes it or follows its STOP_JOB, 10o); the app adds a margin for the BLE timing. */
    private val cellSpacingMs: Long = 2_300,
    /** 10q: keep-alive snapshot (0x02) refused with 0x83 about once a minute: the adapter counts 2 s from the ARRIVAL of a write, 2.5 s sent-to-sent was too tight under BLE jitter. */
    private val snapshotSpacingMs: Long = SNAPSHOT_SPACING_MS,
    private val dtcSpacingMs: Long = 6_000, // 10o: the adapter counts 5 s from the ARRIVAL of a write; on the slow link (interval up to 1 s) 5.3 s was answered with 0x83 in the 10n car test
) {
    private val sent = ArrayDeque<Long>()
    private var lastWebMs: Long? = null
    private var holdUntilMs = 0L
    private var lastBatchMs: Long? = null
    private var lastCellMs: Long? = null
    private var lastDtcMs: Long? = null
    private var prevDtcMs: Long? = null
    private var lastSnapshotMs: Long? = null
    private var prevSnapshotMs: Long? = null
    // 17d: when the adapter ACKNOWLEDGED the last accepted batch request / fault code request (onWrite). The adapter counts its spacing from the ARRIVAL of a write,
    // which is always before its acknowledgement reaches the phone: a spacing counted from the ack is a lower bound of the real spacing whatever the connection
    // interval is. Counting only from the send let two 0x01 arrive less than 1 s apart on the slow idle link (500..1000 ms interval): the 17 0x83 of car test 17c
    private var lastBatchAckMs: Long? = null
    private var lastDtcAckMs: Long? = null
    private var prevDtcAckMs: Long? = null
    // Opcode / status of the refusal that set the hold
    private var holdOpcode = -1
    private var holdStatus = 0
    private var batchSpacing = batchSpacingMs
    val currentBatchSpacingMs: Long get() = batchSpacing

    /** 0 = send now, else wait this long (and ask again). STOP_JOB (0x05) has no spacing of its own (like the adapter), it only counts in the per-second limit and waits for a refusal hold. */
    /**
     * [isOff]: the write is SetPollProfile(OFF). Like STOP_JOB it has no spacing, and (safety, 2026-12-14) it does not wait for a
     * refusal hold either: stopping the CAN traffic is never delayed 2.3 s. It still counts in the generic per-second limit.
     */
    fun delayMs(opcode: Int, nowMs: Long, isOff: Boolean = false): Long {
        while (sent.isNotEmpty() && nowMs - sent.first() >= 1_000) sent.removeFirst()
        var wait = 0L
        if (sent.size >= perSecond) wait = maxOf(wait, sent.first() + 1_000 - nowMs)
        if (isOff) return maxOf(0L, wait)
        if (opcode == AdapterWire.OP_SET_WEB) lastWebMs?.let { wait = maxOf(wait, it + webSpacingMs - nowMs) }
        if (opcode == 0x01 && !isOff) {
            lastBatchMs?.let { wait = maxOf(wait, it + batchSpacing - nowMs) }
            lastBatchAckMs?.let { wait = maxOf(wait, it + BATCH_ACK_SPACING_MS - nowMs) }
        }
        if (opcode == 0x03) lastCellMs?.let { wait = maxOf(wait, it + cellSpacingMs - nowMs) }
        if (opcode == 0x04) {
            // Either bound is enough for the adapter's 5 s (counted from the ARRIVAL): 6 s after the send (arrival at most ~1 s later on the slow link) or 5.2 s after the ack
            // (arrival is before the ack). The earlier of the two wins; the ack bound only exists for the write that is lastDtcMs
            val bySent = lastDtcMs?.let { it + dtcSpacingMs }
            val byAck = lastDtcAckMs?.let { it + DTC_ACK_SPACING_MS }
            val until = if (bySent != null && byAck != null) minOf(bySent, byAck) else bySent ?: byAck
            until?.let { wait = maxOf(wait, it - nowMs) }
        }
        if (opcode == OP_SNAPSHOT) lastSnapshotMs?.let { wait = maxOf(wait, it + snapshotSpacingMs - nowMs) }
        // 17d: a 0x83 of ANOTHER opcode (a batch request, a keep-alive) is that opcode's own spacing; it says nothing about the 0x04, which has its own adapter timer.
        // Holding the 0x04 2.5 s for it pushed it past the adapter's window after the batch start (car test 17c: 0x04 written 2.5 s late, then 0x84)
        val holdExempt = opcode == 0x04 && holdStatus == AdapterWire.ERR_RATE_LIMITED && holdOpcode >= 0 && holdOpcode != 0x04
        if (!holdExempt) wait = maxOf(wait, holdUntilMs - nowMs)
        return maxOf(0L, wait)
    }

    fun recordSent(opcode: Int, nowMs: Long) {
        sent.addLast(nowMs)
        if (opcode == AdapterWire.OP_SET_WEB) lastWebMs = nowMs
        if (opcode == 0x01) lastBatchMs = nowMs
        if (opcode == 0x03) lastCellMs = nowMs
        if (opcode == 0x04) { prevDtcMs = lastDtcMs; lastDtcMs = nowMs; prevDtcAckMs = lastDtcAckMs; lastDtcAckMs = null }
        if (opcode == OP_SNAPSHOT) { prevSnapshotMs = lastSnapshotMs; lastSnapshotMs = nowMs }
    }

    /** The next 0x04 supersedes a read that is outstanding on the adapter (or follows its STOP_JOB): the adapter has no spacing for it, so the app keeps none either. */
    fun forgetDtcSpacing() {
        lastDtcMs = null
        lastDtcAckMs = null
    }

    /** A refused write: it is not retried by the caller; further writes wait a while. */
    fun recordRefused(nowMs: Long, opcode: Int = -1, status: Int = 0) {
        // 10v: a refused keep-alive is asked again after about a second (the 5 s lease of the adapter must not run out), not after the general hold
        holdOpcode = opcode
        holdStatus = status
        holdUntilMs = nowMs + if (opcode == OP_SNAPSHOT && status == AdapterWire.ERR_RATE_LIMITED) SNAPSHOT_HOLD_MS else holdAfterRefusalMs
        // A refused fault code request (0x84 wrong moment, 0x83 spacing) did not use the adapter slot of one per 5 s: the adapter's timer still runs from the earlier
        // ACCEPTED request (if any), not from this refused write: the retry waits for that one (and the hold)
        if (opcode == 0x04 && (status == AdapterWire.ERR_NOT_ALLOWED_NOW || status == AdapterWire.ERR_RATE_LIMITED)) { lastDtcMs = prevDtcMs; lastDtcAckMs = prevDtcAckMs }
        // A refused snapshot request did not use the adapter slot: the next one counts from the earlier ACCEPTED one (and the hold)
        if (opcode == OP_SNAPSHOT && status == AdapterWire.ERR_RATE_LIMITED) lastSnapshotMs = prevSnapshotMs
        // The adapter wants more room between batch requests than assumed: the next ones come further apart, no loop at one pace
        if (opcode == 0x01 && status == AdapterWire.ERR_RATE_LIMITED) batchSpacing = minOf(batchSpacing * 2, maxBatchSpacingMs)
    }

    /**
     * A batch request the adapter ACCEPTED: its pace is right, the widened spacing of an earlier 0x83 goes back to the base (it used to stay widened, up to 16 s,
     * until the next connection, which made every later batch wait that long: delayed vehicle data while driving).
     */
    fun recordAccepted(opcode: Int, nowMs: Long? = null, isOff: Boolean = false) {
        if (opcode == 0x01 && !isOff) {
            batchSpacing = batchSpacingMs
            nowMs?.let { lastBatchAckMs = it }
        }
        if (opcode == 0x04) nowMs?.let { lastDtcAckMs = it }
    }

    /** A new connection: the spacing starts again. */
    fun reset() {
        batchSpacing = batchSpacingMs
        lastBatchMs = null
        lastCellMs = null
        lastDtcMs = null
        prevDtcMs = null
        lastSnapshotMs = null
        prevSnapshotMs = null
        lastBatchAckMs = null
        lastDtcAckMs = null
        prevDtcAckMs = null
        holdOpcode = -1
        holdStatus = 0
        holdUntilMs = 0L
    }

    companion object {
        /** The adapter's own spacing of two batch requests is 1 s (WIRE.md 0y / 0w); a margin for the BLE timing (it counts from the ARRIVAL of a write). */
        const val BATCH_SPACING_MS = 1_300L
        /** 17d: two batch requests at least this long apart counted from the ACK of the earlier accepted one (its arrival was before the ack): always above the adapter's 1 s. */
        const val BATCH_ACK_SPACING_MS = 1_100L
        /** 17d: the next fault code request after a read that ended: this long after the ACK of the previous accepted one (adapter: 5 s from its arrival). */
        const val DTC_ACK_SPACING_MS = 5_200L
        const val OP_SNAPSHOT = 0x02
        const val SNAPSHOT_SPACING_MS = 2_600L
        const val SNAPSHOT_HOLD_MS = 1_000L
    }
}
