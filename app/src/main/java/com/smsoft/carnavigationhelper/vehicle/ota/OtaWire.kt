package com.smsoft.carnavigationhelper.vehicle.ota

import com.smsoft.carnavigationhelper.vehicle.ByteWriter
import com.smsoft.carnavigationhelper.vehicle.u16
import com.smsoft.carnavigationhelper.vehicle.u32
import com.smsoft.carnavigationhelper.vehicle.u8
import java.util.zip.CRC32

// Bytes of the OTA protocol (OTA_PROTOCOL.md CONTRACT v3, sections 3 to 8; v2 added next_seq to Info / STATUS bytes
// 26..27, a v1 device sends 0 there; v3 changed no byte layout, only refusal rules). Pure Kotlin, unit-tested.
object OtaUuids {
    const val SERVICE = "7d3a0010-5c2e-4b91-a6f4-2e8d19c0b7e3"
    const val CONTROL = "7d3a0011-5c2e-4b91-a6f4-2e8d19c0b7e3"
    const val DATA = "7d3a0012-5c2e-4b91-a6f4-2e8d19c0b7e3"
    const val INFO = "7d3a0013-5c2e-4b91-a6f4-2e8d19c0b7e3"
}

object OtaOp {
    const val BEGIN = 0x01
    const val STATUS = 0x02
    const val ABORT = 0x03
    const val FINISH = 0x04
    const val REBOOT = 0x05
}

object OtaLimits {
    // BEGIN is 193 bytes: needs ATT MTU 196 (BEGIN is refused with 0x0108 below it)
    const val MIN_MTU = 196
    const val REQUESTED_MTU = 247
    const val CHUNK_PREFIX = 10
    const val MAX_CHUNK = 234
    const val ACK_STEP = 4096
    const val DEFAULT_WINDOW = 8192

    // The 29-byte STATUS notification needs this ATT MTU; below it a v3 device answers STATUS with RESP 0x0108
    const val STATUS_MIN_MTU = 32

    // Largest OTA Data write (section 3.1: longer writes are refused with ATT 0x0D)
    const val MAX_DATA_WRITE = 244

    // The chunk payload that fits one Write Without Response at this ATT MTU: min(MTU - 3, 244) - 10. A v3 device
    // reports exactly this for the MTU of its BEGIN connection; a v2 device reported 234 whatever the MTU, so the client
    // keeps clamping the reported value with its own MTU
    fun chunkMax(mtu: Int): Int = minOf(mtu - 3, MAX_DATA_WRITE) - CHUNK_PREFIX

    // The MTU exchange answered with an error status (typically a second exchange on a link that has one already):
    // the link is still used when the MTU in force is known and big enough for BEGIN, and the error is no auth failure
    fun mtuUsableAfterFailedExchange(currentMtu: Int, authFailure: Boolean): Boolean = !authFailure && currentMtu >= MIN_MTU

    // The chunk size the client uses: the device's chunk_max, never more than fits the negotiated MTU. 0 = nothing fits
    fun effectiveChunk(reported: Int, mtu: Int): Int = minOf(reported, chunkMax(mtu), MAX_CHUNK).coerceAtLeast(0)
}

// State of the device (section 6)
enum class OtaState(val value: Int) {
    DISABLED(0), IDLE(1), RECEIVING(2), PAUSED(3), VERIFYING(4), READY(5);

    companion object {
        fun fromValue(v: Int): OtaState? = entries.firstOrNull { it.value == v }
    }
}

