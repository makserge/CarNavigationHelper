package com.smsoft.carnavigationhelper.data.transfer

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

// SHA-256 of the contiguous written prefix of a partial file, computed while the download runs, so the finished file
// needs no second pass. Segments arrive in any order; the hasher follows the frontier (RangeMap.prefix) and reads the
// bytes back from the file in 1 MiB blocks (they are still in the page cache). A resumed file's old prefix is hashed
// once from the disk, which is the only way to trust it.
class FrontierHasher(private val file: File, private val map: RangeMap, private val size: Long) {
    private val digest = MessageDigest.getInstance("SHA-256")
    private val lock = ReentrantLock()
    private val wake = lock.newCondition()
    private val done = CountDownLatch(1)
    private var thread: Thread? = null

    @Volatile
    private var stopped = false

    @Volatile
    var hashed = 0L
        private set

    @Volatile
    private var result: String? = null

    @Volatile
    var failed = false
        private set

    private val started = java.util.concurrent.atomic.AtomicBoolean()

    fun start() {
        if (!started.compareAndSet(false, true)) return
        val t = Thread({ run() }, "transfer-hash")
        t.isDaemon = true
        TransferThreads.background(t)
        thread = t
        t.start()
    }

    fun signal() {
        lock.withLock { wake.signalAll() }
    }

    fun stop() {
        stopped = true
        signal()
    }

    // The digest of all size bytes (hex), once they are written; null when the hasher failed or was stopped.
    // Call after the writer has finished
    fun await(timeoutMs: Long = 120_000): String? {
        if (!started.get()) return null
        signal()
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) return null
        return result
    }

    private fun run() {
        TransferThreads.applyBackgroundPriority()
        try {
            RandomAccessFile(file, "r").use { raf ->
                val channel = raf.channel
                val buffer = ByteBuffer.allocate(BLOCK)
                while (!stopped && hashed < size) {
                    val limit = minOf(map.prefix(), size)
                    if (hashed >= limit) {
                        lock.withLock { if (!stopped && hashed >= minOf(map.prefix(), size)) wake.await(100, TimeUnit.MILLISECONDS) }
                        continue
                    }
                    val want = minOf(BLOCK.toLong(), limit - hashed).toInt()
                    buffer.clear()
                    buffer.limit(want)
                    var got = 0
                    while (got < want) {
                        val n = channel.read(buffer, hashed + got)
                        if (n < 0) throw IOException("Partial file is shorter than its written ranges")
                        got += n
                    }
                    digest.update(buffer.array(), 0, want)
                    hashed += want
                }
                if (hashed >= size) result = digest.digest().joinToString("") { "%02x".format(it) }
            }
        } catch (_: IOException) {
            failed = true
        } finally {
            done.countDown()
        }
    }

    private companion object {
        const val BLOCK = 1024 * 1024
    }
}
