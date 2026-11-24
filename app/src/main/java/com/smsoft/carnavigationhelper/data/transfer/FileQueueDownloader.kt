package com.smsoft.carnavigationhelper.data.transfer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// The server answered a file request with a status the transfer can not use (401, 404, 503 ...)
class HttpFailure(val code: Int, val retryAfterSeconds: Int? = null) : Exception("HTTP $code")

class FetchResult(
    val bytes: Long,
    // Of the bytes received, when asked for
    val sha256: String?,
    val etag: String?,
    val firstByteMs: Long,
    val totalMs: Long,
)

// Copies one file from the server into an OutputStream: a keep-alive connection (never disconnected after a complete
// body), socket reads that fill a 256 KiB buffer completely (a single read of the platform stream returns a few KiB),
// 1 MiB writes to the target, the SHA-256 computed on the way. Blocking.
// Errors of the target stream pass through unchanged (they are the caller's StorageException); an IOException from
// here is the network's.
class FileFetcher(private val http: TransferHttp, private val config: TransferConfig = TransferConfig()) {
    // onBytes gets the bytes handed to the target (after each buffer)
    fun fetch(
        url: String,
        out: OutputStream,
        cancel: TransferCancel,
        wantHash: Boolean = false,
        onBytes: (Long) -> Unit = {},
    ): FetchResult {
        val started = System.nanoTime()
        val reply = http.get(url, cancel)
        reply.use { r ->
            val firstByteMs = (System.nanoTime() - started) / 1_000_000
            if (r.code != 200) {
                r.discardBody()
                throw HttpFailure(r.code, r.retryAfterSeconds)
            }
            val digest = if (wantHash) MessageDigest.getInstance("SHA-256") else null
            val buffer = ByteArray(config.readBufferBytes)
            val target = BufferedOutputStream(out, config.writeBatchBytes)
            var total = 0L
            val input = r.input
            try {
                while (true) {
                    cancel.throwIfCancelled()
                    val n = TransferHttp.readFill(input, buffer, 0, buffer.size)
                    if (n > 0) {
                        target.write(buffer, 0, n)
                        digest?.update(buffer, 0, n)
                        total += n
                        onBytes(n.toLong())
                    }
                    if (n < buffer.size) {
                        r.bodyConsumed = true
                        break
                    }
                }
            } catch (e: IOException) {
                // The cancel closed the connection under a blocked read: that is the stop, not a lost connection
                if (cancel.isCancelled) throw CancellationException("Transfer cancelled").also { it.initCause(e) }
                throw e
            }
            // A connection closed by the cancel can also end the read as a plain end of stream: a short "complete" body that
            // must not pass for a finished file
            cancel.throwIfCancelled()
            target.flush()
            val totalMs = (System.nanoTime() - started) / 1_000_000
            return FetchResult(total, digest?.digest()?.joinToString("") { "%02x".format(it) }, r.etag, firstByteMs, totalMs)
        }
    }
}

// A pool of file workers: up to the stream gate's target files run at once, each on its own thread at background
// priority. The caller (one consumer coroutine) submits jobs when it wants them copied and receives the results one by one
// on [results], so all bookkeeping stays in one place. A worker that is not allowed by the gate (fewer streams after
// an error, a hot device, navigation) finishes its file and then waits.
class FileQueueDownloader<J, R>(
    private val session: TransferSession,
    private val cancel: TransferCancel,
    private val workers: Int = session.config.kMax,
    private val closeJoinMs: Long = 60_000,
    private val process: (J) -> R,
) {
    class Completed<J, R>(val job: J, val result: Result<R>, val ms: Long)

    val results = Channel<Completed<J, R>>(Channel.UNLIMITED)
    private val queue = LinkedBlockingQueue<J>()
    private val threads = ArrayList<Thread>()
    private val closed = java.util.concurrent.atomic.AtomicBoolean()
    private val busy = AtomicInteger()

    // Files being copied now
    val running: Int get() = busy.get()

    // How many files may be copied at once now
    val allowed: Int get() = session.streams

    fun start() {
        val factory = TransferThreads.factory("transfer-file")
        for (i in 0 until workers.coerceAtLeast(1)) {
            val t = factory.newThread { loop(i) }
            threads += t
            t.start()
        }
    }

    fun submit(job: J) {
        queue.put(job)
    }

    private fun loop(index: Int) {
        while (!closed.get() && !cancel.isCancelled) {
            if (!session.gate.awaitAllowed(index, cancel)) break
            val job = try {
                queue.poll(200, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            } ?: continue
            busy.incrementAndGet()
            val t0 = System.nanoTime()
            val result = try {
                Result.success(process(job))
            } catch (e: CancellationException) {
                Result.failure(e)
            } catch (e: Throwable) {
                if (cancel.isCancelled) {
                    // A cancel closes the connections, so a blocked read ends with "Socket closed": that is the stop, not a
                    // failed file and not a network error
                    Result.failure(CancellationException("Transfer cancelled").also { it.initCause(e) })
                } else {
                    if (e is IOException) session.noteError()
                    if (e is HttpFailure && e.code == 503) session.note503()
                    Result.failure(e)
                }
            }
            busy.decrementAndGet()
            results.trySend(Completed(job, result, (System.nanoTime() - t0) / 1_000_000))
        }
    }

    // Stops the workers (running files are cancelled through the cancel) and ends the results channel after they stopped
    // The cancel unblocks the reads, so the workers end within moments; one that is still in a slow provider call (the rename
    // of a finished copy) is waited for, so its result is delivered and recorded instead of lost. The wait is bounded
    // (closeJoinMs for all workers together) so a provider that hangs can not hold the run for ever
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        cancel.cancel()
        val deadline = System.nanoTime() + closeJoinMs * 1_000_000
        for (t in threads) {
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left > 0) runCatching { t.join(left) }
        }
        results.close()
    }

    // Jobs submitted but not started
    fun pending(): List<J> {
        val left = ArrayList<J>()
        queue.drainTo(left)
        return left
    }
}
