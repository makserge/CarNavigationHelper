package com.smsoft.carnavigationhelper.data.transfer

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

// Tunables of the engine. The defaults are the design's numbers; tests shrink them
data class TransferConfig(
    // Most parallel streams (the server's X-Max-Streams can lower it)
    val kMax: Int = 8,
    // Streams to start with when no probe told better
    val startStreams: Int = 4,
    // Length of a controller window
    val windowMs: Long = 3_000,
    // Socket reads fill buffers of this size; the writer writes batches of writeBatchBytes
    val readBufferBytes: Int = 256 * 1024,
    val writeBatchBytes: Int = 1024 * 1024,
    // The writer waits this long for more adjacent bytes before it writes a short batch
    val writeLingerMs: Long = 30,
    // fdatasync of the partial file (and the meta file after it) happens after this many written bytes ...
    val syncEveryBytes: Long = 32L * 1024 * 1024,
    // ... or after this long when something is unsynced
    val syncEveryMs: Long = 5_000,
    // Files of at least this size are fetched as parallel ranges when the server allows it
    val parallelMinBytes: Long = 32L * 1024 * 1024,
    val segmentMinBytes: Long = 8L * 1024 * 1024,
    val segmentMaxBytes: Long = 64L * 1024 * 1024,
    // A segment is split again for a free worker when this much of it is left
    val stealMinBytes: Long = 2L * 1024 * 1024,
    // Retries of a failed segment (a lost connection) before the transfer fails; 0 = fail at once. Only used while
    // several streams run; a single stream fails at once so the caller's own retry logic stays in charge
    val retries: Int = 3,
    val backoffMs: Long = 500,
    // Streams assumed when the server sends no X-Max-Streams (an older add-on with its global limit of 4 shared)
    val legacyMaxStreams: Int = 2,
    val connectTimeoutMs: Int = 10_000,
    val readTimeoutMs: Int = 15_000,
)

// Which of the workers (by index) may run now: worker i runs while i < target
class StreamGate(initial: Int) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    @Volatile
    var target: Int = initial
        private set

    fun set(value: Int) {
        lock.withLock {
            target = value.coerceAtLeast(0)
            changed.signalAll()
        }
    }

    fun wake() {
        lock.withLock { changed.signalAll() }
    }

    @Volatile
    private var closedFlag = false

    // No more work: every waiter returns false at once, and later calls return false too
    fun close() {
        lock.withLock {
            closedFlag = true
            changed.signalAll()
        }
    }

    // Blocks until worker index may run; false when the cancel fired first or the gate was closed (nothing left to do)
    fun awaitAllowed(index: Int, cancel: TransferCancel): Boolean {
        if (closedFlag) return false
        if (index < target) return !cancel.isCancelled
        lock.withLock {
            while (index >= target) {
                if (cancel.isCancelled || closedFlag) return false
                changed.await(200, TimeUnit.MILLISECONDS)
            }
        }
        return !cancel.isCancelled && !closedFlag
    }
}

// The controller, the stream gate and the window meter of one transfer. Writers report goodput with noteBytes, requests
// that failed with noteError / note503; a monitor thread closes a window every config.windowMs, asks the controller for
// the next stream count, opens or closes the gate and updates the progress. Goodput is the bytes the writer
// accepted, not socket bytes, so a disk that is slower than the network pulls the stream count down by itself.
class TransferSession(
    val name: String,
    val config: TransferConfig,
    private val signals: SignalSource = NoSignals,
    private val tracker: TransferTracker? = null,
    kMax: Int = config.kMax,
    // Climb a stream per window from the start; false when a probe chose the start value
    startRamp: Boolean = true,
) {
    val controller = TransferController(kMax, config.startStreams, startRamp, config.windowMs / 1000.0)
    val gate = StreamGate(1)

    private val windowBytes = AtomicLong()
    private val windowErrors = AtomicInteger()
    private val window503 = AtomicBoolean()
    private val stopped = AtomicBoolean()
    private var monitor: Thread? = null
    private val stopLatch = java.util.concurrent.CountDownLatch(1)

    // Streams in use now (what the gate allows)
    val streams: Int get() = gate.target

    // Streams allowed right now by the signals (1 while navigating or driving)
    fun signalsNow(): TransferSignals = runCatching { signals.current() }.getOrDefault(TransferSignals())

    fun noteBytes(n: Long) {
        windowBytes.addAndGet(n)
    }

    fun noteError() {
        windowErrors.incrementAndGet()
    }

    fun note503() {
        window503.set(true)
        windowErrors.incrementAndGet()
    }

    // The server sent X-Max-Streams (or an older add-on did not): lowers the limit
    fun limitStreams(max: Int) {
        controller.setKMax(minOf(controller.kMax, max))
    }

    fun setStreams(k: Int) {
        val allowed = minOf(k, controller.cap(signalsNow())).coerceAtLeast(1)
        gate.set(allowed)
        tracker?.setStreams(allowed)
    }

    // Starts the windows. The first window opens now
    fun start(initialStreams: Int = config.startStreams) {
        controller.ceiling?.let { tracker?.setCeiling(it) }
        controller.startAt(minOf(initialStreams, controller.cap(signalsNow())))
        setStreams(initialStreams)
        if (monitor != null) return
        val t = Thread({ monitorLoop() }, "transfer-window-$name")
        t.isDaemon = true
        monitor = t
        t.start()
    }

    fun close() {
        stopped.set(true)
        stopLatch.countDown()
        monitor?.interrupt()
        monitor = null
        gate.set(0)
        gate.close()
    }

    private fun monitorLoop() {
        try {
            var windowStart = System.nanoTime()
            while (!stopped.get()) {
                val left = config.windowMs - (System.nanoTime() - windowStart) / 1_000_000
                if (left > 0) stopLatch.await(left, TimeUnit.MILLISECONDS)
                if (stopped.get()) return
                val now = System.nanoTime()
                val seconds = (now - windowStart) / 1e9
                if (seconds < config.windowMs / 1000.0 * 0.9) continue
                windowStart = now
                val goodput = windowBytes.getAndSet(0) / seconds
                val errors = windowErrors.getAndSet(0)
                val s503 = window503.getAndSet(false)
                val sig = signalsNow()
                val before = controller.streams
                val k = controller.onWindow(goodput, errors, s503, sig)
                gate.set(k)
                tracker?.setStreams(k)
                tracker?.setCeiling(controller.ceiling ?: controller.best.takeIf { it > 0 })
                TransferLog.log(
                    "window",
                    "$name goodput=${"%.2f".format(goodput / 1048576.0)} MB/s errors=$errors streams $before->$k" +
                        (if (sig.restricted) " restricted" else "") + (if (sig.hot) " hot(${sig.thermalStatus})" else ""),
                )
            }
        } catch (_: InterruptedException) {
        }
    }
}