// Error codes (section 9)
object OtaErr {
    const val OK = 0x0000
    const val WINDOW_CLOSED = 0x0101
    const val LINK_NOT_SECURE = 0x0102
    const val BUS_ACTIVE = 0x0103
    const val V12_RUNNING = 0x0104
    const val V12_LOW = 0x0105
    const val BUSY = 0x0106
    const val NO_KEYS = 0x0107
    const val BAD_LENGTH = 0x0108
    const val HDR_MAGIC = 0x0110
    const val HDR_FORMAT = 0x0111
    const val HDR_BOARD = 0x0112
    const val HDR_SIZE = 0x0113
    const val HDR_FIELDS = 0x0114
    const val TX_ENABLED = 0x0115
    const val MOCK_MISMATCH = 0x0116 // contract v3.2: a mock image on a real adapter or the reverse
    const val DOWNGRADE = 0x0117
    const val KEY_UNKNOWN = 0x0118
    const val SIGNATURE = 0x0119
    const val CHUNK_GAP = 0x0120
    const val CHUNK_CRC = 0x0121
    const val CHUNK_SEQ = 0x0122
    const val CHUNK_OVERSIZE = 0x0123
    const val CHUNK_LEN = 0x0124
    const val INCOMPLETE = 0x0130
    const val HASH = 0x0131
    const val FWINFO = 0x0132
    const val FLASH = 0x0133
    const val TIMEOUT_IDLE = 0x0140
    const val TIMEOUT_TOTAL = 0x0141
    const val ABORTED = 0x0142
    const val BAD_OPCODE = 0x0150
    const val BAD_STATE = 0x0151

    // CONTRACT v3: the session interlocks that FINISH and REBOOT check (window, V12 running, V12 unusable, bus / car).
    // A FINISH refused with one of them keeps the session RECEIVING (nothing finalised or activated), a REBOOT refused
    // with one of them keeps the image READY (activated, not restarted)
    fun isInterlock(err: Int): Boolean = err == WINDOW_CLOSED || err == V12_RUNNING || err == V12_LOW || err == BUS_ACTIVE

    // Errors of a chunk that the phone cures by sending again from the device's offset
    fun isRecoverableChunk(err: Int): Boolean = err == CHUNK_GAP || err == CHUNK_CRC || err == CHUNK_SEQ
}

// OTA Info record, 28 bytes (section 4.1)
data class OtaInfo(
    val infoVersion: Int,
    val flags: Int,
    val stateRaw: Int,
    val lastErr: Int,
    val windowLeftS: Int,
    val boardId: Long,
    val runningVersion: Long,
    val minVersion: Long,
    val nextOffset: Long,
    val keySlot0: Int,
    val keySlot1: Int,
    // CONTRACT v2: the sequence number expected for the chunk at nextOffset. A v1 device sends 0 here
    val nextSeq: Int = 0,
) {
    val state: OtaState? get() = OtaState.fromValue(stateRaw)
    val windowOpen: Boolean get() = flags and FLAG_WINDOW_OPEN != 0
    val session: Boolean get() = flags and FLAG_SESSION != 0
    val pendingVerify: Boolean get() = flags and FLAG_PENDING_VERIFY != 0
    val keys: Boolean get() = flags and FLAG_KEYS != 0
    val interlockOk: Boolean get() = flags and FLAG_INTERLOCK_OK != 0
    val mock: Boolean get() = flags and FLAG_MOCK != 0

    // A package needs fw_version above both the running version and the anti-rollback floor
    val minAcceptable: Long get() = maxOf(runningVersion, minVersion)

    // The sequence number for the chunk at nextOffset when the record tells it (CONTRACT v2), null for a v1 device
    // (bytes 26..27 are 0 there). seq counts chunks from 0, so a v2 device reports 0 only at offset 0 (1 MiB in chunks of
    // at least 183 bytes is under 6000 chunks: the u16 never wraps)
    val knownNextSeq: Int? get() = when {
        nextOffset == 0L -> 0
        nextSeq != 0 -> nextSeq
        else -> null
    }

    companion object {
        const val SIZE = 28
        const val FLAG_WINDOW_OPEN = 1
        const val FLAG_SESSION = 2
        const val FLAG_PENDING_VERIFY = 4
        const val FLAG_KEYS = 8
        const val FLAG_INTERLOCK_OK = 16
        const val FLAG_MOCK = 32

        // Null when shorter than 28 bytes or info_version is not 1
        fun parse(b: ByteArray): OtaInfo? {
            if (b.size < SIZE || b.u8(0) != 1) return null
            return OtaInfo(
                infoVersion = b.u8(0), flags = b.u8(1), stateRaw = b.u8(2), lastErr = b.u16(4), windowLeftS = b.u16(6),
                boardId = b.u32(8), runningVersion = b.u32(12), minVersion = b.u32(16), nextOffset = b.u32(20),
                keySlot0 = b.u8(24), keySlot1 = b.u8(25), nextSeq = b.u16(26),
            )
        }

        fun build(i: OtaInfo): ByteArray = ByteWriter()
            .u8(i.infoVersion).u8(i.flags).u8(i.stateRaw).u8(0).u16(i.lastErr).u16(i.windowLeftS)
            .u32(i.boardId).u32(i.runningVersion).u32(i.minVersion).u32(i.nextOffset)
            .u8(i.keySlot0).u8(i.keySlot1).u16(i.nextSeq).toByteArray()
    }
}

