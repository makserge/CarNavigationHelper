package com.smsoft.carnavigationhelper.vehicle.ota

import com.smsoft.carnavigationhelper.vehicle.ByteWriter
import com.smsoft.carnavigationhelper.vehicle.hexToBytes
import com.smsoft.carnavigationhelper.vehicle.u16
import com.smsoft.carnavigationhelper.vehicle.u32
import com.smsoft.carnavigationhelper.vehicle.u8
import kotlinx.coroutines.channels.Channel
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

// Builds packages the way tools/ota_sign.py lays them out. The signature is 64 bytes the app never checks: the fake
// adapter decides whether it "verifies" (a flag), like the real adapter does with Ed25519
object PackageBuilder {
    fun image(len: Int, seed: Int = 7): ByteArray = ByteArray(len) { ((it * 31 + seed) and 0xFF).toByte() }

    fun header(
        image: ByteArray, board: Long = 1, version: Long = 2, flags: Long = 0, keyId: Int = 0xF1, versionStr: String = "0.2.0-test",
        format: Int = 1, headerLen: Int = 128, sigAlg: Int = 1, magic: ByteArray = OtaFormat.MAGIC, sha: ByteArray? = null,
        imageLen: Long = image.size.toLong(),
    ): ByteArray {
        val vs = ByteArray(32)
        versionStr.toByteArray(Charsets.US_ASCII).copyInto(vs)
        return ByteWriter().bytes(magic).u16(format).u16(headerLen).u32(board).u32(version).u32(imageLen).u32(flags)
            .u8(keyId).u8(sigAlg).u16(0).bytes(sha ?: MessageDigest.getInstance("SHA-256").digest(image))
            .bytes(vs).bytes(ByteArray(32)).toByteArray()
    }

    fun file(image: ByteArray, header: ByteArray = header(image), sig: ByteArray = ByteArray(64) { (it + 1).toByte() }): ByteArray =
        header + image + sig

    fun pkg(imageLen: Int = 5000, version: Long = 2, board: Long = 1, flags: Long = 0, keyId: Int = 0xF1, str: String = "0.2.0-test"): OtaPackage {
        val img = image(imageLen)
        val bytes = file(img, header(img, board = board, version = version, flags = flags, keyId = keyId, versionStr = str))
        return (OtaPackageParser.parse(bytes) as OtaParse.Ok).pkg
    }

    // The test vector of OTA_PROTOCOL.md section 10 (public test key 1, 256 bytes)
    val CONTRACT_VECTOR: ByteArray = hexToBytes(
        "434e4f54414844520100800001000000020000004000000000000000f1010000" +
            "eb00b73b5a617ac1ba8673e71b1bcbd050c6d38eb610010e78d0d8c583fa690b" +
            "302e322e302d7465737400000000000000000000000000000000000000000000" +
            "0000000000000000000000000000000000000000000000000000000000000000" +
            "434e4657494e464fa55ac33c96690ff001000000020000000000000000000000" +
            "302e322e302d7465737400000000000000000000000000000000000000000000" +
            "95b814690d6f794dcaf1e063d8a276ca31a12be12e31d01264f8fa5eaf458f84" +
            "aae1f6108698c4a2734396930b54504e481aa21d96fc010ee66857dbb06bae00",
    )
}

enum class BootOutcome {
    NEW_CONFIRMS, // the new image runs on trial (pending) and confirms itself after a few Info reads
    ROLLBACK_AT_BOOT, // the self-test fails at once: the old image runs again
    ROLLBACK_WHILE_PENDING, // runs on trial, then falls back to the old image
    NEVER_CONFIRMS, // stays on trial
}

