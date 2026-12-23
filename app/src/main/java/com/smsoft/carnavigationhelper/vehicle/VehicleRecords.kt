package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ble.AdapterWire

// Device Info, Status, Control and Cell Block records (sections 1.3, 1.4, 1.6, 1.7)

enum class AdapterState(val value: Int) {
    BOOT(0), LISTEN_ONLY_ASLEEP(1), CAR_AWAKE_PASSIVE(2), ACTIVE_POLLING(3),
    CHARGING_POLLING(4), ADAPTER_SLEEP(5), FAULT(6);

    val isPolling: Boolean get() = this == ACTIVE_POLLING || this == CHARGING_POLLING

    companion object {
        fun fromValue(v: Int): AdapterState? = entries.firstOrNull { it.value == v }
    }
}

enum class CarState(val value: Int) {
    UNKNOWN(0), ASLEEP(1), AWAKE_PARKED(2), READY_DRIVING(3), CHARGING_AC(4), CHARGING_DC(5), GOING_TO_SLEEP(6);

    companion object {
        fun fromValue(v: Int): CarState? = entries.firstOrNull { it.value == v }
    }
}

enum class CanLink(val value: Int) {
    OFF(0), LISTEN_NO_TRAFFIC(1), LISTEN_TRAFFIC(2), NORMAL(3), ERROR_PASSIVE(4), BUS_OFF(5), BITRATE_UNCONFIRMED(6);

    companion object {
        fun fromValue(v: Int): CanLink? = entries.firstOrNull { it.value == v }
    }
}

enum class PollProfile(val value: Int) {
    OFF(0), DASHBOARD(1), DRIVING(2), CHARGING(3);

    companion object {
        fun fromValue(v: Int): PollProfile? = entries.firstOrNull { it.value == v }
    }
}

// Status.last_error codes (section 4.8)
object ErrorCodes {
    const val NONE = 0x0000
    const val BUS_OFF = 0x0001
    const val ERROR_PASSIVE = 0x0002
    const val BITRATE_UNCONFIRMED = 0x0003
    const val UDS_TIMEOUT_BACKOFF = 0x0010
    const val NRC_BACKOFF = 0x0011
    const val WATCHDOG_RESET = 0x0020
    const val BROWNOUT_RESET = 0x0021
    const val UNDERVOLTAGE_GUARD = 0x0030
    const val TX_GATE_REJECT = 0x0040
    const val BLE_AUTH_FAILURE = 0x0050
    const val MOCK_SCENARIO_ERROR = 0x0060
    val known = setOf(
        BUS_OFF, ERROR_PASSIVE, BITRATE_UNCONFIRMED, UDS_TIMEOUT_BACKOFF, NRC_BACKOFF, WATCHDOG_RESET,
        BROWNOUT_RESET, UNDERVOLTAGE_GUARD, TX_GATE_REJECT, BLE_AUTH_FAILURE, MOCK_SCENARIO_ERROR,
    )
}