// Notifications of OTA Control (section 4)
sealed interface OtaNotification {
    data class Resp(
        val op: Int, val err: Int, val stateRaw: Int, val flags: Int, val nextOffset: Long, val nextSeq: Int,
        val chunkMax: Int, val windowBytes: Int,
    ) : OtaNotification

    data class Ack(val stateRaw: Int, val nextOffset: Long, val nextSeq: Int) : OtaNotification
    data class Nak(val stateRaw: Int, val err: Int, val nextOffset: Long, val nextSeq: Int) : OtaNotification
    data class Status(val info: OtaInfo) : OtaNotification
    data class Event(val stateRaw: Int, val err: Int, val nextOffset: Long) : OtaNotification

    companion object {
        const val RESP = 0x81
        const val ACK = 0x82
        const val NAK = 0x83
        const val STATUS = 0x84
        const val EVENT = 0x85

        // Null for an unknown type or a wrong length (ignored by the client)
        fun parse(b: ByteArray): OtaNotification? {
            if (b.isEmpty()) return null
            return when (b.u8(0)) {
                RESP -> if (b.size < 16) null else Resp(b.u8(1), b.u16(2), b.u8(4), b.u8(5), b.u32(6), b.u16(10), b.u16(12), b.u16(14))
                ACK -> if (b.size < 8) null else Ack(b.u8(1), b.u32(2), b.u16(6))
                NAK -> if (b.size < 10) null else Nak(b.u8(1), b.u16(2), b.u32(4), b.u16(8))
                STATUS -> if (b.size < 29) null else OtaInfo.parse(b.copyOfRange(1, 29))?.let { Status(it) }
                EVENT -> if (b.size < 8) null else Event(b.u8(1), b.u16(2), b.u32(4))
                else -> null
            }
        }

        // Builders: the device side (used by the test fake)
        fun resp(op: Int, err: Int, state: Int, flags: Int, nextOffset: Long, nextSeq: Int, chunkMax: Int, window: Int): ByteArray =
            ByteWriter().u8(RESP).u8(op).u16(err).u8(state).u8(flags).u32(nextOffset).u16(nextSeq).u16(chunkMax).u16(window).toByteArray()

        fun ack(state: Int, nextOffset: Long, nextSeq: Int): ByteArray =
            ByteWriter().u8(ACK).u8(state).u32(nextOffset).u16(nextSeq).toByteArray()

        fun nak(state: Int, err: Int, nextOffset: Long, nextSeq: Int): ByteArray =
            ByteWriter().u8(NAK).u8(state).u16(err).u32(nextOffset).u16(nextSeq).toByteArray()

        fun status(info: OtaInfo): ByteArray = byteArrayOf(STATUS.toByte()) + OtaInfo.build(info)

        fun event(state: Int, err: Int, nextOffset: Long): ByteArray =
            ByteWriter().u8(EVENT).u8(state).u16(err).u32(nextOffset).toByteArray()
    }
}

// Commands and chunks (sections 5 and 8)
object OtaCommands {
    val STATUS = byteArrayOf(OtaOp.STATUS.toByte())
    val ABORT = byteArrayOf(OtaOp.ABORT.toByte())
    val FINISH = byteArrayOf(OtaOp.FINISH.toByte())
    val REBOOT = byteArrayOf(OtaOp.REBOOT.toByte())

    // IEEE 802.3 CRC-32 (zlib) over the payload
    fun crc32(data: ByteArray, from: Int = 0, len: Int = data.size - from): Long {
        val c = CRC32()
        c.update(data, from, len)
        return c.value
    }