// A fake adapter that follows OTA_PROTOCOL.md CONTRACT v3 and the C firmware (components/cn_ota/cn_ota.c): the checks
// of BEGIN in the order of the contract, the chunk rules of section 8 (NAK suppression included), ACKs at 4096 steps,
// PAUSED after a disconnect, RESP/EVENT notifications, last_err, next_seq in Info / STATUS (v2; v1Info = a v1 device
// with 0 there), REBOOT into the new image with the pending-verify flag. v3: chunk_max = min(MTU - 3, 244) - 10 of the
// device's MTU (kept by the session from its BEGIN, longer chunks NAK 0x0124), STATUS at MTU < 32 answered with RESP
// 0x0108, FINISH / REBOOT refused by interlocks (state kept; a persisting condition ends the session with an EVENT of
// the same code), an accepted REBOOT cancelled by an EVENT, and a self-test on a clock (confirm / rollback after a
// time). Like the phone's stack it cannot send a Data write longer than MTU - 3 (the rest is cut off). Fault injection
// hooks drop, duplicate, swap or corrupt chunks, cut the link at an offset, refuse BEGIN, reject the signature, lose or
// fail FINISH, ignore REBOOT, reboot into the old version
class FakeOtaAdapter(
    var board: Long = 1,
    var running: Long = 1,
    var minVersion: Long = 1,
    var windowOpen: Boolean = true,
    var keys: Boolean = true,
    var interlockOk: Boolean = true,
    var mtu: Int = 247,
) : OtaTransport {
    override val incoming = Channel<OtaIncoming>(Channel.UNLIMITED)

    var verifySignature: (ByteArray) -> Boolean = { true }
    var trustedKeys: Set<Int> = setOf(0xF1, 0xF2)
    var beginError: Int? = null // refuse BEGIN with this code (checked after the state checks)
    var muteBegin = false // never answers BEGIN
    var bootOutcome = BootOutcome.NEW_CONFIRMS
    var infoReadsToConfirm = 2
    var connectFailures = 0
    var connectFailuresAfterReboot = 2
    var refuseConnectProblem: OtaProblem? = null
    var infoReadFailures = 0 // the next Info reads fail (a link that drops right after connecting)
    var v1Info = false // Info / STATUS without next_seq (CONTRACT v1: bytes 26..27 = 0)
    var muteFinish = false // FINISH is processed, its RESP is lost (the link stays up)
    var finishHashFails = false // FINISH ends the session with 0x0131
    var ignoreReboot = false // REBOOT is answered but the adapter does not restart
    var onFinish: (() -> Unit)? = null
    var localBusyWrites = 0 // the next Control writes are refused by the phone's stack (busy)
    var lastErr = 0
        private set
    var abortCount = 0
        private set

    // v3
    var deviceMtu: Int? = null // the ATT MTU the device sees (default: the phone's)
    var statusMtu: Int? = null // the MTU of the connection a STATUS arrives on (default: deviceMtu)
    var reportChunkMax: Int? = null // a device that reports another chunk_max than it enforces (default: the truth)
    var enforceChunkMax: Int? = null // the session's chunk_max (default: from deviceMtu at BEGIN)
    var finishInterlock = 0 // FINISH refused with this code (0x0101 / 0x0103 / 0x0104 / 0x0105) ...
    var finishInterlockTimes = Int.MAX_VALUE // ... this many times
    var interlockPersists = false // the condition stays: the next tick ends the session with an EVENT of the code
    var rebootInterlock = 0 // REBOOT refused with this code (state stays READY)
    var rebootCancelCode = 0 // REBOOT accepted, then cancelled 500 ms later with an EVENT of this code
    var clock: () -> Long = { 0L } // for the self-test on a clock
    var confirmAfterMs: Long? = null // NEW_CONFIRMS: confirmed this long after the restart (else after Info reads)
    var rollbackAfterMs: Long? = null // ROLLBACK_WHILE_PENDING: rolled back this long after the restart
    var finishRefusals = 0
        private set
    var onFinishRefused: ((Int) -> Unit)? = null

    // v3.1 12 V rules. null = no car seen since boot (bench / USB power: allowed). With a car: BEGIN, FINISH and REBOOT
    // need 12.2 <= V12 < 13.0 V (else 0x0105 / 0x0104); a session is ended with EVENT 0x0105 below 12.0 V (between 12.0
    // and 12.2 V it continues, FINISH / REBOOT are refused) and with EVENT 0x0104 at 13.0 V or more
    var v12mV: Int? = null
    var v12AtRebootExecution: Int? = null // the voltage when the accepted REBOOT is due (~500 ms later)

    private fun v12CommandCode(): Int {
        val v = v12mV ?: return 0
        return when {
            v >= 13_000 -> OtaErr.V12_RUNNING
            v < 12_200 -> OtaErr.V12_LOW
            else -> 0
        }
    }

    // What the 100 ms tick does about the voltage during a session (0 = the session goes on)
    private fun v12SessionCode(): Int {
        val v = v12mV ?: return 0
        return when {
            v >= 13_000 -> OtaErr.V12_RUNNING
            v < 12_000 -> OtaErr.V12_LOW
            else -> 0
        }
    }
    var eventBeforeFinish = 0 // a persisting condition ends the session right before FINISH is processed
    private var bootAt = 0L
    private var sessionChunkMax = CHUNK_MAX
    private val dm: Int get() = deviceMtu ?: mtu

    // fault injection (each fires once)
    val dropOffsets = HashSet<Long>()
    val dupOffsets = HashSet<Long>()
    val corruptOffsets = HashSet<Long>()
    val swapOffsets = HashSet<Long>() // this chunk is held back and delivered after the next one
    val dropAckAt = HashSet<Long>()
    val cutLinkAfterOffset = HashSet<Long>() // the link drops once next_offset >= this
    var cutLinkAfterFinishProcessed = false // FINISH is done, the RESP is lost with the link
    var busActiveAtOffset: Long? = null // EVENT 0x0103 once next_offset >= this
    var onLinkDropped: (() -> Unit)? = null
    var onChunk: ((Long) -> Unit)? = null
    var onBegin: (() -> Unit)? = null
    var dropAllData = false

    var linkUp = false
    var state = OtaState.IDLE
    private var sessionHeader: ByteArray? = null
    private var sessionSig: ByteArray? = null
    private var imageLen = 0L
    private var flash = ByteArrayOutputStream()
    var nextOffset = 0L
        private set
    var nextSeq = 0
        private set
    private var nakSent = false
    private var held: ByteArray? = null
    var pending = false
    private var infoReads = 0
    private var newVersion = 0L
    private var oldVersion = 0L
    private var rebooted = false

    // observable
    var aborted = false
        private set
    var finished = false
        private set
    var beginCount = 0
        private set
    var connectCount = 0
        private set
    var chunksAccepted = 0
        private set
    val flashed: ByteArray get() = flash.toByteArray()
    var writesCutByMtu = 0
        private set
    val rebootCount: Int get() = if (rebooted) 1 else 0

    fun info(): OtaInfo = OtaInfo(
        infoVersion = 1,
        flags = (if (windowOpen) OtaInfo.FLAG_WINDOW_OPEN else 0) or
            (if (state == OtaState.RECEIVING || state == OtaState.PAUSED) OtaInfo.FLAG_SESSION else 0) or
            (if (pending) OtaInfo.FLAG_PENDING_VERIFY else 0) or (if (keys) OtaInfo.FLAG_KEYS else 0) or
            (if (interlockOk) OtaInfo.FLAG_INTERLOCK_OK else 0),
        stateRaw = state.value, lastErr = lastErr, windowLeftS = if (windowOpen) 600 else 0, boardId = board,
        runningVersion = running, minVersion = minVersion, nextOffset = nextOffset, keySlot0 = 0xF1, keySlot1 = 0,
        nextSeq = if (v1Info) 0 else nextSeq,
    )

    private fun notify(bytes: ByteArray) {
        incoming.trySend(OtaIncoming.Notification(bytes))
    }

    private fun resp(op: Int, err: Int) {
        if (err != 0) lastErr = err
        notify(OtaNotification.resp(op, err, state.value, 0, nextOffset, nextSeq, reportChunkMax ?: OtaLimits.chunkMax(dm), OtaLimits.DEFAULT_WINDOW))
    }

    // ---- OtaTransport ----

    override suspend fun connect(): OtaConnect {
        while (incoming.tryReceive().isSuccess) Unit
        connectCount++
        refuseConnectProblem?.let { return OtaConnect.Failed(it) }
        if (connectFailures > 0) {
            connectFailures--
            return OtaConnect.Failed(OtaProblem.CONNECT_FAILED)
        }
        if (rebooted && connectFailuresAfterReboot > 0) {
            connectFailuresAfterReboot--
            return OtaConnect.Failed(OtaProblem.CONNECT_FAILED)
        }
        linkUp = true
        return OtaConnect.Ready(mtu)
    }

    override suspend fun readInfo(): ByteArray? {
        if (!linkUp) return null
        if (infoReadFailures > 0) {
            infoReadFailures--
            return null
        }
        infoReads++
        if (rebooted) {
            val up = clock() - bootAt
            when (bootOutcome) {
                BootOutcome.NEW_CONFIRMS -> if (pending && (confirmAfterMs?.let { up >= it } ?: (infoReads > infoReadsToConfirm))) {
                    pending = false
                    minVersion = running
                }
                BootOutcome.ROLLBACK_WHILE_PENDING -> if (pending && (rollbackAfterMs?.let { up >= it } ?: (infoReads > infoReadsToConfirm))) {
                    pending = false
                    running = oldVersion
                }
                else -> Unit
            }
        }
        return OtaInfo.build(info())
    }

    override suspend fun writeControl(data: ByteArray): Int {
        if (!linkUp) return OtaWrite.LINK_LOST
        if (localBusyWrites > 0) {
            localBusyWrites--
            return OtaWrite.LOCAL_BUSY
        }
        if (data.isEmpty()) return OtaWrite.MALFORMED
        val op = data[0].toInt() and 0xFF
        // cn_ota_on_control: every command but STATUS is refused in DISABLED
        if (state == OtaState.DISABLED && op in OtaOp.BEGIN..OtaOp.REBOOT && op != OtaOp.STATUS) {
            if (op == OtaOp.BEGIN && data.size != OtaFormat.BEGIN_SIZE) return OtaWrite.MALFORMED
            resp(op, OtaErr.WINDOW_CLOSED)
            return OtaWrite.OK
        }
        when (op) {
            OtaOp.BEGIN -> {
                if (data.size != OtaFormat.BEGIN_SIZE) return OtaWrite.MALFORMED
                begin(data)
            }
            OtaOp.STATUS -> if ((statusMtu ?: dm) < OtaLimits.STATUS_MIN_MTU) {
                // v3: the 29 bytes do not fit; last_err is not changed by it
                val keep = lastErr
                resp(OtaOp.STATUS, OtaErr.BAD_LENGTH)
                lastErr = keep
            } else {
                notify(OtaNotification.status(info()))
            }
            OtaOp.ABORT -> {
                abortCount++
                if (state == OtaState.READY) {
                    resp(OtaOp.ABORT, OtaErr.BAD_STATE)
                } else {
                    aborted = true
                    if (state == OtaState.RECEIVING || state == OtaState.PAUSED) lastErr = OtaErr.ABORTED
                    resetSession()
                    resp(OtaOp.ABORT, 0)
                }
            }
            OtaOp.FINISH -> finish()
            OtaOp.REBOOT -> reboot()
            else -> return OtaWrite.MALFORMED
        }
        return OtaWrite.OK
    }

    private fun resetSession() {
        state = if (windowOpen) OtaState.IDLE else OtaState.DISABLED
        sessionHeader = null
        sessionSig = null
        nextOffset = 0
        nextSeq = 0
        flash = ByteArrayOutputStream()
        nakSent = false
        held = null
    }

    private fun begin(data: ByteArray) {
        beginCount++
        onBegin?.invoke()
        if (muteBegin) return
        if (dm < OtaLimits.MIN_MTU) return resp(OtaOp.BEGIN, OtaErr.BAD_LENGTH)
        val header = data.copyOfRange(1, 129)
        val sig = data.copyOfRange(129, 193)
        fun refuse(err: Int) = resp(OtaOp.BEGIN, err)
        if (state == OtaState.VERIFYING || state == OtaState.READY) return refuse(OtaErr.BAD_STATE)
        val resume = (state == OtaState.RECEIVING || state == OtaState.PAUSED) && sessionHeader != null
        if (resume && (!header.contentEquals(sessionHeader) || !sig.contentEquals(sessionSig))) return refuse(OtaErr.BUSY)
        if (!windowOpen) return refuse(OtaErr.WINDOW_CLOSED)
        beginError?.let { return refuse(it) }
        v12CommandCode().takeIf { it != 0 }?.let { return refuse(it) }
        if (!interlockOk) return refuse(OtaErr.BUS_ACTIVE)
        if (!keys) return refuse(OtaErr.NO_KEYS)
        if (!resume) {
            if (!header.copyOfRange(0, 8).contentEquals(OtaFormat.MAGIC)) return refuse(OtaErr.HDR_MAGIC)
            if (header.u32(12) != board) return refuse(OtaErr.HDR_BOARD)
            if (header.u32(24) and 1L != 0L) return refuse(OtaErr.TX_ENABLED)
            if (header.u32(16) <= maxOf(running, minVersion)) return refuse(OtaErr.DOWNGRADE)
            if (header.u8(28) !in trustedKeys) return refuse(OtaErr.KEY_UNKNOWN)
            if (!verifySignature(sig)) return refuse(OtaErr.SIGNATURE)
            sessionHeader = header
            sessionSig = sig
            imageLen = header.u32(20)
            nextOffset = 0
            nextSeq = 0
            flash = ByteArrayOutputStream()
            newVersion = header.u32(16)
        }
        state = OtaState.RECEIVING
        sessionChunkMax = enforceChunkMax ?: OtaLimits.chunkMax(dm) // v3: of this BEGIN's connection (also a resume)
        nakSent = false
        held = null
        resp(OtaOp.BEGIN, 0)
    }

    private fun finish() {
        if (eventBeforeFinish != 0 && state == OtaState.RECEIVING) {
            // the tick ended the session just before this FINISH was taken: EVENT first, then the FINISH answer
            val c = eventBeforeFinish
            eventBeforeFinish = 0
            tickEndsSession(c)
        }
        if (state != OtaState.RECEIVING) return resp(OtaOp.FINISH, OtaErr.BAD_STATE)
        if (nextOffset != imageLen) return resp(OtaOp.FINISH, OtaErr.INCOMPLETE)
        v12CommandCode().takeIf { it != 0 }?.let { code ->
            // v3.1: refused, the session stays RECEIVING; the tick ends it only below 12.0 V (or at 13.0 V)
            finishRefusals++
            resp(OtaOp.FINISH, code)
            v12SessionCode().takeIf { it != 0 }?.let { tickEndsSession(it) }
            onFinishRefused?.invoke(code)
            return
        }
        if (finishInterlock != 0 && finishInterlockTimes > 0) {
            // v3: refused before anything is finalised, the session stays RECEIVING
            finishInterlockTimes--
            finishRefusals++
            val code = finishInterlock
            resp(OtaOp.FINISH, code)
            if (interlockPersists) tickEndsSession(code)
            onFinishRefused?.invoke(code)
            return
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(flash.toByteArray())
        if (finishHashFails || !digest.contentEquals(sessionHeader!!.copyOfRange(32, 64))) {
            resetSession()
            lastErr = OtaErr.HASH
            onFinish?.invoke()
            if (muteFinish) return
            return resp(OtaOp.FINISH, OtaErr.HASH)
        }
        state = OtaState.READY
        finished = true
        onFinish?.invoke()
        if (cutLinkAfterFinishProcessed) {
            cutLinkAfterFinishProcessed = false
            dropLink(markPaused = false)
            return
        }
        if (muteFinish) return
        resp(OtaOp.FINISH, 0)
    }

    // cn_ota_tick with a failing session interlock: the session ends with an EVENT; bus, V12 running and the window
    // close the window
    private fun tickEndsSession(code: Int) {
        if (code != OtaErr.V12_LOW) windowOpen = false
        resetSession()
        lastErr = code
        notify(OtaNotification.event(state.value, code, 0))
    }

    private fun reboot() {
        if (state != OtaState.READY) return resp(OtaOp.REBOOT, OtaErr.BAD_STATE)
        if (rebootInterlock != 0) return resp(OtaOp.REBOOT, rebootInterlock) // v3: READY stays, no restart
        v12CommandCode().takeIf { it != 0 }?.let { return resp(OtaOp.REBOOT, it) }
        resp(OtaOp.REBOOT, 0)
        v12AtRebootExecution?.let { v12mV = it }
        v12CommandCode().takeIf { it != 0 }?.let {
            // v3.1: re-checked when the restart is due (12.2 V floor), cancelled: READY stays
            lastErr = it
            notify(OtaNotification.event(state.value, it, nextOffset))
            return
        }
        if (rebootCancelCode != 0) {
            // v3: re-checked when the restart is due, cancelled: READY stays
            lastErr = rebootCancelCode
            notify(OtaNotification.event(state.value, rebootCancelCode, nextOffset))
            return
        }
        if (ignoreReboot) return
        restart()
    }

    // A restart of the adapter: an activated (READY) image boots on trial (or is rolled back at once); any session is
    // gone, the window closes, last_err starts at 0 (RAM)
    private fun restart() {
        val activated = state == OtaState.READY
        bootAt = clock()
        rebooted = true
        infoReads = 0
        if (activated) {
            oldVersion = running
            when (bootOutcome) {
                BootOutcome.ROLLBACK_AT_BOOT -> pending = false
                else -> {
                    running = newVersion
                    pending = true
                }
            }
        }
        windowOpen = false
        sessionHeader = null // a session is RAM only (the flashed bytes stay observable for the tests)
        sessionSig = null
        nextOffset = 0
        nextSeq = 0
        state = OtaState.DISABLED
        lastErr = 0
        dropLink(markPaused = false)
    }

    // The adapter restarts by itself, not on REBOOT (power cycle, watchdog, brown-out, or the v3 reset instead of a
    // sleep entry while an activated image waits)
    fun resetAdapter() = restart()

    // The link goes away (device side)
    fun dropLink(markPaused: Boolean = true) {
        if (!linkUp) return
        linkUp = false
        if (markPaused && state == OtaState.RECEIVING) state = OtaState.PAUSED
        incoming.trySend(OtaIncoming.Disconnected(8))
        onLinkDropped?.invoke()
    }

    override fun disconnect() {
        if (linkUp) {
            linkUp = false
            if (state == OtaState.RECEIVING) state = OtaState.PAUSED
        }
    }

    // The idle timeout of the device: a session that was kept PAUSED is gone (last_err as cn_ota_tick sets it)
    fun expireSession(err: Int = OtaErr.TIMEOUT_IDLE) {
        if (state == OtaState.PAUSED || state == OtaState.RECEIVING) {
            resetSession()
            lastErr = err
        }
    }

    override suspend fun writeData(data: ByteArray): Boolean {
        if (!linkUp) return false
        if (dropAllData) return true
        // The phone's stack carries at most MTU - 3 bytes in one Write Without Response: the rest is lost
        if (data.size > mtu - 3) return writeData(data.copyOf(mtu - 3)).also { writesCutByMtu++ }
        val offset = data.u32(2)
        if (offset in dropOffsets) {
            dropOffsets.remove(offset)
            return true
        }
        var bytes = data
        if (offset in corruptOffsets) {
            corruptOffsets.remove(offset)
            bytes = data.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x55).toByte() }
        }
        if (offset in swapOffsets) {
            swapOffsets.remove(offset)
            held = bytes
            return true
        }
        chunk(bytes)
        if (offset in dupOffsets) {
            dupOffsets.remove(offset)
            chunk(bytes)
        }
        held?.let {
            held = null
            chunk(it)
        }
        return true
    }

    private fun nak(err: Int) {
        if (nakSent) return
        nakSent = true
        notify(OtaNotification.nak(state.value, err, nextOffset, nextSeq))
    }

    private fun chunk(b: ByteArray) {
        if (state != OtaState.RECEIVING) return notify(OtaNotification.nak(state.value, OtaErr.BAD_STATE, nextOffset, nextSeq))
        if (b.size < 11 || b.size - OtaLimits.CHUNK_PREFIX > sessionChunkMax) return nak(OtaErr.CHUNK_LEN)
        val seq = b.u16(0)
        val offset = b.u32(2)
        val crc = b.u32(6)
        val len = b.size - OtaLimits.CHUNK_PREFIX
        if (offset + len > imageLen) {
            resetSession()
            lastErr = OtaErr.CHUNK_OVERSIZE
            return notify(OtaNotification.event(state.value, OtaErr.CHUNK_OVERSIZE, 0))
        }
        if (offset < nextOffset) return
        if (offset > nextOffset) return nak(OtaErr.CHUNK_GAP)
        if (seq != nextSeq) return nak(OtaErr.CHUNK_SEQ)
        if (OtaCommands.crc32(b, OtaLimits.CHUNK_PREFIX, len) != crc) return nak(OtaErr.CHUNK_CRC)
        flash.write(b, OtaLimits.CHUNK_PREFIX, len)
        val before = nextOffset
        nextOffset += len
        nextSeq = (nextSeq + 1) and 0xFFFF
        nakSent = false
        chunksAccepted++
        onChunk?.invoke(nextOffset)
        val crossed = nextOffset / OtaLimits.ACK_STEP > before / OtaLimits.ACK_STEP || nextOffset == imageLen
        if (crossed && nextOffset !in dropAckAt) notify(OtaNotification.ack(state.value, nextOffset, nextSeq))
        dropAckAt.remove(nextOffset)
        v12SessionCode().takeIf { it != 0 }?.let {
            if (it == OtaErr.V12_RUNNING) windowOpen = false
            resetSession()
            lastErr = it
            notify(OtaNotification.event(state.value, it, 0))
            return
        }
        busActiveAtOffset?.let {
            if (nextOffset >= it) {
                busActiveAtOffset = null
                windowOpen = false
                resetSession()
                lastErr = OtaErr.BUS_ACTIVE
                notify(OtaNotification.event(state.value, OtaErr.BUS_ACTIVE, 0))
                return
            }
        }
        val cut = cutLinkAfterOffset.firstOrNull { nextOffset >= it }
        if (cut != null) {
            cutLinkAfterOffset.remove(cut)
            dropLink()
        }
    }

    companion object {
        // cn_ota.h: CN_OTA_CHUNK_MAX, the largest chunk_max (MTU >= 247)
        const val CHUNK_MAX = 234
    }
}