// Status, 16 bytes. Values the app does not know stay as numbers (shown as "unknown"), they never fail the parse
data class AdapterStatus(
    val adapterStateRaw: Int,
    val canLinkRaw: Int,
    val carStateRaw: Int,
    val flags: Int,
    val v12mV: Int,
    val uptimeS: Long,
    val lastError: Int,
    val pollProfileRaw: Int,
    val qualifyS: Int,
    // Byte 14 (reserved 0 before firmware 0.3.0-10r): bit 0 = LOCK_GATE, the adapter refuses and stops every CAN request (12 V low or fallen)
    val lockFlags: Int = 0,
) {
    val adapterState: AdapterState? get() = AdapterState.fromValue(adapterStateRaw)
    val canLink: CanLink? get() = CanLink.fromValue(canLinkRaw)
    val carState: CarState? get() = CarState.fromValue(carStateRaw)
    val pollProfile: PollProfile? get() = PollProfile.fromValue(pollProfileRaw)
    val txGateOpen: Boolean get() = flags and FLAG_TX_GATE != 0
    val undervoltageGuard: Boolean get() = flags and FLAG_UNDERVOLTAGE != 0
    val rateLimited: Boolean get() = flags and FLAG_RATE_LIMITED != 0
    val faultLatched: Boolean get() = flags and FLAG_FAULT != 0
    val mock: Boolean get() = flags and FLAG_MOCK != 0
    val awakeQualified: Boolean get() = flags and FLAG_AWAKE_QUALIFIED != 0
    val lockGate: Boolean get() = lockFlags and LOCK_FLAG_GATE != 0

    // The stored Wi-Fi / web page setting is off; the adapter's network is up right now
    val webOff: Boolean get() = flags and AdapterWire.STATUS_FLAG_WEB_OFF != 0
    val webApUp: Boolean get() = flags and AdapterWire.STATUS_FLAG_WEB_AP_UP != 0

    companion object {
        const val FLAG_TX_GATE = 1
        const val FLAG_UNDERVOLTAGE = 2
        const val FLAG_RATE_LIMITED = 4
        const val FLAG_FAULT = 8
        const val FLAG_MOCK = 16
        const val FLAG_AWAKE_QUALIFIED = 32
        const val LOCK_FLAG_GATE = 1
    }
}

object StatusCodec {
    // Null when shorter than 16 bytes. Longer is accepted (reserved/added bytes are ignored on receipt)
    fun parse(b: ByteArray): AdapterStatus? {
        if (b.size < VehicleProtocol.STATUS_SIZE) return null
        return AdapterStatus(
            adapterStateRaw = b.u8(0),
            canLinkRaw = b.u8(1),
            carStateRaw = b.u8(2),
            flags = b.u8(3),
            v12mV = b.u16(4),
            uptimeS = b.u32(6),
            lastError = b.u16(10),
            pollProfileRaw = b.u8(12),
            qualifyS = b.u8(13),
            lockFlags = b.u8(14),
        )
    }

    fun build(s: AdapterStatus): ByteArray = ByteWriter()
        .u8(s.adapterStateRaw).u8(s.canLinkRaw).u8(s.carStateRaw).u8(s.flags)
        .u16(s.v12mV).u32(s.uptimeS).u16(s.lastError).u8(s.pollProfileRaw).u8(s.qualifyS)
        .u8(s.lockFlags).u8(0).toByteArray()
}

data class DeviceInfo(
    val protoMajor: Int,
    val protoMinor: Int,
    val minAppProtoMinor: Int,
    val fwMajor: Int,
    val fwMinor: Int,
    val fwPatch: Int,
    val fwBuild: Int,
    val hwId: String, // 6 bytes as hex, e.g. "A1B2C3D4E5F6"
    val hwRev: Int,
    val mock: Boolean,
    val capabilities: Long,
) {
    val hasCellBlock: Boolean get() = capabilities and VehicleProtocol.CAP_CELL_BLOCK != 0L
    val hasDtcRead: Boolean get() = capabilities and VehicleProtocol.CAP_DTC_READ != 0L
    val hasBondRelease: Boolean get() = capabilities and VehicleProtocol.CAP_BOND_RELEASE != 0L
    val hasCellChunks: Boolean get() = capabilities and VehicleProtocol.CAP_CELL_CHUNKS != 0L
    val hasWebSwitch: Boolean get() = capabilities and AdapterWire.CAP_WEB_SWITCH != 0L
    val fwVersion: String get() = "$fwMajor.$fwMinor.$fwPatch+$fwBuild"
}

object DeviceInfoCodec {
    fun parse(b: ByteArray): DeviceInfo? {
        if (b.size < VehicleProtocol.DEVICE_INFO_SIZE) return null
        return DeviceInfo(
            protoMajor = b.u8(0),
            protoMinor = b.u8(1),
            minAppProtoMinor = b.u8(2),
            fwMajor = b.u8(3),
            fwMinor = b.u8(4),
            fwPatch = b.u8(5),
            fwBuild = b.u16(6),
            hwId = (8 until 14).joinToString("") { "%02X".format(b.u8(it)) },
            hwRev = b.u8(14),
            mock = b.u8(15) == 1,
            capabilities = b.u32(16),
        )
    }

