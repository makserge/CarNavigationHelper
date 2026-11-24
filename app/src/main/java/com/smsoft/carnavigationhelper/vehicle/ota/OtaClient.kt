package com.smsoft.carnavigationhelper.vehicle.ota

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// The OTA session of the client (OTA_PROTOCOL.md CONTRACT v3): preflight, BEGIN, windowed streaming with per-chunk
// sequence and CRC, resume after a disconnect, FINISH, REBOOT, wait for the new image and verify what runs.
// Pure Kotlin on top of OtaTransport. Cancelling the coroutine of run() is the user's Abort. Before FINISH is sent the
// session is aborted on the adapter (the partial slot stays invalid, the running image is untouched). Once FINISH has
// been sent the adapter may already have activated the new image (an ABORT in READY is refused with 0x0151 and the image
// starts at the next reset), so the client asks the adapter what happened and reports only what it can prove.

enum class OtaPhase {
    // FINISH_WAIT: the adapter refused FINISH with an interlock (CONTRACT v3: car awake, V12, bus, window); nothing is
    // finalised or activated, the client waits and asks again. Before FINISHING on purpose: Cancel is allowed there
    IDLE, CHECKING, BEGINNING, STREAMING, RESUMING, FINISH_WAIT, FINISHING, REBOOTING, RECONNECTING, CONFIRMING, DONE;

    // REBOOT has been sent: the new image may run
    val afterReboot: Boolean get() = this == REBOOTING || this == RECONNECTING || this == CONFIRMING
}

sealed interface OtaOutcome {
    // The new version runs and has confirmed itself (pending-verify cleared)
    data class Updated(val fwVersion: Long, val versionStr: String) : OtaOutcome

    // The adapter came back running another version than the package: the bootloader rolled back
    data class RolledBack(val runningVersion: Long) : OtaOutcome

    // The new version runs but has not confirmed itself within the time we wait
    data class Unconfirmed(val fwVersion: Long) : OtaOutcome

    // The adapter verified and activated the new image (state READY) but has not been seen running it: it starts at the
    // adapter's next restart, power-up or sleep entry (CONTRACT v3 8.2). The old firmware is no longer the one that boots.
    // reason / code: why the adapter did not restart (a REBOOT refused or cancelled by an interlock), null if unknown
    data class Activated(val fwVersion: Long, val reason: OtaProblem? = null, val code: Int = 0) : OtaOutcome

    // newImageMayRun: FINISH or REBOOT was sent and the adapter could not show that nothing was activated
    data class Failed(
        val problem: OtaProblem,
        val code: Int = 0,
        val phase: OtaPhase = OtaPhase.IDLE,
        val newImageMayRun: Boolean = phase == OtaPhase.FINISHING || phase.afterReboot,
    ) : OtaOutcome

    // Cancelled while nothing could be activated yet (before FINISH, or the adapter proved the session ended without
    // activating anything): the old firmware stays
    data object Aborted : OtaOutcome
}

data class OtaProgress(
    val phase: OtaPhase = OtaPhase.IDLE,
    val ackedBytes: Long = 0,
    val totalBytes: Long = 0,
    val bytesPerSec: Long = 0,
    val etaSec: Long? = null,
    val resumes: Int = 0,
    val outcome: OtaOutcome? = null,
    // FINISH has been sent: from here on a cancel can no longer promise the old firmware (the screen hides Cancel)
    val activationPossible: Boolean = false,
    // FINISH_WAIT: what the adapter refused FINISH for (and its code)
    val blocker: OtaProblem? = null,
    val blockerCode: Int = 0,
) {
    val percent: Int get() = if (totalBytes <= 0) 0 else (ackedBytes * 100 / totalBytes).toInt().coerceIn(0, 100)
    val active: Boolean get() = phase != OtaPhase.IDLE && phase != OtaPhase.DONE

    // Cancel is offered only while it can still end in "the old firmware stays" (also before the session has started)
    val cancelAllowed: Boolean get() = !activationPossible && phase < OtaPhase.FINISHING
}

data class OtaTimeouts(
    val beginMs: Long = 10_000, // RESP of BEGIN (section 5.1)
    val finishMs: Long = 15_000, // RESP of FINISH (section 5.4)
    val shortMs: Long = 5_000, // RESP of ABORT, REBOOT
    val ackStallMs: Long = 3_000, // no ACK: send STATUS (section 8)
    val totalMs: Long = 600_000, // from BEGIN (device: 10 min)
    val resumeWindowMs: Long = 60_000, // device keeps a PAUSED session for 60 s
    val retryDelayMs: Long = 1_000,
    // From REBOOT: the adapter must answer (new image on trial, or the old one after a rollback) within bootWaitMs, and
    // the new image must have confirmed itself within confirmMs. CONTRACT v3 8.2: the self-test takes at least 60 s and
    // rolls back at 180 s of uptime; 240 s leaves time for the restart and the reconnect
    val bootWaitMs: Long = 240_000,
    val confirmMs: Long = 240_000,
    val pollMs: Long = 3_000,
    val nakQuietMs: Long = 500,
    val maxStalls: Int = 8,
    val maxNaksWithoutProgress: Int = 20,
    // The first connection (check and start): the adapter takes one BLE connection, the vehicle link may have just let
    // it go (status 0x16 / 0x13 / 133 or a link that drops at once): a few attempts before giving up
    val connectAttempts: Int = 3,
    val connectRetryDelayMs: Long = 1_500,
    // A cancel after FINISH: time to find out from the adapter whether the new image was activated
    val settleMs: Long = 10_000,
    // FINISH refused by an interlock (CONTRACT v3): asked again up to finishRetries times, finishRetryDelayMs apart
    val finishRetries: Int = 3,
    val finishRetryDelayMs: Long = 10_000,
)

