package com.smsoft.carnavigationhelper.data.transfer

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

enum class TransferPhase { LISTING, PROBING, COPYING, VERIFYING, FINISHING, DONE, STOPPED, FAILED }

// What a screen shows about a running (or just ended) transfer. Totals cover ALL files of the run
data class TransferProgress(
    val phase: TransferPhase,
    // Finished files of this run (copied + failed + skipped)
    val filesDone: Int,
    // Files planned in this run
    val filesTotal: Int,
    // Bytes written to the target across all files, partial files included
    val bytesDone: Long,
    // Sum of the listed sizes of the planned files
    val bytesTotal: Long,
    // false when a listed size is missing or 0
    val bytesTotalKnown: Boolean,
    // Average over the last 15 s (like cyp), null for the first 1.5 s
    val bytesPerSecond: Double?,
    // (bytesTotal - bytesDone) / bytesPerSecond; null when unknown or the speed is below 1 B/s
    val etaSeconds: Long?,
    // Names in progress (up to the number of streams)
    val currentFiles: List<String>,
    // Streams (parallel connections) in use now
    val streams: Int,
    // The ceiling measured by the probe or the best window (bytes per second), null if not measured
    val ceilingBytesPerSecond: Double?,
    val startedAtMs: Long,
) {
    // 0..1, or null while the total is not known
    val fraction: Float?
        get() = if (bytesTotalKnown && bytesTotal > 0) (bytesDone.toDouble() / bytesTotal).coerceIn(0.0, 1.0).toFloat() else null
}

// Speed over a sliding window of samples, time based (the cyp maths of eta.ts: bytes in the window / seconds in the window)
class SpeedWindow(private val windowMs: Long = 15_000, private val minSpanMs: Long = 1_500) {
    private val times = ArrayDeque<Long>()
    private val bytes = ArrayDeque<Long>()

    @Synchronized
    fun add(nowMs: Long, bytesDone: Long) {
        // A counter that went back (a new run) starts the window again
        if (bytes.isNotEmpty() && bytesDone < bytes.last()) {
            times.clear()
            bytes.clear()
        }
        times.addLast(nowMs)
        bytes.addLast(bytesDone)
        // Keeps one sample older than the window, so the span covers the whole window
        while (times.size > 2 && times[1] <= nowMs - windowMs) {
            times.removeFirst()
            bytes.removeFirst()
        }
    }

    @Synchronized
    fun bytesPerSecond(): Double? {
        if (times.size < 2) return null
        val span = times.last() - times.first()
        if (span < minSpanMs) return null
        return (bytes.last() - bytes.first()) * 1000.0 / span
    }

    @Synchronized
    fun clear() {
        times.clear()
        bytes.clear()
    }

    companion object {
        fun etaSeconds(bytesLeft: Long, bytesPerSecond: Double?): Long? {
            if (bytesPerSecond == null || bytesPerSecond < 1.0) return null
            return (bytesLeft.coerceAtLeast(0) / bytesPerSecond).toLong() + if (bytesLeft > 0) 1 else 0
        }
    }
}

