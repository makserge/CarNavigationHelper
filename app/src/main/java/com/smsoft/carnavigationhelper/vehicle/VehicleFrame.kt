package com.smsoft.carnavigationhelper.vehicle

enum class QualityState(val bits: Int) {
    VALID(0), STALE(1), INVALID(2), NOT_AVAILABLE(3);

    companion object {
        fun fromBits(b: Int): QualityState = entries.first { it.bits == (b and 3) }
    }
}

enum class QualitySource(val bits: Int) {
    PASSIVE(0), UDS(1), DERIVED(2), MOCK(3);

    companion object {
        fun fromBits(b: Int): QualitySource = entries.first { it.bits == (b and 3) }
    }
}

// Quality byte of a record: b0-1 state, b2-3 source, b4-7 reserved (sent as 0, ignored on receipt)
data class Quality(val state: QualityState, val source: QualitySource) {
    fun toByte(): Int = state.bits or (source.bits shl 2)

    companion object {
        fun fromByte(b: Int) = Quality(QualityState.fromBits(b), QualitySource.fromBits(b shr 2))
    }
}

// A decoded signal record. raw is signed for S16 signals. ageDeciSec is the wire value (100 ms units, 0xFFFF = unknown)
data class SignalRecord(
    val id: Int,
    val quality: Quality,
    val ageDeciSec: Int,
    val raw: Long,
) {
    val def: SignalDef? get() = SignalCatalogue.byId(id)

    // A number only for a value that may be displayed. INVALID carries the raw value for debugging and NOT_AVAILABLE
    // (or the reserved raw value) carries nothing: those never become a number (section 2 rules)
    val physical: Double?
        get() {
            val d = def ?: return null
            return when {
                quality.state == QualityState.INVALID || quality.state == QualityState.NOT_AVAILABLE -> null
                raw == d.type.notAvailable -> null
                else -> d.toPhysical(raw)
            }
        }

    val ageMs: Long?
        get() = if (ageDeciSec == VehicleProtocol.AGE_UNKNOWN) null else ageDeciSec * VehicleProtocol.AGE_UNIT_MS

    companion object {
        // Builds a record from a physical value (null = not available). ageMs null = unknown age
        fun of(def: SignalDef, physical: Double?, state: QualityState, source: QualitySource, ageMs: Long?): SignalRecord {
            val raw = if (physical == null) def.type.notAvailable else def.toRaw(physical)
            val age = if (ageMs == null) VehicleProtocol.AGE_UNKNOWN
            else (ageMs / VehicleProtocol.AGE_UNIT_MS).coerceIn(0, 0xFFFE).toInt()
            val q = Quality(if (physical == null) QualityState.NOT_AVAILABLE else state, source)
            return SignalRecord(def.id, q, age, raw)
        }
    }
}

data class FrameHeader(val protoMajor: Int, val flags: Int, val seq: Int, val tMs: Long) {
    val snapshot: Boolean get() = flags and FLAG_SNAPSHOT != 0
    val moreFollows: Boolean get() = flags and FLAG_MORE != 0
    val mock: Boolean get() = flags and FLAG_MOCK != 0

    companion object {
        const val FLAG_SNAPSHOT = 1
        const val FLAG_MORE = 2
        const val FLAG_MOCK = 4
    }
}

data class VehicleFrame(val header: FrameHeader, val records: List<SignalRecord>, val skippedRecords: Int = 0)

enum class RejectReason { TOO_SHORT, MAJOR_MISMATCH, MALFORMED_RECORD }

sealed interface FrameParseResult {
    data class Ok(val frame: VehicleFrame) : FrameParseResult
    data class Rejected(val reason: RejectReason) : FrameParseResult
}

