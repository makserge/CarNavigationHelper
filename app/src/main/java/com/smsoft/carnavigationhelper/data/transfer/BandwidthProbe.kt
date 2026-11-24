package com.smsoft.carnavigationhelper.data.transfer

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.Random
import java.util.concurrent.atomic.AtomicLong

// Result of the network probe. Rates are bytes per second (aggregate over all streams of the stage)
data class ProbeResult(
    // false: the server has no /api/probe (an older add-on) or the probe could not run
    val supported: Boolean,
    val r1: Double = 0.0,
    val r2: Double = 0.0,
    val r4: Double = 0.0,
    val r8: Double = 0.0,
    // The best aggregate rate seen
    val cNet: Double = 0.0,
    // The smallest stream count that reached 95 % of cNet
    val k0: Int = 1,
    val serverMaxStreams: Int? = null,
)

// Measures what the link to the server can do: GET /api/probe?mb=N sends N MiB of random bytes from memory, so the
// server's disk does not count. One warm-up, then 1, 2, 4 (and 8) streams for a couple of seconds each. Never runs while
// navigation or driving restricts the transfer.
class BandwidthProbe(
    private val http: TransferHttp,
    baseUrl: String,
    private val signals: SignalSource = NoSignals,
    private val stageMs: Long = 2_000,
    // A stream of a stage stops after this many bytes even if the time is not up: on a fast link the probe costs bytes, not
    // seconds
    private val stageStreamBytes: Long = 16L * 1024 * 1024,
) {
    private val base = baseUrl.trim().trimEnd('/')

    fun measure(cancel: TransferCancel, kMax: Int = 8): ProbeResult? {
        if (signals.current().restricted) {
            TransferLog.log("probe", "skipped: navigation or driving")
            return null
        }
        var serverMax: Int? = null
        try {
            // Warm-up: opens the connection and the TCP window; not counted
            http.get("$base/api/probe?mb=1", cancel).use { r ->
                if (r.code != 200) {
                    r.discardBody()
                    TransferLog.log("probe", "no probe endpoint (HTTP ${r.code})")
                    return ProbeResult(false)
                }
                serverMax = r.maxStreams
                drain(r)
            }
        } catch (e: IOException) {
            TransferLog.log("probe", "warm-up failed: ${e.message}")
            return ProbeResult(false)
        }
        val limit = minOf(kMax, serverMax ?: 4)
        val r1 = stage(1, cancel)
        val r2 = if (limit >= 2) stage(2, cancel) else 0.0
        val r4 = if (limit >= 4) stage(4, cancel) else 0.0
        // The 8-stream stage only when 4 streams still gained: it costs traffic
        val r8 = if (limit >= 8 && r4 > r2 * 1.05) stage(8, cancel) else 0.0
        val rates = listOf(1 to r1, 2 to r2, 4 to r4, 8 to r8)
        val best = rates.maxOf { it.second }
        val k0 = rates.firstOrNull { it.second >= 0.95 * best && it.second > 0 }?.first ?: 1
        val result = ProbeResult(true, r1, r2, r4, r8, best, k0, serverMax)
        TransferLog.log(
            "probe",
            "r1=${mb(r1)} r2=${mb(r2)} r4=${mb(r4)} r8=${mb(r8)} MB/s ceiling=${mb(best)} k0=$k0 serverMaxStreams=${serverMax ?: "none"}",
        )
        return result
    }

    private fun mb(rate: Double) = "%.1f".format(rate / 1048576.0)

    private fun drain(r: HttpReply) {
        val buffer = ByteArray(64 * 1024)
        while (r.input.read(buffer) >= 0) {
        }
        r.bodyConsumed = true
    }

    // k streams at once, each reading for stageMs; the rate is all bytes over the time from the first byte to the last
    private fun stage(k: Int, cancel: TransferCancel): Double {
        val bytes = AtomicLong()
        val firstNs = AtomicLong(Long.MAX_VALUE)
        val lastNs = AtomicLong(0)
        val threads = (0 until k).map {
            Thread({
                try {
                    http.get("$base/api/probe?mb=$STAGE_MB", cancel).use { r ->
                        if (r.code != 200) {
                            r.discardBody()
                            return@use
                        }
                        val buffer = ByteArray(256 * 1024)
                        val end = System.nanoTime() + stageMs * 1_000_000
                        var started = false
                        var mine = 0L
                        while (System.nanoTime() < end && !cancel.isCancelled && mine < stageStreamBytes) {
                            val n = r.input.read(buffer)
                            if (n < 0) {
                                r.bodyConsumed = true
                                break
                            }
                            val now = System.nanoTime()
                            if (!started) {
                                started = true
                                firstNs.accumulateAndGet(now) { a, b -> minOf(a, b) }
                            }
                            bytes.addAndGet(n.toLong())
                            mine += n
                            lastNs.accumulateAndGet(now) { a, b -> maxOf(a, b) }
                        }
                    }
                } catch (_: IOException) {
                }
            }, "transfer-probe").also {
                it.isDaemon = true
                TransferThreads.background(it)
                it.start()
            }
        }
        threads.forEach { runCatching { it.join(stageMs + 8_000) } }
        val span = (lastNs.get() - firstNs.get()) / 1e9
        return if (span > 0.05 && bytes.get() > 0) bytes.get() / span else 0.0
    }

    companion object {
        // Asked for per stream; the add-on clamps a request to 64 MiB anyway, and a stream stops at stageStreamBytes
        private const val STAGE_MB = 32

        // How fast the target takes writes: megabytes of random data in 1 MiB writes, synced at the end. out is the real
        // write path (a file, or a SAF stream); sync forces it to the disk. Returns bytes per second
        fun diskWrite(out: OutputStream, megabytes: Int = 64, sync: () -> Unit = {}): Double {
            val block = ByteArray(1024 * 1024).also { Random(42).nextBytes(it) }
            val t0 = System.nanoTime()
            for (i in 0 until megabytes) out.write(block)
            out.flush()
            sync()
            val seconds = (System.nanoTime() - t0) / 1e9
            return if (seconds > 0) megabytes * 1048576.0 / seconds else 0.0
        }

        // The same into a temporary file of dir (deleted afterwards). 0.0 when the folder can not be written
        fun diskWrite(dir: File, megabytes: Int = 64): Double {
            val file = File(dir, ".transfer-probe.tmp")
            return try {
                FileOutputStream(file).use { out -> diskWrite(out, megabytes) { out.fd.sync() } }
            } catch (_: IOException) {
                0.0
            } finally {
                file.delete()
            }
        }
    }
}

