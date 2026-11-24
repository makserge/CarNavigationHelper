package com.smsoft.carnavigationhelper.vehicle

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

// Monotonic milliseconds. Injected so that tests and the mock run on a fake clock (SystemClock.elapsedRealtime in the app)
fun interface VehicleClock {
    fun nowMs(): Long
}

enum class Freshness { FRESH, STALE, INVALID, UNAVAILABLE }

// The last record of one signal as the app holds it, with the app clock time it arrived at.
// A VALID value is FRESH only while (age on the wire + time since it arrived) <= 3 x the signal's interval (INV-12).
// A stale value is never shown as live, an INVALID or NOT_AVAILABLE one is never shown as a number.
data class SignalState(
    val id: Int,
    val state: QualityState,
    val source: QualitySource,
    val raw: Long,
    val physical: Double?,
    val ageAtReceiveMs: Long?, // null = unknown ("older than 109 min or never")
    val receivedAtMs: Long,
    val mockFrame: Boolean = false,
    // Set when the link was lost after this record arrived: nothing is known about it any more
    val linkLost: Boolean = false,
) {
    val def: SignalDef? get() = SignalCatalogue.byId(id)
    val isMock: Boolean get() = source == QualitySource.MOCK || mockFrame

    // Age of the value now, null when unknown
    fun ageMs(nowMs: Long): Long? = ageAtReceiveMs?.let { it + maxOf(0L, nowMs - receivedAtMs) }

    fun freshness(nowMs: Long, profile: PollProfile?): Freshness {
        val d = def ?: return Freshness.UNAVAILABLE
        return when (state) {
            QualityState.NOT_AVAILABLE -> Freshness.UNAVAILABLE
            QualityState.INVALID -> Freshness.INVALID
            else -> when {
                physical == null -> Freshness.UNAVAILABLE
                state == QualityState.STALE || linkLost -> Freshness.STALE
                else -> {
                    val age = ageMs(nowMs)
                    if (age == null || age > d.staleAfterMs(profile)) Freshness.STALE else Freshness.FRESH
                }
            }
        }
    }
}

sealed interface CellBlockState {
    data object Idle : CellBlockState
    data class Loading(val received: Int, val total: Int) : CellBlockState
    data class Ready(val block: CellBlock) : CellBlockState
    data object Failed : CellBlockState
}

// What both links (mock and BLE) feed with raw notification bytes. The decoder is the same code on every mock run, as
// section 5.4 asks. Thread-safe: updates are atomic flow updates, counters are volatile.
class VehicleDataStore(private val clock: VehicleClock) {
    private val _signals = MutableStateFlow<Map<Int, SignalState>>(emptyMap())
    private val _status = MutableStateFlow<AdapterStatus?>(null)
    private val _deviceInfo = MutableStateFlow<DeviceInfo?>(null)
    private val _cellBlock = MutableStateFlow<CellBlockState>(CellBlockState.Idle)
    private val _mockSeen = MutableStateFlow(false)
    private val assembler = CellBlockAssembler()
    private val lock = Any()

    @Volatile
    private var lastSeq = -1

    @Volatile
    var lostFrames: Long = 0
        private set

    @Volatile
    var rejectedFrames: Long = 0
        private set

    val signals: StateFlow<Map<Int, SignalState>> = _signals.asStateFlow()
    val status: StateFlow<AdapterStatus?> = _status.asStateFlow()
    val deviceInfo: StateFlow<DeviceInfo?> = _deviceInfo.asStateFlow()
    val cellBlock: StateFlow<CellBlockState> = _cellBlock.asStateFlow()

    // True once any frame, record, Status or Device Info said "mock" (sticky until reset)
    val mockSeen: StateFlow<Boolean> = _mockSeen.asStateFlow()