// What the screen can tell before anything is sent: the adapter's Info against the package (pure, unit-tested)
object OtaPreflight {
    fun check(info: OtaInfo, header: OtaHeader): OtaProblem? = when {
        info.boardId != header.boardId -> OtaProblem.BOARD_MISMATCH
        !info.windowOpen || info.state == OtaState.DISABLED -> OtaProblem.WINDOW_CLOSED
        !info.keys -> OtaProblem.NO_KEYS
        header.fwVersion <= info.minAcceptable -> OtaProblem.NOT_NEWER
        info.state == OtaState.READY || info.state == OtaState.VERIFYING -> OtaProblem.BAD_STATE
        !info.interlockOk -> OtaProblem.INTERLOCK
        else -> null
    }
}

// Bytes per second over the last seconds, and the time left at that speed
class RateMeter(private val windowMs: Long = 8_000) {
    private val samples = ArrayDeque<Pair<Long, Long>>()

    fun add(nowMs: Long, bytes: Long) {
        samples.addLast(nowMs to bytes)
        while (samples.size > 2 && nowMs - samples.first().first > windowMs) samples.removeFirst()
    }

    fun bytesPerSec(): Long {
        if (samples.size < 2) return 0
        val (t0, b0) = samples.first()
        val (t1, b1) = samples.last()
        if (t1 <= t0 || b1 <= b0) return 0
        return (b1 - b0) * 1000 / (t1 - t0)
    }

    fun etaSec(remaining: Long): Long? = bytesPerSec().takeIf { it > 0 }?.let { (remaining + it - 1) / it }
    fun reset() = samples.clear()
}

sealed interface OtaProbe {
    data class Ok(val info: OtaInfo) : OtaProbe
    data class Failed(val problem: OtaProblem, val code: Int = 0) : OtaProbe
}