    // seq u16 | offset u32 | crc32 u32 | payload
    fun chunk(seq: Int, offset: Long, image: ByteArray, len: Int): ByteArray {
        val w = ByteWriter().u16(seq and 0xFFFF).u32(offset).u32(crc32(image, offset.toInt(), len))
        return w.bytes(image.copyOfRange(offset.toInt(), offset.toInt() + len)).toByteArray()
    }
}

// What the app tells the user about a failed or refused OTA step. Each has a text in strings_ota.xml
enum class OtaProblem {
    // Device refusals (the code of the contract comes with it)
    WINDOW_CLOSED, LINK_NOT_SECURE, BUS_ACTIVE, V12_RUNNING, V12_LOW, BUSY, NO_KEYS,
    PACKAGE_REJECTED, // header rules of the adapter (magic, format, size, fields)
    BOARD_MISMATCH, TX_ENABLED, MOCK_MISMATCH, NOT_NEWER, KEY_UNKNOWN, SIGNATURE,
    TRANSFER_ERROR, HASH, FWINFO, FLASH, TIMEOUT_IDLE, TIMEOUT_TOTAL, DEVICE_ABORTED, BAD_STATE, DEVICE_ERROR,

    // The app's side
    NOT_PAIRED, BLUETOOTH_OFF, PERMISSION_MISSING, CONNECT_FAILED, SERVICE_MISSING, MTU_TOO_SMALL, LINK_LOST,
    NO_RESPONSE, PROTOCOL_ERROR, NOT_CONFIRMED, INTERLOCK, PACKAGE_UNREADABLE,
    CAR_ACTIVE, // the vehicle signals say the car drives or charges (checked again by the worker before BEGIN)
    INTERRUPTED, // the run was stopped by the system or the app was killed: never restarted without the user
    CANCELLED, // cancelled after FINISH was sent: whether the new image was activated could not be read
    CHUNK_SIZE, // the adapter refused the data packet size (NAK 0x0124) again after the client made them smaller
    OTHER_VERSION; // after FINISH the adapter runs neither the old nor the new version (code = that version)

    companion object {
        fun fromCode(code: Int): OtaProblem = when (code) {
            OtaErr.WINDOW_CLOSED -> WINDOW_CLOSED
            OtaErr.LINK_NOT_SECURE -> LINK_NOT_SECURE
            OtaErr.BUS_ACTIVE -> BUS_ACTIVE
            OtaErr.V12_RUNNING -> V12_RUNNING
            OtaErr.V12_LOW -> V12_LOW
            OtaErr.BUSY -> BUSY
            OtaErr.NO_KEYS -> NO_KEYS
            OtaErr.BAD_LENGTH -> MTU_TOO_SMALL
            OtaErr.HDR_MAGIC, OtaErr.HDR_FORMAT, OtaErr.HDR_SIZE, OtaErr.HDR_FIELDS -> PACKAGE_REJECTED
            OtaErr.HDR_BOARD -> BOARD_MISMATCH
            OtaErr.TX_ENABLED -> TX_ENABLED
            OtaErr.MOCK_MISMATCH -> MOCK_MISMATCH
            OtaErr.DOWNGRADE -> NOT_NEWER
            OtaErr.KEY_UNKNOWN -> KEY_UNKNOWN
            OtaErr.SIGNATURE -> SIGNATURE
            OtaErr.CHUNK_GAP, OtaErr.CHUNK_CRC, OtaErr.CHUNK_SEQ, OtaErr.CHUNK_OVERSIZE, OtaErr.INCOMPLETE -> TRANSFER_ERROR
            OtaErr.CHUNK_LEN -> CHUNK_SIZE
            OtaErr.HASH -> HASH
            OtaErr.FWINFO -> FWINFO
            OtaErr.FLASH -> FLASH
            OtaErr.TIMEOUT_IDLE -> TIMEOUT_IDLE
            OtaErr.TIMEOUT_TOTAL -> TIMEOUT_TOTAL
            OtaErr.ABORTED -> DEVICE_ABORTED
            OtaErr.BAD_STATE -> BAD_STATE
            else -> DEVICE_ERROR
        }
    }
}