    fun build(d: DeviceInfo): ByteArray {
        val w = ByteWriter().u8(d.protoMajor).u8(d.protoMinor).u8(d.minAppProtoMinor)
            .u8(d.fwMajor).u8(d.fwMinor).u8(d.fwPatch).u16(d.fwBuild)
        for (i in 0 until 6) w.u8(d.hwId.substring(i * 2, i * 2 + 2).toInt(16))
        return w.u8(d.hwRev).u8(if (d.mock) 1 else 0).u32(d.capabilities).toByteArray()
    }
}

enum class Compat { OK, MAJOR_MISMATCH, APP_UPDATE_REQUIRED, ADAPTER_UPDATE_REQUIRED }

// Section 6: a different major reads nothing else; a min_app_proto_minor above ours means "update the app"; an adapter
// minor below the one this app needs means "update the adapter" (app and adapter are always updated together)
object ProtocolCompat {
    fun check(
        info: DeviceInfo,
        appMinor: Int = VehicleProtocol.APP_MINOR,
        minAdapterMinor: Int = AdapterWire.MIN_ADAPTER_PROTO_MINOR,
    ): Compat = when {
        info.protoMajor != VehicleProtocol.MAJOR -> Compat.MAJOR_MISMATCH
        info.protoMinor < minAdapterMinor -> Compat.ADAPTER_UPDATE_REQUIRED
        appMinor < info.minAppProtoMinor -> Compat.APP_UPDATE_REQUIRED
        else -> Compat.OK
    }
}

// ATT application errors of the Control characteristic (section 1.6)
object ControlErrors {
    const val UNKNOWN_OPCODE_OR_LENGTH = AdapterWire.ERR_UNKNOWN_OPCODE_OR_LENGTH
    const val BAD_ARGUMENT = AdapterWire.ERR_BAD_ARGUMENT
    const val NOT_MOCK = AdapterWire.ERR_NOT_MOCK
    const val RATE_LIMITED = AdapterWire.ERR_RATE_LIMITED
    const val NOT_ALLOWED_NOW = AdapterWire.ERR_NOT_ALLOWED_NOW
}

// The only writes the app can make. Only these 9 opcodes exist (RequestDtc asks the adapter for a fixed read-only ReadDTCInformation, ReleaseBond makes it forget its pairing; nothing the app composes); there is no way to build a CAN, ISO-TP or UDS payload
// from the app (INV-11)
sealed class ControlCommand(val opcode: Int) {
    data class SetPollProfile(val profile: PollProfile) : ControlCommand(0x01)
    data object RequestSnapshot : ControlCommand(0x02)
    data object RequestCellBlock : ControlCommand(0x03)
    data class RequestDtc(val ecu: Int) : ControlCommand(0x04) {
        init {
            require(ecu in 0 until VehicleProtocol.DTC_ECU_COUNT) { "ecu is 0..2" }
        }
    }

    data class SetMockScenario(val scenario: Int, val speed: Int) : ControlCommand(0x10) {
        init {
            require(scenario in 0..255) { "scenario is a u8" }
            require(speed in VALID_SPEEDS) { "speed must be 1, 2, 4 or 8" }
        }
    }

    data object RequestDisconnect : ControlCommand(0x20)
    data object RequestAdapterSleep : ControlCommand(0x21)
    data object ClearFault : ControlCommand(0x22)

    // Stops the adapter's running cell check / fault code job (nothing is written to the car); the partial cells stay
    data object StopJob : ControlCommand(AdapterWire.OP_STOP_JOB)

    // The paired device releases its own bond: the adapter forgets it, ends the link and accepts a new pairing for 10 minutes
    data object ReleaseBond : ControlCommand(0x23)

    // The adapter's Wi-Fi network and web page: off / on / on until parked (reaches only the adapter's web task, never the car bus)
    data class SetWeb(val mode: Int) : ControlCommand(AdapterWire.OP_SET_WEB) {
        init {
            require(mode in 0..AdapterWire.WEB_MODE_MAX) { "mode is 0, 1 or 2" }
        }
    }