class OtaClient(
    private val transport: OtaTransport,
    private val timeouts: OtaTimeouts = OtaTimeouts(),
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    // The client's waits (tests run the long self-test waits on a virtual clock with this and [now])
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    private class Stop(val outcome: OtaOutcome) : Exception(null, null, false, false)
    private class LinkLost : Exception(null, null, false, false)

    // What the adapter's Info proves once a FINISH has been written (judgeAfterFinish: the one rule for every place)
    private sealed interface Verdict {
        data object TargetRuns : Verdict // the new version runs (on trial or confirmed): the confirmation goes on
        data object Ready : Verdict // activated, not restarted
        data object Busy : Verdict // VERIFYING: FINISH is still running
        data object SessionAlive : Verdict // RECEIVING / PAUSED: nothing is activated, the session goes on
        data class OldKept(val err: Int) : Verdict // the old version runs and the adapter itself ended the session
        data class RolledBack(val running: Long) : Verdict // REBOOT was sent, the old version runs again
        data class Unknown(val otherVersion: Long? = null) : Verdict // may run: nothing proves the contrary
    }

    // An EVENT while a FINISH is outstanding: Info decides what happened (never "old firmware" from the EVENT alone)
    private class SessionEnded(val err: Int) : Exception(null, null, false, false)

    private sealed interface Opened {
        data class Ok(val mtu: Int, val info: OtaInfo) : Opened
        data class Bad(val problem: OtaProblem, val code: Int = 0) : Opened
    }

    private val _progress = MutableStateFlow(OtaProgress())
    val progress: StateFlow<OtaProgress> = _progress.asStateFlow()

    private val meter = RateMeter()
    private lateinit var pkg: OtaPackage
    private var phase = OtaPhase.IDLE
    private var len = 0L
    private var acked = 0L
    private var sendOff = 0L
    private var sendSeq = 0
    private var baseOff = 0L
    private var baseSeq = 0
    private var chunkMax = 0
    private var mtu = 0
    private var window = OtaLimits.DEFAULT_WINDOW
    private var beginAt = 0L
    private var lastProgressAt = 0L
    private var resumes = 0
    private var lastRepoOff = -1L
    private var lastRepoAt = 0L
    private var nakStreak = 0
    private var probeOut = false
    private var deviceReady = false
    private var stalls = 0
    private var oldVersion = -1L
    private var beginSent = false
    private var finishSent = false // a FINISH is outstanding (not refused): the adapter may activate
    private var finishWritten = false // any FINISH was ever written in this run
    private var rebootSent = false
    private var rebootAt = 0L
    private var chunkReduced = false
    private var blocker: OtaProblem? = null
    private var blockerCode = 0

    // Reads the adapter's Info without starting anything (the screen's "check"): connect, read, close
    suspend fun probe(): OtaProbe {
        try {
            return when (val o = open(requireMtu = false)) {
                is Opened.Ok -> OtaProbe.Ok(o.info)
                is Opened.Bad -> OtaProbe.Failed(o.problem, o.code)
            }
        } finally {
            transport.disconnect()
        }
    }

    suspend fun run(pkg: OtaPackage): OtaOutcome {
        this.pkg = pkg
        len = pkg.image.size.toLong()
        acked = 0; sendOff = 0; sendSeq = 0; baseOff = 0; baseSeq = 0; resumes = 0; mtu = 0
        lastRepoOff = -1; nakStreak = 0; stalls = 0; probeOut = false; deviceReady = false
        oldVersion = -1; beginSent = false; finishSent = false; finishWritten = false; rebootSent = false; rebootAt = 0; chunkReduced = false
        blocker = null; blockerCode = 0
        meter.reset()
        phase = OtaPhase.IDLE
        publish()
        val outcome: OtaOutcome = try {
            core()
        } catch (e: Stop) {
            e.outcome
        } catch (e: CancellationException) {
            val settled = withContext(NonCancellable) { settleCancel() }
            phase = OtaPhase.DONE
            _progress.value = _progress.value.copy(phase = OtaPhase.DONE, outcome = settled, bytesPerSec = 0, etaSec = null)
            throw e
        } catch (e: LinkLost) {
            OtaOutcome.Failed(OtaProblem.LINK_LOST, 0, phase, mayRunDefault())
        } catch (e: SessionEnded) {
            OtaOutcome.Failed(OtaProblem.fromCode(e.err), e.err, phase, mayRunDefault())
        } finally {
            transport.disconnect()
        }
        phase = OtaPhase.DONE
        _progress.value = _progress.value.copy(phase = OtaPhase.DONE, outcome = outcome, bytesPerSec = 0, etaSec = null)
        return outcome
    }

    // ---- the session ----

    private suspend fun core(): OtaOutcome {
        setPhase(OtaPhase.CHECKING)
        val info = when (val o = open(requireMtu = true)) {
            is Opened.Ok -> o.info
            is Opened.Bad -> fail(o.problem, o.code)
        }
        OtaPreflight.check(info, pkg.header)?.let { fail(it) }
        oldVersion = info.runningVersion
        beginAt = now()
        lastProgressAt = beginAt
        setPhase(OtaPhase.BEGINNING)
        begin(first = true)
        streamAll()
        finish()
        reboot()?.let { return it }
        return confirm()
    }

    // The default of newImageMayRun: FINISH or REBOOT was sent and nothing proved the contrary
    private fun mayRunDefault(): Boolean = finishSent || rebootSent || phase.afterReboot

    private fun fail(problem: OtaProblem, code: Int = 0, mayRun: Boolean? = null): Nothing =
        throw Stop(OtaOutcome.Failed(problem, code, phase, mayRun ?: mayRunDefault()))

    // An error code of the adapter. 0x0108 is the BEGIN refusal for a too small MTU: shown with the MTU, not the code
    private fun failErr(err: Int, mayRun: Boolean? = null): Nothing =
        if (err == OtaErr.BAD_LENGTH) fail(OtaProblem.MTU_TOO_SMALL, mtu, mayRun) else fail(OtaProblem.fromCode(err), err, mayRun)

    // Connect and read Info. A plain connection failure (the adapter has just dropped the vehicle link, status
    // 0x16 / 0x13 / 133, a link that falls over at once) is tried again; pairing, permission, security and a missing
    // service are not
    private suspend fun open(requireMtu: Boolean): Opened {
        var last: Opened = Opened.Bad(OtaProblem.CONNECT_FAILED)
        for (attempt in 0 until maxOf(1, timeouts.connectAttempts)) {
            if (attempt > 0) sleep(timeouts.connectRetryDelayMs)
            when (val c = transport.connect()) {
                is OtaConnect.Failed -> {
                    last = Opened.Bad(c.problem, c.code)
                    if (c.problem != OtaProblem.CONNECT_FAILED) return last
                }
                is OtaConnect.Ready -> {
                    if (requireMtu && !mtuFits(c.mtu)) return Opened.Bad(OtaProblem.MTU_TOO_SMALL, c.mtu)
                    mtu = c.mtu
                    val raw = transport.readInfo()
                    if (raw == null) {
                        transport.disconnect()
                        last = Opened.Bad(OtaProblem.CONNECT_FAILED)
                        continue
                    }
                    val info = OtaInfo.parse(raw) ?: return Opened.Bad(OtaProblem.PROTOCOL_ERROR)
                    return Opened.Ok(c.mtu, info)
                }
            }
        }
        return last
    }

    // BEGIN (193 bytes) needs MTU 196, and a data chunk must fit one write at this MTU
    private fun mtuFits(m: Int): Boolean = m >= OtaLimits.MIN_MTU && OtaLimits.chunkMax(m) > 0

    private fun checkTotal() {
        if (now() - beginAt > timeouts.totalMs) fail(OtaProblem.TIMEOUT_TOTAL, OtaErr.TIMEOUT_TOTAL)
    }

    // BEGIN: the start, and the resume after a reconnect (same 193 bytes, section 8.1). Not used on a healthy link:
    // BEGIN runs the strict interlocks again (30 s bus quiet) and could end a good session with 0x0103
    private suspend fun begin(first: Boolean) {
        beginSent = true
        sendCommand(pkg.beginCommand())
        val r = awaitResp(OtaOp.BEGIN, timeouts.beginMs)
        if (r == null) {
            if (first) fail(OtaProblem.NO_RESPONSE) else throw LinkLost()
        }
        if (r.err != OtaErr.OK) failErr(r.err)
        if (r.stateRaw != OtaState.RECEIVING.value) fail(OtaProblem.BAD_STATE, r.stateRaw)
        if (r.chunkMax <= 0 || r.nextOffset > len) fail(OtaProblem.PROTOCOL_ERROR)
        // v3 reports min(MTU - 3, 244) - 10 of its side, v2 a constant 234: never more than one write of ours carries
        val chunk = OtaLimits.effectiveChunk(r.chunkMax, mtu).let { if (chunkReduced) minOf(it, chunkMax) else it }
        if (chunk <= 0) fail(OtaProblem.MTU_TOO_SMALL, mtu)
        chunkMax = chunk
        window = if (r.windowBytes > 0) r.windowBytes else OtaLimits.DEFAULT_WINDOW
        acked = r.nextOffset
        reposition(r.nextOffset, r.nextSeq)
        lastRepoOff = -1
        publishProgress()
    }

    private fun reposition(offset: Long, seq: Int) {
        sendOff = offset
        sendSeq = seq and 0xFFFF
        baseOff = offset
        baseSeq = seq and 0xFFFF
        lastRepoOff = offset
        lastRepoAt = now()
    }

    private suspend fun streamAll() {
        while (true) {
            try {
                stream()
                return
            } catch (e: LinkLost) {
                if (resumeSession()) return
            }
        }
    }

    private suspend fun stream() {
        setPhase(OtaPhase.STREAMING)
        while (acked < len) {
            checkTotal()
            pumpSend()
            val ev = receive(timeouts.ackStallMs)
            if (ev == null) {
                if (++stalls > timeouts.maxStalls) {
                    stalls = 0
                    throw LinkLost()
                }
                probeOut = true
                sendCommand(OtaCommands.STATUS)
                continue
            }

            handle(ev)
        }
    }

    private suspend fun pumpSend() {
        while (sendOff < len) {
            val n = minOf(chunkMax.toLong(), len - sendOff).toInt()
            if (sendOff - acked + n > window) break
            if (!transport.writeData(OtaCommands.chunk(sendSeq, sendOff, pkg.image, n))) throw LinkLost()
            sendOff += n
            sendSeq = (sendSeq + 1) and 0xFFFF
        }
    }

    private suspend fun handle(ev: OtaIncoming) {
        if (ev is OtaIncoming.Disconnected) throw LinkLost()
        val data = (ev as OtaIncoming.Notification).data
        when (val n = OtaNotification.parse(data)) {
            is OtaNotification.Ack -> onProgress(n.nextOffset, n.nextSeq)
            is OtaNotification.Nak -> onNak(n)
            is OtaNotification.Status -> onStatus(n.info)
            is OtaNotification.Event -> onEvent(n)
            // CONTRACT v3: STATUS at an ATT MTU below 32 is answered with RESP 0x0108 instead of the 29-byte notification
            is OtaNotification.Resp -> if (n.op == OtaOp.STATUS && n.err == OtaErr.BAD_LENGTH) fail(OtaProblem.MTU_TOO_SMALL, mtu)
            null -> Unit
        }
    }

    // A device-side end of the session (it never activates anything), or, after REBOOT, the cancel of an accepted
    // REBOOT by an interlock (CONTRACT v3 5.5: the image stays READY, it starts at the next restart / sleep entry)
    private fun onEvent(n: OtaNotification.Event) {
        if (n.err == OtaErr.OK) return
        if (rebootSent && n.stateRaw == OtaState.READY.value) {
            throw Stop(OtaOutcome.Activated(pkg.header.fwVersion, OtaProblem.fromCode(n.err), n.err))
        }
        // A FINISH is outstanding: the EVENT alone does not prove that nothing was activated, Info decides (finish())
        if (finishSent && !rebootSent) throw SessionEnded(n.err)
        // Before any FINISH, or after the adapter refused FINISH (nothing activated): the old firmware stays
        failErr(n.err, mayRun = rebootSent)
    }

    private fun onProgress(offset: Long, seq: Int) {
        if (offset <= acked || offset > len) return
        acked = offset
        baseOff = offset
        baseSeq = seq and 0xFFFF
        nakStreak = 0
        stalls = 0
        lastProgressAt = now()
        meter.add(lastProgressAt, acked)
        publishProgress()
    }

    private fun onNak(n: OtaNotification.Nak) {
        when {
            OtaErr.isRecoverableChunk(n.err) -> {
                // A NAK that repeats the position we have just gone back to is the echo of chunks sent before it
                if (n.nextOffset == lastRepoOff && now() - lastRepoAt < timeouts.nakQuietMs) return
                if (++nakStreak > timeouts.maxNaksWithoutProgress) fail(OtaProblem.TRANSFER_ERROR, n.err)
                if (n.nextOffset > len || n.nextOffset < acked) return
                if (n.nextOffset > acked) onProgress(n.nextOffset, n.nextSeq)
                reposition(n.nextOffset, n.nextSeq)
            }
            // CONTRACT v3: payload longer than the session's chunk_max. Smaller chunks once, then a clear failure
            n.err == OtaErr.CHUNK_LEN -> {
                if (n.nextOffset == lastRepoOff && now() - lastRepoAt < timeouts.nakQuietMs) return
                if (chunkReduced || n.nextOffset > len || n.nextOffset < acked) fail(OtaProblem.CHUNK_SIZE, n.err)
                chunkReduced = true
                chunkMax = maxOf(MIN_CHUNK, chunkMax / 2)
                if (n.nextOffset > acked) onProgress(n.nextOffset, n.nextSeq)
                reposition(n.nextOffset, n.nextSeq)
            }
            else -> failErr(n.err)
        }
    }

    private suspend fun onStatus(info: OtaInfo) {
        val asked = probeOut
        probeOut = false
        when (info.state) {
            OtaState.RECEIVING -> Unit
            // The device holds the session as PAUSED (it saw the link go): BEGIN with the same bytes is the resume of 8.1
            OtaState.PAUSED -> return resync()
            // The session is gone: the reason is in last_err (0x0140 idle timeout, 0x0141 total timeout, 0x0103 bus ...)
            OtaState.DISABLED -> if (info.lastErr != OtaErr.OK) failErr(info.lastErr) else fail(OtaProblem.WINDOW_CLOSED, OtaErr.WINDOW_CLOSED)
            OtaState.IDLE -> if (info.lastErr != OtaErr.OK) failErr(info.lastErr) else fail(OtaProblem.DEVICE_ABORTED)
            else -> if (info.lastErr != OtaErr.OK) failErr(info.lastErr) else fail(OtaProblem.BAD_STATE, info.stateRaw)
        }
        if (!asked) return
        val off = info.nextOffset
        if (off > len) fail(OtaProblem.PROTOCOL_ERROR)
        // CONTRACT v2: STATUS carries next_seq, the transfer goes on right there. A v1 device (0 there): computed from
        // the last anchor when possible, else the BEGIN resync of v1
        val seq = info.knownNextSeq ?: (if (off >= acked) seqAt(off) else null) ?: return resync()
        if (off > acked) {
            stalls = 0
            lastProgressAt = now()
            meter.add(lastProgressAt, off)
        }
        if (off != acked) {
            acked = off
            publishProgress()
        }
        // The chunks sent are lost if the device has not moved: send again from where it is
        reposition(off, seq)
    }

    // The sequence number the device expects for the chunk at [off], from the last known anchor (chunks are full except the last)
    private fun seqAt(off: Long): Int? {
        if (off < baseOff || chunkMax <= 0) return null
        val d = off - baseOff
        if (d % chunkMax == 0L) return ((baseSeq + d / chunkMax) and 0xFFFF).toInt()
        if (off == len) return ((baseSeq + (d + chunkMax - 1) / chunkMax) and 0xFFFF).toInt()
        return null
    }

    // BEGIN with the same header: a session the device holds as PAUSED, or a v1 device whose STATUS has no next_seq
    private suspend fun resync() {
        begin(first = false)
    }

    // After a lost link: reconnect and BEGIN with the same bytes until the device's idle timeout. True when the device
    // already has the whole image activated (READY): nothing is left to send
    private suspend fun resumeSession(): Boolean {
        setPhase(OtaPhase.RESUMING)
        resumes++
        stalls = 0
        meter.reset()
        publishProgress()
        val deadline = minOf(lastProgressAt + timeouts.resumeWindowMs, beginAt + timeouts.totalMs)
        while (true) {
            if (now() > deadline) {
                if (now() - beginAt > timeouts.totalMs) fail(OtaProblem.TIMEOUT_TOTAL, OtaErr.TIMEOUT_TOTAL)
                fail(OtaProblem.LINK_LOST)
            }
            try {
                when (val c = transport.connect()) {
                    is OtaConnect.Failed -> {
                        if (c.problem == OtaProblem.NOT_PAIRED || c.problem == OtaProblem.PERMISSION_MISSING || c.problem == OtaProblem.LINK_NOT_SECURE) {
                            fail(c.problem, c.code)
                        }
                        sleep(timeouts.retryDelayMs)
                        continue
                    }
                    is OtaConnect.Ready -> {
                        if (!mtuFits(c.mtu)) fail(OtaProblem.MTU_TOO_SMALL, c.mtu)
                        mtu = c.mtu
                    }
                }
                var info = OtaInfo.parse(transport.readInfo() ?: throw LinkLost()) ?: fail(OtaProblem.PROTOCOL_ERROR)
                while (info.state == OtaState.VERIFYING && now() <= deadline) {
                    sleep(timeouts.retryDelayMs)
                    info = OtaInfo.parse(transport.readInfo() ?: throw LinkLost()) ?: fail(OtaProblem.PROTOCOL_ERROR)
                }
                if (finishWritten) {
                    // After a FINISH the one rule decides (the adapter may have activated the image and restarted into it)
                    when (conclude(info, OtaProblem.LINK_LOST, 0)) {
                        Verdict.Ready -> {
                            deviceReady = true
                            acked = len
                            return true
                        }
                        Verdict.Busy -> fail(OtaProblem.NO_RESPONSE, 0, mayRun = true)
                        else -> Unit // SessionAlive: resumed below
                    }
                } else if (info.state == OtaState.READY) {
                    deviceReady = true
                    acked = len
                    return true
                }
                begin(first = false)
                setPhase(OtaPhase.STREAMING)
                return false
            } catch (e: LinkLost) {
                sleep(timeouts.retryDelayMs)
            }
        }
    }

    private suspend fun finish() {
        var lostAnswers = 0
        var refusals = 0
        var resume = false
        var ended: Int? = null
        while (!deviceReady) {
            try {
                if (resume) {
                    resume = false
                    if (!resumeSession()) streamAll()
                    continue
                }
                ended?.let {
                    ended = null
                    settleLostFinish(++lostAnswers, it)
                    continue
                }
                finishSent = true
                finishWritten = true
                blocker = null
                blockerCode = 0
                setPhase(OtaPhase.FINISHING)
                sendCommand(OtaCommands.FINISH)
                val r = awaitResp(OtaOp.FINISH, timeouts.finishMs)
                when {
                    r == null -> settleLostFinish(++lostAnswers)
                    r.err == OtaErr.OK && r.stateRaw == OtaState.READY.value -> deviceReady = true
                    // An earlier FINISH (its RESP lost) has activated the image already
                    r.err == OtaErr.BAD_STATE && r.stateRaw == OtaState.READY.value -> deviceReady = true
                    r.err == OtaErr.OK -> settleLostFinish(++lostAnswers)
                    // CONTRACT v3: an interlock refused FINISH before anything was finalised; the session stays RECEIVING
                    OtaErr.isInterlock(r.err) && r.stateRaw == OtaState.RECEIVING.value -> {
                        finishSent = false
                        if (++refusals > timeouts.finishRetries) {
                            abortBestEffort()
                            failErr(r.err, mayRun = false)
                        }
                        waitBeforeFinishAgain(r.err)
                    }
                    // This FINISH itself ended the session (hash, fw-info, flash, signature) or found the image
                    // incomplete: nothing was activated, the old image stays
                    r.err in PROVEN_NOT_ACTIVATED -> failErr(r.err, mayRun = false)
                    // Anything else (0x0151 in another state, 0x0101 from DISABLED after a restart ...): Info decides
                    else -> settleLostFinish(++lostAnswers, r.err)
                }
            } catch (e: LinkLost) {
                resume = true
            } catch (e: SessionEnded) {
                ended = e.err
            }
        }
        blocker = null
        blockerCode = 0
    }

    // FINISH was refused by an interlock: nothing is activated (Cancel is offered again). A condition that persists ends
    // the session at the adapter's next tick with an EVENT of the same code (onEvent fails, old firmware kept); a
    // transient one leaves the session RECEIVING with everything received, and FINISH is sent again
    private suspend fun waitBeforeFinishAgain(err: Int) {
        blocker = OtaProblem.fromCode(err)
        blockerCode = err
        setPhase(OtaPhase.FINISH_WAIT)
        watch(now() + timeouts.finishRetryDelayMs)
        val info = OtaInfo.parse(transport.readInfo() ?: throw LinkLost()) ?: fail(OtaProblem.PROTOCOL_ERROR)
        when (info.state) {
            OtaState.RECEIVING -> if (info.nextOffset != len) fail(OtaProblem.TRANSFER_ERROR, 0, mayRun = false)
            OtaState.PAUSED -> resync()
            // The session is no longer running: the one rule (READY here would mean activated after all)
            else -> when (conclude(info, OtaProblem.fromCode(err), err)) {
                Verdict.Ready -> deviceReady = true
                else -> fail(OtaProblem.PROTOCOL_ERROR, info.stateRaw, mayRun = true)
            }
        }
    }

    // Waits until [until] and handles what arrives meanwhile: an EVENT ends the session, a lost link is a lost link
    private suspend fun watch(until: Long) {
        while (true) {
            val left = until - now()
            if (left <= 0) return
            val ev = receive(left) ?: return
            if (ev is OtaIncoming.Disconnected) throw LinkLost()
            val n = OtaNotification.parse((ev as OtaIncoming.Notification).data)
            if (n is OtaNotification.Event) onEvent(n)
        }
    }

    // No (usable) RESP to FINISH: Info tells what the adapter did. READY = activated (go on), VERIFYING = still busy,
    // RECEIVING with everything received = FINISH did not arrive (sent again, three times at most; a running session
    // proves nothing was activated), anything else = the one rule (conclude). An unreadable Info is a lost link (the
    // resume reads Info again). [err]: the adapter's code that led here (0 = no answer)
    private suspend fun settleLostFinish(lost: Int, err: Int = 0) {
        val until = now() + timeouts.finishMs
        while (true) {
            val info = OtaInfo.parse(transport.readInfo() ?: throw LinkLost()) ?: fail(OtaProblem.PROTOCOL_ERROR)
            when (info.state) {
                OtaState.READY -> {
                    deviceReady = true
                    return
                }
                OtaState.VERIFYING -> {
                    if (now() > until) fail(OtaProblem.NO_RESPONSE)
                    sleep(timeouts.pollMs)
                }
                OtaState.RECEIVING, OtaState.PAUSED -> {
                    if (info.nextOffset == len && lost < 3) return
                    fail(if (info.nextOffset == len) OtaProblem.NO_RESPONSE else OtaProblem.TRANSFER_ERROR, 0, mayRun = false)
                }
                else -> {
                    conclude(info, if (err != OtaErr.OK) OtaProblem.fromCode(err) else OtaProblem.NO_RESPONSE, err)
                    fail(OtaProblem.PROTOCOL_ERROR, info.stateRaw, mayRun = true)
                }
            }
        }
    }

    // REBOOT. Null = sent (the adapter restarts, or the confirmation finds out); an outcome = the adapter will not
    // restart now (CONTRACT v3: refused or cancelled by an interlock, the image stays activated)
    private suspend fun reboot(): OtaOutcome? {
        setPhase(OtaPhase.REBOOTING)
        rebootAt = now()
        try {
            rebootSent = true
            publish()
            sendCommand(OtaCommands.REBOOT)
            val r = awaitResp(OtaOp.REBOOT, timeouts.shortMs)
            if (r != null && r.err != OtaErr.OK) {
                if (OtaErr.isInterlock(r.err)) return OtaOutcome.Activated(pkg.header.fwVersion, OtaProblem.fromCode(r.err), r.err)
                failErr(r.err)
            }
            // The adapter restarts about 500 ms later (re-checking the interlocks then: a cancel comes as an EVENT,
            // onEvent turns it into Activated): wait for the link to drop
            val until = now() + timeouts.shortMs
            while (now() < until) {
                val ev = receive(until - now()) ?: break
                if (ev is OtaIncoming.Disconnected) break
                val n = OtaNotification.parse((ev as OtaIncoming.Notification).data)
                if (n is OtaNotification.Event) onEvent(n)
            }
        } catch (e: LinkLost) {
            // restarted already
        }
        return null
    }

    // Reconnect to the restarted adapter and see what runs: the new version, confirmed or still on trial, or the old one
    private suspend fun confirm(): OtaOutcome {
        setPhase(OtaPhase.RECONNECTING)
        val target = pkg.header.fwVersion
        var sawTarget = false
        var sawReady = false
        var rebootRetries = 0
        var connected = false
        while (true) {
            // Both from REBOOT: the self-test needs >= 60 s and rolls back at 180 s of uptime (CONTRACT v3 8.2)
            val limit = rebootAt + if (sawTarget) maxOf(timeouts.confirmMs, timeouts.bootWaitMs) else timeouts.bootWaitMs
            if (now() > limit) {
                return when {
                    sawTarget -> OtaOutcome.Unconfirmed(target)
                    // Activated, but the adapter did not restart: the new image starts at its next restart / power-up
                    sawReady -> OtaOutcome.Activated(target)
                    else -> OtaOutcome.Failed(OtaProblem.NOT_CONFIRMED, 0, phase, true)
                }
            }
            if (!connected) {
                if (transport.connect() !is OtaConnect.Ready) {
                    sleep(timeouts.retryDelayMs)
                    continue
                }
                connected = true
            }
            val raw = transport.readInfo()
            val info = raw?.let { OtaInfo.parse(it) }
            if (info == null) {
                connected = false
                transport.disconnect()
                sleep(timeouts.retryDelayMs)
                continue
            }
            when {
                info.runningVersion == target -> {
                    if (!info.pendingVerify) return OtaOutcome.Updated(target, pkg.header.versionStr)
                    if (!sawTarget) {
                        sawTarget = true
                        setPhase(OtaPhase.CONFIRMING)
                    }
                    sleep(timeouts.pollMs)
                }
                info.state == OtaState.READY -> {
                    // Still the old image, activated but not restarted: ask again
                    sawReady = true
                    if (rebootRetries++ < 3) {
                        try {
                            sendCommand(OtaCommands.REBOOT)
                            val r = awaitResp(OtaOp.REBOOT, timeouts.shortMs)
                            // CONTRACT v3: refused by an interlock, the image waits for the next restart / sleep entry
                            if (r != null && OtaErr.isInterlock(r.err)) return OtaOutcome.Activated(target, OtaProblem.fromCode(r.err), r.err)
                        } catch (e: LinkLost) {
                            connected = false
                        }
                    }
                    sleep(timeouts.pollMs)
                }
                info.runningVersion == oldVersion -> return OtaOutcome.RolledBack(info.runningVersion)
                // Neither the old nor the new version: say so, never "rolled back"
                else -> return OtaOutcome.Failed(OtaProblem.OTHER_VERSION, info.runningVersion.toInt(), phase, true)
            }
        }
    }

    // ---- cancel ----

    // The coroutine was cancelled (user, notification, system stop). Runs NonCancellable; the link may still be up
    private suspend fun settleCancel(): OtaOutcome {
        if (!finishSent) {
            // Nothing can be activated before FINISH: end the session on the adapter (also while BEGIN is unanswered)
            if (beginSent) abortBestEffort()
            return OtaOutcome.Aborted
        }
        val unknown = OtaOutcome.Failed(OtaProblem.CANCELLED, 0, phase, true)
        return withTimeoutOrNull(timeouts.settleMs) { cancelOutcomeAfterFinish(unknown) } ?: unknown
    }

    private suspend fun cancelOutcomeAfterFinish(unknown: OtaOutcome): OtaOutcome {
        val target = pkg.header.fwVersion
        if (!rebootSent) {
            // ABORT ends a session that FINISH has not activated and is refused with 0x0151 in READY. The OTA task takes
            // commands in order, so the answer comes after the FINISH has been processed. Its OK alone proves nothing
            // about the running version: Info decides below
            val r = abortForAnswer()
            if (r != null && r.stateRaw == OtaState.READY.value) return OtaOutcome.Activated(target)
        }
        val info = readInfoForSettle() ?: return unknown
        return when (val v = judgeAfterFinish(info)) {
            Verdict.TargetRuns -> if (info.pendingVerify) OtaOutcome.Unconfirmed(target) else OtaOutcome.Updated(target, pkg.header.versionStr)
            Verdict.Ready -> OtaOutcome.Activated(target)
            Verdict.SessionAlive, is Verdict.OldKept -> OtaOutcome.Aborted
            is Verdict.RolledBack -> OtaOutcome.RolledBack(v.running)
            Verdict.Busy, is Verdict.Unknown -> unknown
        }
    }

    // THE rule after a FINISH was written, for every place that reads Info then (resume, lost or odd FINISH answer,
    // FINISH_WAIT, cancel). "Old firmware stays" only when the old version runs AND the adapter's own record says it
    // ended the session (last_err set: FINISH failed, a refusal ended by the tick, a timeout, our ABORT) or a session
    // is still running; a restart clears last_err, so old version + no error is "unknown" (it may have been activated
    // and rolled back, or never activated). The target running means the image was activated and restarted
    private fun judgeAfterFinish(info: OtaInfo): Verdict = when {
        info.runningVersion == pkg.header.fwVersion -> Verdict.TargetRuns
        info.state == OtaState.READY -> Verdict.Ready
        info.state == OtaState.VERIFYING -> Verdict.Busy
        info.runningVersion != oldVersion -> Verdict.Unknown(info.runningVersion)
        info.state == OtaState.RECEIVING || info.state == OtaState.PAUSED -> Verdict.SessionAlive
        rebootSent -> Verdict.RolledBack(info.runningVersion)
        info.lastErr != OtaErr.OK -> Verdict.OldKept(info.lastErr)
        else -> Verdict.Unknown()
    }

    // Applies the rule: the final verdicts end the run (the target runs: on to the confirmation; old kept; rolled back;
    // unknown = "may run" with [problem] / [code]); Ready, Busy and SessionAlive go back to the caller
    private suspend fun conclude(info: OtaInfo, problem: OtaProblem, code: Int): Verdict = when (val v = judgeAfterFinish(info)) {
        Verdict.TargetRuns -> {
            // The adapter restarted into the new image by itself (reset, watchdog, sleep entry): confirm it as after REBOOT
            rebootSent = true
            rebootAt = now()
            throw Stop(confirm())
        }
        // The reason shown: the adapter's code that led here (an EVENT, a refusal), else its last_err
        is Verdict.OldKept -> failErr(if (code != OtaErr.OK && code != OtaErr.BAD_STATE) code else v.err, mayRun = false)
        is Verdict.RolledBack -> throw Stop(OtaOutcome.RolledBack(v.running))
        is Verdict.Unknown ->
            if (v.otherVersion != null) fail(OtaProblem.OTHER_VERSION, v.otherVersion.toInt(), mayRun = true) else fail(problem, code, mayRun = true)
        else -> v
    }

    private suspend fun readInfoForSettle(): OtaInfo? {
        transport.readInfo()?.let { raw -> return OtaInfo.parse(raw) }
        if (transport.connect() !is OtaConnect.Ready) return null
        return transport.readInfo()?.let { OtaInfo.parse(it) }
    }

    private suspend fun abortForAnswer(): OtaNotification.Resp? = try {
        if (transport.writeControl(OtaCommands.ABORT) != OtaWrite.OK) null else awaitResp(OtaOp.ABORT, timeouts.shortMs)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun abortBestEffort() {
        withTimeoutOrNull(timeouts.shortMs) { abortForAnswer() }
    }

    // ---- helpers ----

    private suspend fun sendCommand(bytes: ByteArray) {
        repeat(6) {
            when (val st = transport.writeControl(bytes)) {
                OtaWrite.OK -> return
                OtaWrite.BUSY, OtaWrite.LOCAL_BUSY -> sleep(150)
                OtaWrite.NOT_SECURE -> fail(OtaProblem.LINK_NOT_SECURE, st)
                // Not subscribed (the adapter lost the CCCD) or a failure of the phone's stack: a new connection cures both
                OtaWrite.LINK_LOST, OtaWrite.NOT_SUBSCRIBED, OtaWrite.LOCAL_ERROR -> throw LinkLost()
                else -> fail(OtaProblem.PROTOCOL_ERROR, st)
            }
        }
        fail(OtaProblem.BUSY, OtaWrite.BUSY)
    }

    // The next event, or null after [timeoutMs]
    private suspend fun receive(timeoutMs: Long): OtaIncoming? {
        if (timeoutMs <= 0) return transport.incoming.tryReceive().getOrNull()
        return try {
            withTimeoutOrNull(timeoutMs) { transport.incoming.receive() }
        } catch (e: ClosedReceiveChannelException) {
            throw LinkLost()
        }
    }

    // The RESP of command [op]; ACKs, NAKs, STATUS and RESPs of other commands pass. null = no answer in time
    private suspend fun awaitResp(op: Int, timeoutMs: Long): OtaNotification.Resp? {
        val until = now() + timeoutMs
        while (true) {
            val ev = receive(until - now()) ?: return null
            if (ev is OtaIncoming.Disconnected) throw LinkLost()
            when (val n = OtaNotification.parse((ev as OtaIncoming.Notification).data)) {
                is OtaNotification.Resp -> if (n.op == op) return n
                is OtaNotification.Event -> onEvent(n)
                is OtaNotification.Ack -> if (phase == OtaPhase.STREAMING) onProgress(n.nextOffset, n.nextSeq)
                else -> Unit
            }
        }
    }

    private fun setPhase(p: OtaPhase) {
        phase = p
        publish()
    }

    private fun publish() {
        _progress.value = _progress.value.copy(
            phase = phase, totalBytes = len, resumes = resumes, outcome = null, activationPossible = finishSent || rebootSent,
            blocker = blocker, blockerCode = blockerCode,
        )
    }

    private fun publishProgress() {
        _progress.value = OtaProgress(
            phase = phase, ackedBytes = acked, totalBytes = len, bytesPerSec = meter.bytesPerSec(),
            etaSec = meter.etaSec(len - acked), resumes = resumes, activationPossible = finishSent || rebootSent,
            blocker = blocker, blockerCode = blockerCode,
        )
    }

    private companion object {
        // The floor when chunks are made smaller after a NAK 0x0124
        const val MIN_CHUNK = 20

        // FINISH answers that prove this FINISH activated nothing (the session ended by it, or the image is incomplete)
        val PROVEN_NOT_ACTIVATED = setOf(OtaErr.HASH, OtaErr.FWINFO, OtaErr.FLASH, OtaErr.SIGNATURE, OtaErr.INCOMPLETE)
    }
}
