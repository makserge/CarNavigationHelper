package com.smsoft.carnavigationhelper.data.transfer

import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

// What to download: url -> part (a partial file; positional writes, so it can be filled in any order)
class RangeJob(
    val url: String,
    // The expected size of the file; the transfer ends when all of it is written
    val size: Long,
    val part: File,
    // <name>.part.meta: identity, size, validators and the written ranges (RangeMeta)
    val meta: File,
    // What the partial file belongs to (stored as sha256= in the meta file): the catalogue SHA-256 of a region
    val identity: String,
    // Ranges of the partial file that are known to be on the disk (the caller decided to trust them)
    val initial: RangeMap = RangeMap(),
    // Validator of the partial file's server file (strong ETag or Last-Modified) for If-Range; null = none
    val ifRange: String? = null,
    // Known SHA-256 of the whole file: with it a transfer in parallel ranges needs no validator (the caller checks it)
    val expectedSha256: String? = null,
    // Called on the writer thread with the bytes written so far (all ranges, resumed ones included)
    val onProgress: (Long) -> Unit = {},
)

sealed interface RangeResult {
    // All size bytes are written. sha256: of the whole file, computed while downloading (null if the hasher failed).
    // fromZero: the server ignored a Range request and the file was written again from its first byte
    data class Ok(val sha256: String?, val fromZero: Boolean, val parallel: Boolean, val streams: Int) : RangeResult

    data class Failed(val kind: Kind, val httpCode: Int = 0) : RangeResult

    enum class Kind {
        // Connection lost, refused, ended early. The written ranges are kept for the next try
        NETWORK,
        HTTP,
        // The partial file can not be written
        STORAGE,
        // 416 for a resume: the partial file does not fit the server's file
        RANGE_REFUSED,
        // The server sent more bytes than the size
        OVERRUN,
        // The server's file is not the one this transfer started with (another validator, size, or a plain 200 in a
        // parallel transfer). Nothing beyond the verified prefix can be trusted: start again from zero
        CHANGED,
        CANCELLED,
    }
}