    /** True for a write that makes the adapter put a request on the car bus (a batch, a snapshot, a cell or fault code read, a fault clear). OFF, STOP_JOB and the rest never do. */
    val causesCan: Boolean
        get() = when (this) {
            is SetPollProfile -> profile != PollProfile.OFF
            RequestSnapshot, RequestCellBlock, is RequestDtc, ClearFault -> true
            else -> false
        }

    fun toBytes(): ByteArray = when (this) {
        is SetPollProfile -> byteArrayOf(opcode.toByte(), profile.value.toByte())
        is SetMockScenario -> byteArrayOf(opcode.toByte(), scenario.toByte(), speed.toByte())
        is RequestDtc -> byteArrayOf(opcode.toByte(), ecu.toByte())
        is ReleaseBond -> byteArrayOf(opcode.toByte(), RELEASE_CONFIRM.toByte())
        is SetWeb -> byteArrayOf(opcode.toByte(), mode.toByte())
        else -> byteArrayOf(opcode.toByte())
    }

    companion object {
        val VALID_SPEEDS = setOf(1, 2, 4, 8)

        // The second byte of ReleaseBond: never sent by accident
        const val RELEASE_CONFIRM = 0xA5

        // The ATT error the adapter answers for bytes that do not parse: 0x81 when opcode and length are right but an
        // argument is not, 0x80 for an unknown opcode or a wrong length
        fun errorFor(b: ByteArray): Int {
            val len = if (b.isEmpty()) null else when (b.u8(0)) {
                0x01, 0x04, 0x23, AdapterWire.OP_SET_WEB -> 2
                0x02, 0x03, AdapterWire.OP_STOP_JOB, 0x20, 0x21, 0x22 -> 1
                0x10 -> 3
                else -> null
            }
            return if (len != null && b.size == len) ControlErrors.BAD_ARGUMENT else ControlErrors.UNKNOWN_OPCODE_OR_LENGTH
        }

        // Strict parse, as the adapter does it: any other opcode, wrong length or bad argument gives null
        fun parse(b: ByteArray): ControlCommand? {
            if (b.isEmpty()) return null
            return when (b.u8(0)) {
                0x01 -> if (b.size == 2) PollProfile.fromValue(b.u8(1))?.let { SetPollProfile(it) } else null
                0x02 -> if (b.size == 1) RequestSnapshot else null
                0x03 -> if (b.size == 1) RequestCellBlock else null
                0x04 -> if (b.size == 2 && b.u8(1) < VehicleProtocol.DTC_ECU_COUNT) RequestDtc(b.u8(1)) else null
                0x10 -> if (b.size == 3 && b.u8(2) in VALID_SPEEDS) SetMockScenario(b.u8(1), b.u8(2)) else null
                AdapterWire.OP_STOP_JOB -> if (b.size == 1) StopJob else null
                0x20 -> if (b.size == 1) RequestDisconnect else null
                0x21 -> if (b.size == 1) RequestAdapterSleep else null
                0x22 -> if (b.size == 1) ClearFault else null
                0x23 -> if (b.size == 2 && b.u8(1) == RELEASE_CONFIRM) ReleaseBond else null
                AdapterWire.OP_SET_WEB ->
                    if (b.size == AdapterWire.SET_WEB_LENGTH && b.u8(1) <= AdapterWire.WEB_MODE_MAX) SetWeb(b.u8(1)) else null
                else -> null
            }
        }
    }
}

// One fault code of a DTC read: 3 code bytes (opaque, shown as hex) + the ISO 14229 status byte
data class DtcRecord(val code: String, val status: Int) {
    val testFailed: Boolean get() = status and 0x01 != 0
    val pending: Boolean get() = status and 0x04 != 0
    val confirmed: Boolean get() = status and 0x08 != 0
    val sinceClear: Boolean get() = status and 0x20 != 0
    val warning: Boolean get() = status and 0x80 != 0
    /** Failing now (testFailed, bit 0). */
    val active: Boolean get() = testFailed
}

