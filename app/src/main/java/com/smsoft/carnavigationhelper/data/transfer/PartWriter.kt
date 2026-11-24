package com.smsoft.carnavigationhelper.data.transfer

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

// A reusable read buffer. Reference counted: the reader holds one reference while it fills the buffer and every slice
// handed to the writer holds one more; the buffer goes back to the pool when the last one is released
class PooledBuffer internal constructor(val data: ByteArray, private val pool: BufferPool) {
    private val refs = AtomicInteger(1)

    fun retain() {
        refs.incrementAndGet()
    }

    fun release() {
        if (refs.decrementAndGet() == 0) {
            refs.set(1)
            pool.give(this)
        }
    }
}

class BufferPool(val bufferSize: Int) {
    private val free = ConcurrentLinkedQueue<PooledBuffer>()

    fun take(): PooledBuffer = free.poll() ?: PooledBuffer(ByteArray(bufferSize), this)

    internal fun give(buffer: PooledBuffer) {
        if (free.size < MAX_FREE) free.add(buffer)
    }

    private companion object {
        const val MAX_FREE = 32
    }
}

// Bytes at one place of the file: a part of a pooled buffer
class Slice(val buffer: PooledBuffer, val offset: Int, val length: Int, val fileOffset: Long)

// The storage under the partial file failed (disk full, folder gone). Kept apart from the network's IOException
class PartWriteException(message: String, cause: Throwable? = null) : IOException(message, cause)