// Downloads one big file with k parallel Range requests (or as one stream when the server does not allow ranges or the
// file is small) into a partial file, with one writer, a persisted range map, and a SHA-256 that is ready when the last
// byte is written. A server without Range or without X-Max-Streams support keeps working: it gets the single stream the
// old code used. Blocking: run it on a worker thread (runTransfer).
class ParallelRangeDownloader(
    private val http: TransferHttp,
    private val config: TransferConfig = TransferConfig(),
    private val signals: SignalSource = NoSignals,
    private val tracker: TransferTracker? = null,
    // false: one stream, whatever the server says (a caller that wants the old behaviour)
    private val allowParallel: Boolean = true,
    private val tag: String = "range",
) {
    fun download(job: RangeJob, cancel: TransferCancel): RangeResult = Run(job, cancel).execute()

    private class Seg(@Volatile var start: Long, @Volatile var end: Long, val openEnded: Boolean) {
        @Volatile
        var pos: Long = start

        // Index of the worker that reads this segment now (0 = the first worker, which never waits for the gate)
        @Volatile
        var owner: Int = 0
    }

    // Thrown inside a read when the gate no longer allows this worker (navigation, heat): the rest of the segment goes back
    // to the plan, so another worker can take it
    private class YieldSegment : Exception()

    private class HttpStatusException(val code: Int, val waitMs: Long) : IOException("HTTP $code")

    private class Fatal(val failure: RangeResult.Failed) : Exception(failure.kind.name)

    private inner class Run(val job: RangeJob, parentCancel: TransferCancel) {
        val cancel = TransferCancel(parentCancel)
        val parent = parentCancel
        val map = job.initial.copy().also { it.clip(job.size) }
        val size = job.size
        val pool = BufferPool(config.readBufferBytes)
        val planLock = Any()
        val plan = ArrayDeque<Seg>()
        val inFlight = ArrayList<Seg>()
        val fatal = AtomicReference<RangeResult.Failed?>(null)
        val parallelEligible = allowParallel && size >= config.parallelMinBytes && config.kMax > 1
        val startedMs = System.currentTimeMillis()
        val resumedFrom = map.total()

        @Volatile
        var parallelOk = false

        @Volatile
        var fromZero = false

        @Volatile
        var etag: String? = null

        @Volatile
        var lastModified: String? = null

        @Volatile
        var session: TransferSession? = null
        val firstReplyDone = AtomicBoolean(false)
        val workers = ArrayList<Thread>()
        val workerFactory = TransferThreads.factory("transfer-range")
        val firstByteMs = java.util.concurrent.atomic.AtomicLong(-1)
        val requests = AtomicInteger()

        lateinit var writer: PartWriter
        lateinit var hasher: FrontierHasher
        lateinit var raf: RandomAccessFile

        fun fail(f: RangeResult.Failed) {
            if (fatal.compareAndSet(null, f)) cancel.cancel()
        }

        fun saveMeta(snapshot: RangeMap) {
            PartFiles.saveMeta(job.meta, RangeMeta(job.identity, size, etag, lastModified, snapshot))
        }

        fun execute(): RangeResult {
            val parentDir = job.part.absoluteFile.parentFile
            if (parentDir != null && !parentDir.isDirectory && !parentDir.mkdirs()) return RangeResult.Failed(RangeResult.Kind.STORAGE)
            try {
                raf = RandomAccessFile(job.part, "rw")
            } catch (_: IOException) {
                return RangeResult.Failed(RangeResult.Kind.STORAGE)
            }
            // The validator of the partial file's server file is kept until the first answer brings the current one
            etag = job.ifRange?.takeIf { it.startsWith("\"") || it.startsWith("W/") }
            lastModified = job.ifRange?.takeIf { !it.startsWith("\"") && !it.startsWith("W/") }
            hasher = FrontierHasher(job.part, map, size)
            writer = PartWriter(
                raf.channel, map, config, cancel,
                budgetBytes = (config.kMax + 2) * config.readBufferBytes,
                onWritten = { added ->
                    session?.noteBytes(added)
                    tracker?.addBytes(added)
                    job.onProgress(map.total())
                },
                persist = { saveMeta(it) },
                hasher = hasher,
            )
            val missing = map.missing(size)
            buildPlan(missing)
            TransferLog.log(tag, "start ${logName()} size=$size have=$resumedFrom missing=${missing.size} ranges eligible=$parallelEligible")
            writer.start()
            if (missing.isEmpty()) {
                hasher.start()
            } else {
                val first = spawn(0)
                first.join()
                while (true) {
                    val next = synchronized(workers) { workers.firstOrNull { it.isAlive } } ?: break
                    next.join()
                }
            }
            val storage = writer.finish()
            session?.close()
            val result = when {
                parent.isCancelled -> RangeResult.Failed(RangeResult.Kind.CANCELLED)
                storage != null -> RangeResult.Failed(RangeResult.Kind.STORAGE)
                fatal.get() != null -> fatal.get()!!
                !map.isComplete(size) -> RangeResult.Failed(RangeResult.Kind.NETWORK)
                else -> RangeResult.Ok(awaitHash(), fromZero, parallelOk, session?.streams ?: 1)
            }
            hasher.stop()
            runCatching { raf.close() }
            val ms = System.currentTimeMillis() - startedMs
            val newBytes = map.total() - resumedFrom
            TransferLog.log(
                tag,
                "end ${logName()} result=${result::class.simpleName}${(result as? RangeResult.Failed)?.let { " ${it.kind} ${it.httpCode}" } ?: ""} " +
                    "bytes=$newBytes ms=$ms first_byte_ms=${firstByteMs.get()} requests=${requests.get()} parallel=$parallelOk " +
                    "streams=${session?.controller?.streams ?: 1} mbps=${"%.2f".format(newBytes / 1048576.0 / (ms.coerceAtLeast(1) / 1000.0))}",
            )
            return result
        }

        fun logName() = job.part.name

        fun awaitHash(): String? {
            hasher.start()
            return hasher.await()
        }

        fun spawn(index: Int): Thread {
            val t = workerFactory.newThread { workerLoop(index) }
            synchronized(workers) { workers += t }
            t.start()
            return t
        }

        fun buildPlan(missing: List<LongRange>) {
            val segment = segmentSize()
            for ((i, range) in missing.withIndex()) {
                val from = range.first
                val to = range.last + 1
                val last = i == missing.size - 1
                if (!parallelEligible) {
                    plan += Seg(from, to, openEnded = last && to == size)
                    continue
                }
                var at = from
                while (at < to) {
                    var end = minOf(at + segment, to)
                    if (to - end < segment / 2) end = to
                    plan += Seg(at, end, openEnded = false)
                    at = end
                }
            }
        }

        fun segmentSize(): Long {
            val k = config.kMax.coerceAtLeast(1)
            val raw = (size / (4L * k)).coerceIn(config.segmentMinBytes, config.segmentMaxBytes)
            return (raw / MIB).coerceAtLeast(1) * MIB
        }

        fun nextSegment(): Seg? = synchronized(planLock) {
            plan.removeFirstOrNull()?.also { inFlight += it }
                ?: steal()
        }

        // No free segment: a worker takes the second half of the largest one that is still being read. Only for
        // parallel transfers; the owner stops at the new end and drops its connection
        fun steal(): Seg? {
            if (!parallelOk) return null
            val victim = inFlight.filter { it.end - it.pos >= 2 * config.stealMinBytes }.maxByOrNull { it.end - it.pos } ?: return null
            val mid = ((victim.pos + (victim.end - victim.pos) / 2) / MIB) * MIB
            if (mid <= victim.pos || mid >= victim.end) return null
            val thief = Seg(mid, victim.end, openEnded = false)
            victim.end = mid
            inFlight += thief
            return thief
        }

        // This worker is no longer allowed by the gate (navigation, heat, a lowered stream count) and a good part of its
        // segment is still to read: it hands the rest back instead of running on until the segment ends
        fun surplus(seg: Seg): Boolean {
            if (!parallelOk || seg.owner == 0 || seg.end - seg.pos <= MIB) return false
            val gate = session?.gate ?: return false
            return seg.owner >= gate.target
        }

        fun finished(seg: Seg) {
            val done = synchronized(planLock) {
                inFlight.remove(seg)
                plan.isEmpty() && inFlight.isEmpty()
            }
            // Nothing is left to take: workers parked by the gate would wait for a target that may never come
            // (navigation keeps it at 1), and execute() joins them all
            if (done) session?.gate?.close()
        }

        fun workerLoop(index: Int) {
            try {
                while (fatal.get() == null && !cancel.isCancelled) {
                    val s = session
                    if (index > 0 && s != null && !s.gate.awaitAllowed(index, cancel)) break
                    val seg = nextSegment() ?: break
                    seg.owner = index
                    try {
                        if (!runSegment(seg)) break
                    } finally {
                        finished(seg)
                    }
                }
            } catch (_: CancellationException) {
            } catch (e: Throwable) {
                fail(RangeResult.Failed(RangeResult.Kind.NETWORK))
                TransferLog.log(tag, "worker $index crashed: $e")
            }
        }

        // false: stop this worker (cancelled, or a failure that ends the transfer)
        fun runSegment(seg: Seg): Boolean {
            var attempt = 0
            var busy = 0
            var lastPos = seg.pos
            while (true) {
                if (cancel.isCancelled) return false
                try {
                    val before = seg.pos
                    fetch(seg)
                    if (seg.pos < seg.end) {
                        // A short 206 (the server cut the range): ask for the rest. No byte at all is a failure
                        if (seg.pos <= before) throw IOException("The server sent no bytes of ${seg.pos}-${seg.end}")
                        continue
                    }
                    return true
                } catch (_: CancellationException) {
                    return false
                } catch (_: YieldSegment) {
                    synchronized(planLock) {
                        if (seg.pos < seg.end) {
                            plan.addFirst(Seg(seg.pos, seg.end, openEnded = false))
                            seg.end = seg.pos
                        }
                    }
                    return true
                } catch (f: Fatal) {
                    fail(f.failure)
                    return false
                } catch (e: HttpStatusException) {
                    // A 503 is the add-on's stream budget (also on the first request, before anything is known): wait as
                    // told and ask again, a few times
                    if (e.code == 503) session?.note503()
                    if (e.code != 503 || busy++ >= config.retries) {
                        fail(RangeResult.Failed(RangeResult.Kind.HTTP, e.code))
                        return false
                    }
                    if (!sleep(e.waitMs)) return false
                } catch (e: PartWriteException) {
                    fail(RangeResult.Failed(RangeResult.Kind.STORAGE))
                    return false
                } catch (e: IOException) {
                    session?.noteError()
                    if (cancel.isCancelled) return false
                    if (seg.pos > lastPos) {
                        attempt = 0
                        lastPos = seg.pos
                    }
                    val retries = if (parallelOk) config.retries else 0
                    if (attempt++ >= retries || seg.pos >= seg.end) {
                        TransferLog.log(tag, "${logName()} segment ${seg.start}-${seg.end} failed at ${seg.pos}: ${e.javaClass.simpleName} ${e.message}")
                        fail(RangeResult.Failed(RangeResult.Kind.NETWORK))
                        return false
                    }
                    if (!sleep(config.backoffMs shl (attempt - 1).coerceAtMost(4))) return false
                }
            }
        }

        fun sleep(ms: Long): Boolean {
            val until = System.nanoTime() + ms * 1_000_000
            while (System.nanoTime() < until) {
                if (cancel.isCancelled) return false
                try {
                    Thread.sleep(minOf(50, ms.coerceAtLeast(1)))
                } catch (_: InterruptedException) {
                    return false
                }
            }
            return !cancel.isCancelled
        }

        // One request for the rest of a segment: [seg.pos, seg.end)
        fun fetch(seg: Seg) {
            val start = seg.pos
            val wholeFromZero = start == 0L && seg.openEnded && seg.end == size
            val bounded = !(seg.openEnded && seg.end == size)
            val sent = System.nanoTime()
            requests.incrementAndGet()
            val reply = http.get(
                job.url, cancel,
                rangeStart = if (wholeFromZero) -1 else start,
                rangeLast = if (bounded) seg.end - 1 else -1,
                ifRange = etag ?: lastModified,
                // A request for the rest of the file is one long transfer: no connection to keep
                keepAlive = bounded,
            )
            reply.use { r ->
                if (firstByteMs.get() < 0) firstByteMs.compareAndSet(-1, (System.nanoTime() - sent) / 1_000_000)
                when (r.code) {
                    200 -> full(r, seg, rangeRequested = !wholeFromZero)
                    206 -> partial(r, seg, start)
                    416 -> {
                        r.discardBody()
                        throw Fatal(
                            if (!map.isEmpty || start > 0) RangeResult.Failed(RangeResult.Kind.RANGE_REFUSED)
                            else RangeResult.Failed(RangeResult.Kind.HTTP, 416)
                        )
                    }
                    503 -> {
                        val wait = ((r.retryAfterSeconds ?: 1).coerceIn(0, 5)) * 1000L
                        r.discardBody()
                        throw HttpStatusException(503, wait)
                    }
                    else -> {
                        r.discardBody()
                        throw Fatal(RangeResult.Failed(RangeResult.Kind.HTTP, r.code))
                    }
                }
            }
        }

        // The server sent the whole file (a plain request, or it ignored the Range header)
        fun full(r: HttpReply, seg: Seg, rangeRequested: Boolean) {
            // Another stream of a parallel transfer must never get the whole file: the server's file changed. The same
            // after any earlier answer: the hasher and the written ranges already hold bytes of the old file, so the caller
            // restarts from zero instead of mixing the two
            if (parallelOk || firstReplyDone.get()) throw Fatal(RangeResult.Failed(RangeResult.Kind.CHANGED))
            if (rangeRequested && (seg.start > 0 || !map.isEmpty)) {
                // Written again from the first byte; what was on the disk before is not trusted
                fromZero = true
            }
            if (rangeRequested || !map.isEmpty) {
                map.clear()
            }
            synchronized(planLock) { plan.clear() }
            seg.start = 0
            seg.pos = 0
            seg.end = size
            etag = r.etag
            lastModified = r.lastModified
            firstReply()
            pump(r, seg, expectedEnd = size, requestedBytes = size, openEnded = true)
        }

        fun partial(r: HttpReply, seg: Seg, start: Long) {
            val cr = r.contentRange ?: throw IOException("206 without Content-Range")
            if (cr.start != start) {
                // Not the bytes asked for: a server that is confused; drop the partial file
                throw Fatal(RangeResult.Failed(RangeResult.Kind.CHANGED))
            }
            if (cr.total != null && cr.total != size) throw Fatal(RangeResult.Failed(RangeResult.Kind.CHANGED))
            val now = r.etag
            if (firstReplyDone.get()) {
                val known = etag
                if (known != null && now != null && known != now) throw Fatal(RangeResult.Failed(RangeResult.Kind.CHANGED))
            } else {
                if (now != null) etag = now
                r.lastModified?.let { lastModified = it }
                decideParallel(r)
                firstReply()
            }
            val end = minOf(seg.end, cr.last + 1)
            val openEnded = seg.openEnded && seg.end == size
            pump(r, seg, expectedEnd = end, requestedBytes = end - start, openEnded = openEnded)
        }

        // The first answer: does the server allow parallel ranges, and how many streams?
        fun decideParallel(r: HttpReply) {
            if (!parallelEligible) return
            val serverMax = r.maxStreams ?: config.legacyMaxStreams
            val kMax = minOf(config.kMax, serverMax)
            val validator = r.strongEtag != null || !job.expectedSha256.isNullOrBlank()
            val restricted = runCatching { signals.current().restricted }.getOrDefault(false)
            if (kMax <= 1 || !validator || restricted) {
                TransferLog.log(tag, "${logName()} single stream (serverMax=${r.maxStreams} validator=$validator restricted=$restricted)")
                return
            }
            try {
                // The meta file first: a part that is as long as the file without one would pass for nearly complete
                if (raf.length() < size) {
                    saveMeta(map.copy())
                    raf.setLength(size)
                }
            } catch (_: IOException) {
                throw Fatal(RangeResult.Failed(RangeResult.Kind.STORAGE))
            }
            val s = TransferSession(tag, config, signals, tracker, kMax, startRamp = true)
            s.limitStreams(kMax)
            s.start(minOf(config.startStreams, kMax))
            session = s
            parallelOk = true
            TransferLog.log(tag, "${logName()} parallel ranges: serverMax=${r.maxStreams ?: "none(legacy ${config.legacyMaxStreams})"} streams=${s.streams} segment=${segmentSize()}")
            for (i in 1 until kMax) spawn(i)
        }

        // First answer seen: meta file before the first byte is kept, hasher may follow the prefix now
        fun firstReply() {
            if (!firstReplyDone.compareAndSet(false, true)) return
            saveMeta(map.copy())
            hasher.start()
        }

        // Reads the body into pooled buffers and hands every read to the writer at once. Reads fill the buffer in turn
        // (the platform returns a few KiB per read), so the writer sees long runs of adjacent bytes and writes them in
        // batches of 1 MiB
        fun pump(r: HttpReply, seg: Seg, expectedEnd: Long, requestedBytes: Long, openEnded: Boolean) {
            val input = r.input
            var buf = pool.take()
            var bufPos = 0
            try {
                while (true) {
                    cancel.throwIfCancelled()
                    val limit = minOf(seg.end, expectedEnd)
                    if (seg.pos >= limit) break
                    if (bufPos == buf.data.size) {
                        buf.release()
                        buf = pool.take()
                        bufPos = 0
                    }
                    val want = minOf((buf.data.size - bufPos).toLong(), limit - seg.pos).toInt()
                    val n = input.read(buf.data, bufPos, want)
                    if (n < 0) throw IOException("Connection ended early at ${seg.pos} of $limit")
                    if (n == 0) continue
                    writer.submit(Slice(buf, bufPos, n, seg.pos))
                    bufPos += n
                    seg.pos += n
                    if (surplus(seg)) throw YieldSegment()
                }
                // The end of the body: for a transfer that was not cut short, the stream must end now (this also lets
                // a keep-alive connection go back to the pool). More bytes than the size are refused
                if (seg.pos >= expectedEnd && seg.end >= expectedEnd) {
                    val extra = input.read()
                    if (extra < 0) {
                        r.bodyConsumed = true
                    } else if (openEnded) {
                        throw Fatal(RangeResult.Failed(RangeResult.Kind.OVERRUN))
                    }
                }
            } finally {
                buf.release()
            }
        }
    }

    private companion object {
        const val MIB = 1024L * 1024
    }
}

// Files next to a partial file
object PartFiles {
    // temp file + fsync + atomic rename: a power cut leaves the old or the new meta file, never half of one. A failure
    // keeps the older meta file (a shorter range map, also safe)
    fun saveMeta(metaFile: File, meta: RangeMeta) {
        val tmp = File(metaFile.path + ".tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(meta.encode().toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            moveAtomic(tmp, metaFile)
        } catch (_: IOException) {
            runCatching { tmp.delete() }
        }
    }

    fun loadMeta(metaFile: File): RangeMeta? =
        if (metaFile.isFile) RangeMeta.decode(runCatching { metaFile.readText() }.getOrNull()) else null

    fun moveAtomic(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