// The one answer to a DTC request: ok with the records, or failed with the raw UDS negative response (0 = timeout / link drop)
// [seq] numbers the answers of the link (0 = as parsed): two reads of the same unit with the same codes are still two answers
data class DtcResult(val ecu: Int, val ok: Boolean, val nrc: Int, val records: List<DtcRecord>, val seq: Long = 0L)

object DtcCodec {
    // Success [ecu, 0, 0x59, 0x02, 0x0C, (3 code bytes + status)*], failure [ecu, 1, nrc]. Null for anything else
    fun parse(b: ByteArray): DtcResult? {
        if (b.size < 3) return null
        val ecu = b.u8(0)
        if (ecu >= VehicleProtocol.DTC_ECU_COUNT) return null
        when (b.u8(1)) {
            1 -> return if (b.size == 3) DtcResult(ecu, false, b.u8(2), emptyList()) else null
            0 -> Unit
            else -> return null
        }
        if (b.size < 5 || b.u8(2) != 0x59 || b.u8(3) != 0x02) return null
        val body = b.size - 5 // after the 0x59 0x02 0x0C header (the mask byte)
        if (body % 4 != 0) return null
        val records = (0 until body / 4).map { i ->
            val o = 5 + i * 4
            DtcRecord("%02X%02X%02X".format(b.u8(o), b.u8(o + 1), b.u8(o + 2)), b.u8(o + 3))
        }
        return DtcResult(ecu, true, 0, records)
    }
}

// One Cell Block page: header 8 bytes (proto_major, page, page_count, cell_count, t_ms) + 16 x u16 mV, 0xFFFF = not read
data class CellBlockPage(
    val protoMajor: Int,
    val page: Int,
    val pageCount: Int,
    val cellCount: Int,
    val tMs: Long,
    val cellMv: List<Int?>, // always CELLS_PER_PAGE entries, null = not read
    // Trailer of a firmware with CAP_CELL_CHUNKS (null = a 40-byte page): cells attempted in this pass, and whether the pass is complete
    val attempted: Int? = null,
    val passComplete: Boolean = false,
)

object CellBlockCodec {
    // Null when shorter than a full page or the major differs. A page of 42 bytes or more carries the progress trailer
    fun parse(b: ByteArray): CellBlockPage? {
        if (b.size < VehicleProtocol.CELL_PAGE_SIZE) return null
        if (b.u8(0) != VehicleProtocol.MAJOR) return null
        val hasTrailer = b.size >= VehicleProtocol.CELL_PAGE_SIZE + VehicleProtocol.CELL_PAGE_TRAILER_SIZE
        return CellBlockPage(
            protoMajor = b.u8(0),
            page = b.u8(1),
            pageCount = b.u8(2),
            cellCount = b.u8(3),
            tMs = b.u32(4),
            cellMv = (0 until VehicleProtocol.CELLS_PER_PAGE).map {
                b.u16(VehicleProtocol.CELL_PAGE_HEADER_SIZE + 2 * it).takeIf { v -> v != 0xFFFF }
            },
            attempted = if (hasTrailer) b.u8(VehicleProtocol.CELL_PAGE_SIZE) else null,
            passComplete = hasTrailer && (b.u8(VehicleProtocol.CELL_PAGE_SIZE + 1) and 1) != 0,
        )
    }

    fun build(p: CellBlockPage): ByteArray {
        val w = ByteWriter().u8(p.protoMajor).u8(p.page).u8(p.pageCount).u8(p.cellCount).u32(p.tMs)
        for (i in 0 until VehicleProtocol.CELLS_PER_PAGE) w.u16(p.cellMv.getOrNull(i) ?: 0xFFFF)
        if (p.attempted != null) w.u8(p.attempted).u8(if (p.passComplete) 1 else 0)
        return w.toByteArray()
    }