// Vehicle Data frame (section 1.5): 8 byte header, then records until the end of the notification.
// Decisions on points the spec leaves open:
// - a record whose len runs past the end of the notification (or a header cut short) means a corrupt frame, and the
//   whole frame is rejected, so a half-understood frame never feeds the dashboard;
// - a record with an unknown id (also 0x00 and 0xF0-0xFF) is skipped by len and counted, never an error;
// - a known id whose len is not the size of its type is skipped as well (cannot be decoded, never guessed).
object VehicleFrameCodec {
    fun parse(b: ByteArray): FrameParseResult {
        if (b.size < VehicleProtocol.FRAME_HEADER_SIZE) return FrameParseResult.Rejected(RejectReason.TOO_SHORT)
        val major = b.u8(0)
        if (major != VehicleProtocol.MAJOR) return FrameParseResult.Rejected(RejectReason.MAJOR_MISMATCH)
        val header = FrameHeader(major, b.u8(1), b.u16(2), b.u32(4))
        val records = ArrayList<SignalRecord>()
        var skipped = 0
        var off = VehicleProtocol.FRAME_HEADER_SIZE
        while (off < b.size) {
            if (b.size - off < VehicleProtocol.RECORD_HEADER_SIZE) {
                return FrameParseResult.Rejected(RejectReason.MALFORMED_RECORD)
            }
            val id = b.u8(off)
            val len = b.u8(off + 1)
            if (off + VehicleProtocol.RECORD_HEADER_SIZE + len > b.size) {
                return FrameParseResult.Rejected(RejectReason.MALFORMED_RECORD)
            }
            val def = if (id == 0 || id >= 0xF0) null else SignalCatalogue.byId(id)
            if (def == null || def.type.size != len) {
                skipped++
            } else {
                records += SignalRecord(
                    id = id,
                    quality = Quality.fromByte(b.u8(off + 2)),
                    ageDeciSec = b.u16(off + 3),
                    raw = def.type.decode(b, off + VehicleProtocol.RECORD_HEADER_SIZE),
                )
            }
            off += VehicleProtocol.RECORD_HEADER_SIZE + len
        }
        return FrameParseResult.Ok(VehicleFrame(header, records, skipped))
    }

    fun build(frame: VehicleFrame): ByteArray {
        val w = ByteWriter()
        w.u8(frame.header.protoMajor).u8(frame.header.flags).u16(frame.header.seq).u32(frame.header.tMs)
        for (r in frame.records) {
            val def = requireNotNull(r.def) { "unknown signal id ${r.id}" }
            w.u8(r.id).u8(def.type.size).u8(r.quality.toByte()).u16(r.ageDeciSec)
            def.type.encode(w, r.raw)
        }
        return w.toByteArray()
    }

    // Packs records into frames of at most maxLen bytes (MTU - 3). All frames but the last carry "more follows",
    // seq counts up from startSeq (wraps at 16 bit). No record is split over two frames
    fun buildBatch(
        startSeq: Int,
        tMs: Long,
        baseFlags: Int,
        records: List<SignalRecord>,
        maxLen: Int = VehicleProtocol.REQUESTED_MTU - 3,
    ): List<ByteArray> {
        val groups = ArrayList<MutableList<SignalRecord>>()
        var size = Int.MAX_VALUE
        for (r in records) {
            val rs = VehicleProtocol.RECORD_HEADER_SIZE + (r.def?.type?.size ?: error("unknown signal id ${r.id}"))
            require(VehicleProtocol.FRAME_HEADER_SIZE + rs <= maxLen) { "maxLen too small for one record" }
            if (groups.isEmpty() || size + rs > maxLen) {
                groups += ArrayList<SignalRecord>()
                size = VehicleProtocol.FRAME_HEADER_SIZE
            }
            groups.last() += r
            size += rs
        }
        if (groups.isEmpty()) groups += ArrayList<SignalRecord>()
        return groups.mapIndexed { i, g ->
            val flags = baseFlags or (if (i < groups.size - 1) FrameHeader.FLAG_MORE else 0)
            build(VehicleFrame(FrameHeader(VehicleProtocol.MAJOR, flags, (startSeq + i) and 0xFFFF, tMs), g))
        }
    }
}