    fun onVehicleData(bytes: ByteArray): FrameParseResult {
        val result = VehicleFrameCodec.parse(bytes)
        if (result !is FrameParseResult.Ok) {
            rejectedFrames++
            return result
        }
        val now = clock.nowMs()
        val frame = result.frame
        synchronized(lock) {
            if (lastSeq >= 0) {
                val gap = (frame.header.seq - lastSeq - 1) and 0xFFFF
                // A small forward gap means notifications were lost; a "negative" one is a repeat or reorder, not counted
                if (gap in 1..0x7FFF) lostFrames += gap
            }
            lastSeq = frame.header.seq
        }
        val incoming = frame.records.associate { r ->
            r.id to SignalState(
                id = r.id,
                state = r.quality.state,
                source = r.quality.source,
                raw = r.raw,
                physical = r.physical,
                ageAtReceiveMs = r.ageMs,
                receivedAtMs = now,
                mockFrame = frame.header.mock,
            )
        }
        if (incoming.isNotEmpty()) _signals.update { it + incoming }
        if (frame.header.mock || frame.records.any { it.quality.source == QualitySource.MOCK }) _mockSeen.value = true
        return result
    }

    // False when the bytes are too short to be a Status
    fun onStatus(bytes: ByteArray): Boolean {
        val s = StatusCodec.parse(bytes) ?: return false
        _status.value = s
        if (s.mock) _mockSeen.value = true
        return true
    }

    fun onDeviceInfo(bytes: ByteArray): DeviceInfo? {
        val d = DeviceInfoCodec.parse(bytes) ?: return null
        _deviceInfo.value = d
        if (d.mock) _mockSeen.value = true
        return d
    }

    fun beginCellRequest() {
        synchronized(lock) { assembler.reset() }
        _cellBlock.value = CellBlockState.Loading(0, 0)
    }

    fun failCellRequest() {
        synchronized(lock) { assembler.reset() }
        _cellBlock.value = CellBlockState.Failed
    }

    fun onCellBlock(bytes: ByteArray) {
        val r = synchronized(lock) { assembler.accept(bytes, clock.nowMs()) }
        when (r) {
            is CellBlockResult.Progress -> _cellBlock.value = CellBlockState.Loading(r.received, r.total)
            is CellBlockResult.Complete -> _cellBlock.value = CellBlockState.Ready(r.block)
            CellBlockResult.Rejected -> rejectedFrames++
        }
    }

    // The link dropped: every held value is unknown from now on, however young it is
    fun markLinkLost() {
        _signals.update { m -> m.mapValues { it.value.copy(linkLost = true) } }
        synchronized(lock) {
            assembler.reset()
            lastSeq = -1
        }
        if (_cellBlock.value is CellBlockState.Loading) _cellBlock.value = CellBlockState.Failed
    }

    // New source or new scenario: forget everything
    fun reset() {
        _signals.value = emptyMap()
        _status.value = null
        _deviceInfo.value = null
        _cellBlock.value = CellBlockState.Idle
        _mockSeen.value = false
        synchronized(lock) {
            assembler.reset()
            lastSeq = -1
        }
    }
}

// Age as the UI shows it: a unit and a number, formatted with string resources
sealed interface AgeText {
    data class Seconds(val n: Long) : AgeText
    data class Minutes(val n: Long) : AgeText
    data class Hours(val n: Long) : AgeText
    data object Unknown : AgeText // older than 109 min or never

    companion object {
        fun of(ageMs: Long?): AgeText = when {
            ageMs == null -> Unknown
            ageMs < 60_000 -> Seconds(ageMs / 1000)
            ageMs < 3_600_000 -> Minutes(ageMs / 60_000)
            else -> Hours(ageMs / 3_600_000)
        }
    }
}

// One tile of the dashboard: text to show (null = no number allowed) and how fresh it is
data class SignalDisplay(
    val id: Int,
    val text: String?,
    val unit: String,
    val freshness: Freshness,
    val age: AgeText,
    val mock: Boolean,
)

object SignalFormat {
    fun number(def: SignalDef, value: Double): String = when {
        def.isEnum -> value.toInt().toString()
        else -> "%.${def.decimals}f".format(java.util.Locale.US, value)
    }

    // Display data for one signal. A missing signal is UNAVAILABLE with no text
    fun display(def: SignalDef, s: SignalState?, nowMs: Long, profile: PollProfile?): SignalDisplay {
        if (s == null) return SignalDisplay(def.id, null, def.unit, Freshness.UNAVAILABLE, AgeText.Unknown, false)
        val f = s.freshness(nowMs, profile)
        val text = if (f == Freshness.FRESH || f == Freshness.STALE) s.physical?.let { number(def, it) } else null
        return SignalDisplay(def.id, text, def.unit, f, AgeText.of(s.ageMs(nowMs)), s.isMock)
    }
}