    // The cells of a whole block split into pages (what the adapter sends after REQUEST_CELL_BLOCK).
    // [attempted] non-null adds the progress trailer to every page, as the firmware does with CAP_CELL_CHUNKS
    fun buildPages(cellMv: List<Int?>, tMs: Long, attempted: Int? = null, passComplete: Boolean = false): List<ByteArray> {
        val pageCount = (cellMv.size + VehicleProtocol.CELLS_PER_PAGE - 1) / VehicleProtocol.CELLS_PER_PAGE
        return (0 until pageCount).map { page ->
            val from = page * VehicleProtocol.CELLS_PER_PAGE
            val chunk = cellMv.subList(from, minOf(cellMv.size, from + VehicleProtocol.CELLS_PER_PAGE))
            build(CellBlockPage(VehicleProtocol.MAJOR, page, pageCount, cellMv.size, tMs, chunk, attempted, passComplete))
        }
    }
}

// A complete cell block. null = cell not read
// [attempted] / [complete] come from the trailer of a chunked check; a block without a trailer is complete as it is
data class CellBlock(
    val cellMv: List<Int?>,
    val tMs: Long,
    val receivedAtMs: Long,
    val attempted: Int? = null,
    val complete: Boolean = true,
) {
    val minMv: Int? get() = cellMv.filterNotNull().minOrNull()
    val maxMv: Int? get() = cellMv.filterNotNull().maxOrNull()
    val deltaMv: Int? get() = if (minMv != null && maxMv != null) maxMv!! - minMv!! else null
}

sealed interface CellBlockResult {
    data class Progress(val received: Int, val total: Int) : CellBlockResult
    data class Complete(val block: CellBlock) : CellBlockResult
    data object Rejected : CellBlockResult
}

// Collects the pages of one block (notifications arrive in order, but a lost or repeated page is handled).
// Rules where the spec is silent: a page with a different page_count/cell_count/t_ms than the block in progress starts
// a new block (the old half is dropped); a repeated page overwrites the earlier copy; the block is complete when every
// page index has arrived; cell_count cuts the padding of the last page; a page set that cannot hold cell_count cells is
// rejected.
class CellBlockAssembler {
    private var pageCount = 0
    private var cellCount = 0
    private var tMs = 0L
    private val pages = HashMap<Int, List<Int?>>()
    private var attempted: Int? = null
    private var passComplete = false

    val inProgress: Boolean get() = pages.isNotEmpty()

    fun reset() {
        pages.clear()
        pageCount = 0
    }

    fun accept(bytes: ByteArray, nowMs: Long): CellBlockResult {
        val p = CellBlockCodec.parse(bytes) ?: return CellBlockResult.Rejected
        if (p.pageCount == 0 || p.pageCount > MAX_PAGES || p.page >= p.pageCount) return CellBlockResult.Rejected
        if (p.cellCount > p.pageCount * VehicleProtocol.CELLS_PER_PAGE ||
            p.cellCount <= (p.pageCount - 1) * VehicleProtocol.CELLS_PER_PAGE
        ) {
            return CellBlockResult.Rejected
        }
        // (a chunk of a check repeats t_ms and the cell count, but its trailer differs: pages of two chunks are never mixed)
        if (pages.isNotEmpty() &&
            (p.pageCount != pageCount || p.cellCount != cellCount || p.tMs != tMs || p.attempted != attempted)
        ) {
            pages.clear()
        }
        pageCount = p.pageCount
        cellCount = p.cellCount
        tMs = p.tMs
        pages[p.page] = p.cellMv
        // The trailer is the same on every page of a block
        attempted = p.attempted
        passComplete = p.passComplete
        if (pages.size < pageCount) return CellBlockResult.Progress(pages.size, pageCount)
        val cells = (0 until pageCount).flatMap { pages.getValue(it) }.take(cellCount)
        val block = CellBlock(cells, tMs, nowMs, attempted, attempted == null || passComplete)
        pages.clear()
        return CellBlockResult.Complete(block)
    }

    companion object {
        // 16 pages x 16 cells = 256 cells, the most a u8 cell_count can describe
        const val MAX_PAGES = 16
    }
}