// The single writer of a partial file. Readers hand it slices (any order, any stream); it writes them with positional
// writes in batches of up to config.writeBatchBytes (adjacent slices are gathered into one write), marks the written
// ranges in the RangeMap, and tells the caller about them. The bounded budget (memory in flight) gives backpressure: a
// disk that is slower than the network blocks the readers in submit(), and TCP flow control slows the server.
// Durability does not stall anything: after syncEveryBytes (or syncEveryMs) a second thread forces the file to disk and
// then persists the range map of what was written BEFORE the force, so a power cut loses at most that much.
class PartWriter(
    private val channel: FileChannel,
    val map: RangeMap,
    private val config: TransferConfig,
    private val cancel: TransferCancel,
    budgetBytes: Int,
    // Called on the writer thread after each batch with the newly covered bytes
    private val onWritten: (newBytes: Long) -> Unit,
    // Saves the meta file for a range map snapshot (temp file + sync + rename); called on the sync thread and at the end
    private val persist: (RangeMap) -> Unit,
    private val hasher: FrontierHasher? = null,
) {
    private val queue = LinkedBlockingQueue<Slice>()
    private val budget = Semaphore(budgetBytes / UNIT)
    private val unsynced = AtomicLong()
    private val syncLock = java.util.concurrent.locks.ReentrantLock()
    private val syncCond = syncLock.newCondition()
    private var syncRequested = false

    @Volatile
    private var failure: IOException? = null

    @Volatile
    private var closing = false
    private val writer = Thread({ writeLoop() }, "transfer-writer")
    private val syncer = Thread({ syncLoop() }, "transfer-sync")

    @Volatile
    var maxQueuedBytes = 0L
        private set
    private val queuedBytes = AtomicLong()

    init {
        writer.isDaemon = true
        syncer.isDaemon = true
        TransferThreads.background(writer)
        TransferThreads.background(syncer)
    }

    fun start() {
        writer.start()
        syncer.start()
    }

    val failed: IOException? get() = failure

    // Hands bytes to the writer. Blocks while too much is in flight. The slice's buffer is retained until written
    fun submit(slice: Slice) {
        val units = (slice.length + UNIT - 1) / UNIT
        var acquired = false
        while (!acquired) {
            failure?.let { throw it }
            if (cancel.isCancelled) {
                // A cancelled transfer still hands over what it already read, so the partial file keeps it; it does not wait
                acquired = budget.tryAcquire(units)
                if (!acquired) {
                    cancel.throwIfCancelled()
                }
            } else {
                acquired = budget.tryAcquire(units, 100, TimeUnit.MILLISECONDS)
            }
        }
        slice.buffer.retain()
        val q = queuedBytes.addAndGet(slice.length.toLong())
        if (q > maxQueuedBytes) maxQueuedBytes = q
        queue.put(slice)
    }

    private fun writeLoop() {
        TransferThreads.applyBackgroundPriority()
        val batch = ArrayList<Slice>()
        try {
            while (true) {
                val first = queue.poll(50, TimeUnit.MILLISECONDS)
                if (first == null) {
                    if (closing && queue.isEmpty()) break
                    continue
                }
                batch.clear()
                batch += first
                var bytes = first.length
                var end = first.fileOffset + first.length
                // Gathers the slices that continue the batch, up to the batch size
                val lingerUntil = System.nanoTime() + config.writeLingerMs * 1_000_000
                while (bytes < config.writeBatchBytes) {
                    val next = queue.peek()
                    if (next == null) {
                        // Waits a moment for the next read, so the file gets long writes and not one per read
                        if (closing || System.nanoTime() >= lingerUntil) break
                        java.util.concurrent.locks.LockSupport.parkNanos(500_000)
                        continue
                    }
                    if (next.fileOffset != end || bytes + next.length > config.writeBatchBytes) break
                    queue.poll()
                    batch += next
                    bytes += next.length
                    end += next.length
                }
                try {
                    if (failure == null && !cancel.isAbandoned) writeBatch(batch, first.fileOffset, bytes)
                } catch (e: Throwable) {
                    // A failing caller callback (progress lambda) or map must not end this thread: readers would wait in
                    // submit() for ever. The failure is reported like a storage failure, and the queue is still drained
                    if (failure == null) failure = PartWriteException("The writer failed: $e", e)
                } finally {
                    queuedBytes.addAndGet(-bytes.toLong())
                    for (s in batch) {
                        s.buffer.release()
                        budget.release((s.length + UNIT - 1) / UNIT)
                    }
                }
            }
        } catch (_: InterruptedException) {
        }
    }

    private fun writeBatch(batch: List<Slice>, position: Long, bytes: Int) {
        try {
            val buffers = Array(batch.size) { ByteBuffer.wrap(batch[it].buffer.data, batch[it].offset, batch[it].length) }
            channel.position(position)
            var left = bytes.toLong()
            while (left > 0) {
                val n = channel.write(buffers)
                if (n <= 0 && buffers.none { it.hasRemaining() }) break
                left -= n
            }
        } catch (e: IOException) {
            failure = PartWriteException("Writing the partial file failed", e)
            return
        }
        val added = map.add(position, position + bytes)
        onWritten(added)
        hasher?.signal()
        if (unsynced.addAndGet(bytes.toLong()) >= config.syncEveryBytes) requestSync()
    }

    private fun requestSync() {
        syncLock.lock()
        try {
            syncRequested = true
            syncCond.signalAll()
        } finally {
            syncLock.unlock()
        }
    }

    private fun syncLoop() {
        TransferThreads.applyBackgroundPriority()
        try {
            while (true) {
                syncLock.lock()
                try {
                    if (!syncRequested && !closing) syncCond.await(config.syncEveryMs, TimeUnit.MILLISECONDS)
                    if (closing) return
                    syncRequested = false
                } finally {
                    syncLock.unlock()
                }
                if (unsynced.get() == 0L) continue
                saveDurable()
            }
        } catch (_: InterruptedException) {
        }
    }

    // The range map of what is written now, saved after those bytes are forced to the disk
    private fun saveDurable() {
        if (cancel.isAbandoned) return
        val pending = unsynced.get()
        val snapshot = map.copy()
        try {
            ForceGate.serialized { channel.force(false) }
            // Checked again: a newer run may have taken the files over while the force ran
            if (cancel.isAbandoned) return
            persist(snapshot)
            unsynced.addAndGet(-pending)
        } catch (_: IOException) {
            // The next try, or the final one, reports a real storage problem
        } catch (_: RuntimeException) {
            // The same for a failing persist callback
        }
    }

    // Ends the writer: everything handed over is written, forced and persisted (unless the files were given up).
    // Returns the storage failure, if any
    fun finish(): IOException? {
        closing = true
        syncLock.lock()
        try {
            syncCond.signalAll()
        } finally {
            syncLock.unlock()
        }
        runCatching { writer.join() }
        runCatching { syncer.join() }
        if (!cancel.isAbandoned) {
            try {
                ForceGate.serialized { channel.force(true) }
                persist(map.copy())
            } catch (e: IOException) {
                if (failure == null) failure = PartWriteException("Syncing the partial file failed", e)
            }
        }
        return failure
    }

    private companion object {
        const val UNIT = 1024
    }
}

// Forcing dirty pages to the disk is done by one writer at a time in the whole process. Three region files, a music file and a
// charger file would otherwise flush up to 32 MiB each at once on the one eMMC that also serves the map tiles
object ForceGate {
    private val lock = java.util.concurrent.locks.ReentrantLock()

    @Volatile
    var maxConcurrent = 0
        private set
    private val running = AtomicInteger()

    fun <T> serialized(block: () -> T): T {
        lock.lock()
        try {
            val now = running.incrementAndGet()
            if (now > maxConcurrent) maxConcurrent = now
            try {
                return block()
            } finally {
                running.decrementAndGet()
            }
        } finally {
            lock.unlock()
        }
    }
}