// When a run is worth a bandwidth probe, and the result of the last one per server
object ProbeRules {
    // Only a big run: below this the probe (a warm-up and stages of 1, 2 and 4 streams) costs about what the run does
    const val MIN_RUN_BYTES = 200L * 1024 * 1024

    // Never on a metered network (mobile data, a hotspot), never while navigation restricts the transfer
    fun shouldProbe(totalBytes: Long, metered: Boolean, restricted: Boolean): Boolean =
        totalBytes > MIN_RUN_BYTES && !metered && !restricted

    // A measurement is good for a few hours: the link to the same server does not change between two syncs
    const val CACHE_TTL_MS = 3L * 60 * 60 * 1000

    private class Entry(val result: ProbeResult, val atMs: Long)

    private val cache = java.util.concurrent.ConcurrentHashMap<String, Entry>()

    fun cached(key: String, nowMs: Long): ProbeResult? {
        val e = cache[key] ?: return null
        if (nowMs - e.atMs > CACHE_TTL_MS || nowMs < e.atMs) {
            cache.remove(key)
            return null
        }
        return e.result
    }

    fun remember(key: String, result: ProbeResult, nowMs: Long) {
        if (result.supported && result.cNet > 0) cache[key] = Entry(result, nowMs)
    }

    fun forgetAll() = cache.clear()
}