// The producer side of TransferProgress. The transfer adds bytes through an AtomicLong; a ticker samples it every
// 250 ms, feeds the SpeedWindow and emits into the StateFlow only when something visible changed (never per chunk).
class TransferTracker(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val autoTick: Boolean = true,
    private val tickMs: Long = 250,
) {
    private val _progress = MutableStateFlow<TransferProgress?>(null)
    val progress: StateFlow<TransferProgress?> = _progress.asStateFlow()

    private val bytes = AtomicLong(0)
    private val speed = SpeedWindow()
    private val lock = Any()

    private var phase = TransferPhase.LISTING
    private var filesDone = 0
    private var filesTotal = 0
    private var bytesTotal = 0L
    private var bytesTotalKnown = true
    private var current: List<String> = emptyList()
    private var streams = 0
    private var ceiling: Double? = null
    private var startedAt = 0L
    private var active = false
    private var ticker: Thread? = null

    val bytesDone: Long get() = bytes.get()

    // A new run. baseBytes: bytes of the planned files that are already on the target (partial files)
    fun begin(phase: TransferPhase = TransferPhase.LISTING, filesTotal: Int = 0, bytesTotal: Long = 0, known: Boolean = true, baseBytes: Long = 0) {
        synchronized(lock) {
            this.phase = phase
            this.filesDone = 0
            this.filesTotal = filesTotal
            this.bytesTotal = bytesTotal
            this.bytesTotalKnown = known
            this.current = emptyList()
            this.streams = 0
            this.ceiling = null
            this.startedAt = clock()
            bytes.set(baseBytes)
            speed.clear()
            active = true
            if (autoTick && ticker?.isAlive != true) startTicker()
        }
        tick()
    }

    fun plan(filesTotal: Int, bytesTotal: Long, known: Boolean) {
        synchronized(lock) {
            this.filesTotal = filesTotal
            this.bytesTotal = bytesTotal
            this.bytesTotalKnown = known
        }
        tick()
    }

    fun setPhase(phase: TransferPhase) {
        synchronized(lock) { this.phase = phase }
        tick()
    }

    fun addBytes(n: Long) {
        if (n > 0) bytes.addAndGet(n)
    }

    fun fileFinished() {
        synchronized(lock) { filesDone++ }
    }

    fun setFilesDone(done: Int) {
        synchronized(lock) { filesDone = done }
    }

    fun setCurrentFiles(names: List<String>) {
        synchronized(lock) { current = names }
    }

    fun setStreams(k: Int) {
        synchronized(lock) { streams = k }
    }

    fun setCeiling(bytesPerSecond: Double?) {
        synchronized(lock) { ceiling = bytesPerSecond }
    }

    // Ends the run with its final phase (DONE, STOPPED, FAILED) and emits the last state
    fun end(finalPhase: TransferPhase) {
        synchronized(lock) {
            phase = finalPhase
            active = false
            current = emptyList()
            streams = 0
        }
        tick()
        ticker?.interrupt()
        ticker = null
    }

    // Samples the counters and emits when something visible changed
    fun tick() {
        val snapshot = synchronized(lock) {
            val now = clock()
            val done = bytes.get()
            if (active) speed.add(now, done)
            val bps = if (active) speed.bytesPerSecond() else null
            val left = bytesTotal - done
            TransferProgress(
                phase = phase,
                filesDone = filesDone,
                filesTotal = filesTotal,
                // Rounded to 16 KiB so the flow does not emit for every few bytes; the full amount is exact, so the
                // checking and finishing phases say 100 % and not "99 %, 2 kB left"
                bytesDone = if (active && (bytesTotal <= 0 || done < bytesTotal)) done and 0x3FFF.inv().toLong() else done,
                bytesTotal = bytesTotal,
                bytesTotalKnown = bytesTotalKnown,
                bytesPerSecond = bps?.let { Math.round(it / 1000.0) * 1000.0 },
                etaSeconds = if (bytesTotalKnown && bytesTotal > 0) SpeedWindow.etaSeconds(left, bps) else null,
                currentFiles = current,
                streams = streams,
                ceilingBytesPerSecond = ceiling?.let { Math.round(it / 1000.0) * 1000.0 },
                startedAtMs = startedAt,
            )
        }
        _progress.value = snapshot
    }

    // Forgets the last run (the screen shows nothing)
    fun clear() {
        synchronized(lock) { active = false }
        ticker?.interrupt()
        ticker = null
        _progress.value = null
    }

    private fun startTicker() {
        val t = Thread({
            try {
                while (true) {
                    Thread.sleep(tickMs)
                    if (!active) break
                    tick()
                }
            } catch (_: InterruptedException) {
            }
        }, "transfer-progress")
        t.isDaemon = true
        ticker = t
        t.start()
    }
}

// The trackers of the app's transfers. The UI collects the progress flows; null = nothing ran yet (or cleared)
object TransferHub {
    // Music sync (add-on -> device)
    val music = TransferTracker()

    // Region packs and resources
    val regions = TransferTracker()

    val musicProgress: StateFlow<TransferProgress?> get() = music.progress
    val regionProgress: StateFlow<TransferProgress?> get() = regions.progress
}
