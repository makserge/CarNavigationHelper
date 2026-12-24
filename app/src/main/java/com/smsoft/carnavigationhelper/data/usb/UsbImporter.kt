package com.smsoft.carnavigationhelper.data.usb

import com.smsoft.carnavigationhelper.nav.RoutingTileDir
import com.smsoft.carnavigationhelper.data.maps.EtaEstimator
import com.smsoft.carnavigationhelper.data.maps.FileLocks
import com.smsoft.carnavigationhelper.data.maps.PartMeta
import com.smsoft.carnavigationhelper.data.maps.RegionDownloader
import com.smsoft.carnavigationhelper.data.maps.RegionStore
import com.smsoft.carnavigationhelper.data.maps.ResumeDecision
import com.smsoft.carnavigationhelper.data.maps.ResumeRules
import com.smsoft.carnavigationhelper.data.maps.UpdateThrottle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException
import kotlin.coroutines.coroutineContext

// The import engine of "Update from USB": copies the files of a pack from the stick into the folders where a normal
// install leaves them (same names), checking size and SHA-256 on the way. No Android here (the folders, the free space
// and the "something changed" hook are passed in).
//
// One item = one copy: source -> <target>.part (+ .part.meta, the format of the downloads: SHA-256 and size of the item
// and how many bytes are known to be on the disk), the SHA-256 is computed while the bytes stream through (the source
// is read once), the part file is fsynced, compared with the manifest and renamed over the target in one atomic step.
// The old file stays whole on any failure. A copy that was interrupted (stick pulled, app killed, box asleep) is
// resumed: the bytes of the part file are compared with the stick while they are hashed, so a damaged part file is
// never kept. Cancel = cancel the coroutine; the part file stays for the next run.
//
// The pack is the unified region folder (files.json layout 1, same as the HA regions folder): an item is stored as one
// file or numbered parts, gzip or identity (UsbItem.storage). The parts are read in order as one stream, every part is
// checked for its size and SHA-256 as it is read and the whole stored stream for its SHA-256 at the end; a gzip stream is
// unpacked on the fly (output capped at the plain size). The plain bytes take the path of a plain copy (the same part
// file, meta file, resume, SHA-256 of the installed file and atomic rename). Nothing compressed is stored on the device;
// progress and free space are in installed bytes.

sealed interface UsbImportError {
    // The file of the item is not on the stick (any more): not plugged in, or it was pulled
    data object SourceMissing : UsbImportError

    // The stick could not be read (pulled while copying, bad contact)
    data object SourceUnreadable : UsbImportError

    // The file on the stick has another size than files.json says
    data object SourceBadSize : UsbImportError

    // The bytes do not give the SHA-256 of files.json; the part file was deleted
    data object HashMismatch : UsbImportError
    data class NotEnoughSpace(val neededBytes: Long) : UsbImportError

    // The folder or the file can not be written
    data object Storage : UsbImportError

    // The file name is not a plain name inside the pack folder
    data object UnsafeName : UsbImportError
}

sealed interface UsbItemResult {
    data object Installed : UsbItemResult
    data class Failed(val error: UsbImportError) : UsbItemResult
}

data class UsbItemOutcome(val item: UsbItem, val result: UsbItemResult)

// Live numbers of a running import (the whole import and the item that is copied)
data class UsbProgress(
    val itemIndex: Int,
    val itemCount: Int,
    val item: UsbItem,
    val itemBytesDone: Long,
    val totalBytesDone: Long,
    val totalBytes: Long,
    val verifying: Boolean = false,
    val bytesPerSecond: Double = 0.0,
    val etaSeconds: Long? = null,
)

class UsbImporter(
    // The folder of each kind (the folders of the normal installs)
    private val dirs: (UsbKind) -> File,
    private val freeSpace: (File) -> Long = { it.usableSpace },
    // The file of an item is in place (RegionStore.notifyChanged: the map layer reloads)
    private val onChanged: () -> Unit = { RegionStore.notifyChanged() },
    private val bufferSize: Int = 1024 * 1024,
    private val syncEveryBytes: Long = SYNC_EVERY_BYTES,
    private val progressIntervalMs: Long = 250L,
    private val reserveBytes: Long = RegionDownloader.RESERVE_BYTES,
    private val now: () -> Long = System::currentTimeMillis,
) {
    companion object {
        // The part file is forced to disk (and its meta file says so) after this many bytes. Read, write and hash share one
        // thread here, so every sync pauses the read of the stick: 32 MiB instead of 4 MiB means an eighth of the pauses,
        // and a power cut still loses at most that much of a file that is resumed
        const val SYNC_EVERY_BYTES = 32L * 1024 * 1024

        // One import at a time in the process (the install lane takes care of the order, this is the last guard)
        private val gate = Mutex()
    }

    // Called from the importing thread
    interface Listener {
        fun onItemStart(index: Int, item: UsbItem) {}
        fun onProgress(progress: UsbProgress) {}

        // The item is installed: record it (before the next item starts)
        fun onItemInstalled(item: UsbItem) {}
        fun onItemFailed(item: UsbItem, error: UsbImportError) {}
    }

    sealed interface Run {
        // Every item has a result; an import that was cancelled does not return at all (CancellationException)
        data class Done(val outcomes: List<UsbItemOutcome>) : Run

        // Another import is running
        data object Busy : Run
    }

    // Imports the items one after another. A failed item does not stop the others (partial success)
    suspend fun import(packDir: File, items: List<UsbItem>, listener: Listener = object : Listener {}): Run {
        if (!gate.tryLock()) return Run.Busy
        try {
            return withContext(Dispatchers.IO) { Run.Done(run(packDir, items, listener)) }
        } finally {
            gate.unlock()
        }
    }

    private suspend fun run(packDir: File, items: List<UsbItem>, listener: Listener): List<UsbItemOutcome> {
        val total = items.sumOf { it.bytes }
        var base = 0L
        val eta = EtaEstimator()
        val throttle = UpdateThrottle(progressIntervalMs)
        val outcomes = ArrayList<UsbItemOutcome>()
        for ((index, item) in items.withIndex()) {
            coroutineContext.ensureActive()
            listener.onItemStart(index, item)
            fun report(done: Long, verifying: Boolean, force: Boolean) {
                val t = now()
                val seconds = eta.update(t, base + done, total)
                if (throttle.allow(t, force)) {
                    listener.onProgress(
                        UsbProgress(index, items.size, item, done, base + done, total, verifying, eta.bytesPerSecond, seconds),
                    )
                }
            }
            report(0L, false, true)
            val result = copyItem(packDir, item) { done, verifying -> report(done, verifying, verifying) }
            outcomes.add(UsbItemOutcome(item, result))
            when (result) {
                UsbItemResult.Installed -> listener.onItemInstalled(item)
                is UsbItemResult.Failed -> listener.onItemFailed(item, result.error)
            }
            base += item.bytes
        }
        return outcomes
    }

    private suspend fun copyItem(packDir: File, item: UsbItem, progress: (Long, Boolean) -> Unit): UsbItemResult {
        // The stored files of the item (one file, or numbered parts), read as one stream
        val files = UsbPackFiles.sourceParts(packDir, item) ?: return UsbItemResult.Failed(UsbImportError.UnsafeName)
        if (!UsbFolderReader.isExpectedName(item.kind, item.id, item.file)) return UsbItemResult.Failed(UsbImportError.UnsafeName)
        if (files.any { !it.isFile }) return UsbItemResult.Failed(UsbImportError.SourceMissing)
        if (files.zip(item.storage.parts).any { (file, part) -> file.length() != part.bytes }) {
            return UsbItemResult.Failed(UsbImportError.SourceBadSize)
        }
        val open: () -> Source = { StoredSource(files, item.storage, bufferSize) }
        val dir = dirs(item.kind)
        if (!dir.isDirectory && !dir.mkdirs()) return UsbItemResult.Failed(UsbImportError.Storage)
        val target = File(dir, item.file)
        // One writer per file, shared with the downloads (a routing file two regions share is written once)
        val mutex = FileLocks.mutexFor(target)
        mutex.lock()
        try {
            var result = attempt(open, item, dir, target, fresh = false, progress)
            if (result == Attempt.PartDamaged) {
                // The part file did not fit the stick: once more from zero
                result = attempt(open, item, dir, target, fresh = true, progress)
            }
            return when (result) {
                is Attempt.Finished -> result.result
                Attempt.PartDamaged -> UsbItemResult.Failed(UsbImportError.Storage)
            }
        } finally {
            mutex.unlock()
        }
    }

    private sealed interface Attempt {
        data class Finished(val result: UsbItemResult) : Attempt
        data object PartDamaged : Attempt
    }

    private fun failed(error: UsbImportError) = Attempt.Finished(UsbItemResult.Failed(error))

    private suspend fun attempt(
        open: () -> Source,
        item: UsbItem,
        dir: File,
        target: File,
        fresh: Boolean,
        progress: (Long, Boolean) -> Unit,
    ): Attempt {
        val part = RegionStore.partFile(dir, item.file)
        val metaFile = RegionStore.metaFile(dir, item.file)
        if (fresh) RegionStore.deletePart(dir, item.file)
        val meta = if (metaFile.isFile) PartMeta.decode(runCatching { metaFile.readText() }.getOrNull()) else null
        val have = if (part.isFile) part.length() else 0L
        var from = when (val decision = ResumeRules.decide(have, item.bytes, meta, item.sha256)) {
            ResumeDecision.Fresh -> 0L
            // All bytes are here: the whole part file is compared with the stick and hashed
            ResumeDecision.Complete -> item.bytes
            is ResumeDecision.Resume -> decision.from
        }
        if (from == 0L) RegionStore.deletePart(dir, item.file)
        else if (from < have && !truncate(part, from)) {
            RegionStore.deletePart(dir, item.file)
            from = 0L
        }
        // The new file is written next to the old one; the old one stays until the new one is verified. A compressed item
        // is unpacked straight from the stick, so it needs the same space as a plain one
        // A routing file of 4 GiB or more is unpacked into a tile folder afterwards (RoutingTileDir): room for that too
        val tiles = if (item.kind == UsbKind.ROUTING) RoutingTileDir.unpackSpace(item.bytes) else 0L
        val needed = (item.bytes - from).coerceAtLeast(0L) + tiles + reserveBytes
        if (freeSpace(dir) < needed) return failed(UsbImportError.NotEnoughSpace(needed))
        if (from == 0L) {
            // The meta file ties the part file to this item before the first byte is written
            RegionDownloader.saveMeta(metaFile, PartMeta(item.sha256, item.bytes, synced = 0L), keepOldOnFailure = false)
        }

        val digest = MessageDigest.getInstance("SHA-256")
        var done = 0L
        var meta2 = PartMeta(item.sha256, item.bytes, synced = from)
        var sinceSync = 0L
        val buffer = ByteArray(bufferSize)
        try {
            val source = try {
                open()
            } catch (e: IOException) {
                return failedSource(e, dir, item)
            }
            source.use {
                val input = source.input
                if (from > 0) {
                    when (val prefix = verifyPrefix(source, part, from, digest, buffer, progress)) {
                        Prefix.Ok -> done = from
                        Prefix.Different -> return Attempt.PartDamaged
                        Prefix.PartError -> return Attempt.PartDamaged
                        is Prefix.Failed -> {
                            if (prefix.error == UsbImportError.HashMismatch) RegionStore.deletePart(dir, item.file)
                            return failed(prefix.error)
                        }
                    }
                }
                val out = try {
                    FileOutputStream(part, from > 0)
                } catch (_: IOException) {
                    return failed(UsbImportError.Storage)
                }
                var failure: UsbImportError? = null
                var overrun = false
                out.use {
                    fun sync(): Boolean = try {
                        out.flush()
                        out.fd.sync()
                        meta2 = meta2.copy(synced = done)
                        RegionDownloader.saveMeta(metaFile, meta2, keepOldOnFailure = true)
                        sinceSync = 0L
                        true
                    } catch (_: IOException) {
                        false
                    }
                    try {
                        while (true) {
                            // A cancel stops here; the finally block syncs what is written
                            coroutineContext.ensureActive()
                            val n = try {
                                input.read(buffer)
                            } catch (e: IOException) {
                                failure = source.classify(e)
                                break
                            }
                            if (n < 0) {
                                // A compressed item: the rest of the last part (behind the gzip end) is read and every part
                                // is checked to be complete
                                try {
                                    source.finish()
                                } catch (e: IOException) {
                                    failure = source.classify(e)
                                }
                                break
                            }
                            // More bytes than the manifest says (also a gzip bomb): stop before they reach the disk
                            if (done + n > item.bytes) {
                                failure = UsbImportError.SourceBadSize
                                overrun = true
                                break
                            }
                            try {
                                out.write(buffer, 0, n)
                            } catch (_: IOException) {
                                failure = UsbImportError.Storage
                                break
                            }
                            digest.update(buffer, 0, n)
                            done += n
                            sinceSync += n
                            progress(done, false)
                            if (sinceSync >= syncEveryBytes && !sync()) {
                                failure = UsbImportError.Storage
                                break
                            }
                        }
                    } finally {
                        // On the disk before the rename, and after an interruption so the next run starts at what is there
                        if (!sync() && failure == null) failure = UsbImportError.Storage
                    }
                }
                failure?.let {
                    // A damaged pack: the unpacked bytes can not be trusted, the part file goes
                    if (it == UsbImportError.HashMismatch || (overrun && source.compressed)) {
                        RegionStore.deletePart(dir, item.file)
                    }
                    return failed(it)
                }
            }
        } catch (_: IOException) {
            return failed(UsbImportError.SourceUnreadable)
        }
        if (done != item.bytes) {
            // Authenticated parts that unpack to the wrong length: a retry would fail the same way, the part goes
            if (item.storage.gzip) RegionStore.deletePart(dir, item.file)
            return failed(UsbImportError.SourceBadSize)
        }
        progress(done, true)
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        if (!hash.equals(item.sha256, ignoreCase = true)) {
            RegionStore.deletePart(dir, item.file)
            return failed(UsbImportError.HashMismatch)
        }
        coroutineContext.ensureActive()
        try {
            try {
                Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (_: IOException) {
            return failed(UsbImportError.Storage)
        }
        RegionStore.deletePart(dir, item.file)
        if (item.kind == UsbKind.ROUTING) RegionStore.deleteSupersededRouting(dir, item.file)
        onChanged()
        return Attempt.Finished(UsbItemResult.Installed)
    }

    // Opening the source failed (a compressed item reads its gzip header at once)
    private fun failedSource(e: IOException, dir: File, item: UsbItem): Attempt {
        val error = when (e) {
            is PartCheckException -> if (e.check == PartCheck.SIZE) UsbImportError.SourceBadSize else UsbImportError.HashMismatch
            is ZipException, is EOFException -> UsbImportError.HashMismatch
            else -> UsbImportError.SourceUnreadable
        }
        if (error == UsbImportError.HashMismatch) RegionStore.deletePart(dir, item.file)
        return failed(error)
    }

    private sealed interface Prefix {
        data object Ok : Prefix
        data object Different : Prefix
        data object PartError : Prefix

        // The stick could not be read (SourceUnreadable), or the pack is damaged (HashMismatch, SourceBadSize)
        data class Failed(val error: UsbImportError) : Prefix
    }

    // Reads the first [length] bytes of the item (unpacked for a compressed item) and of the part file together: the
    // digest takes the stick bytes, and any difference means the part file is not a copy of this file
    private suspend fun verifyPrefix(
        source: Source,
        part: File,
        length: Long,
        digest: MessageDigest,
        buffer: ByteArray,
        progress: (Long, Boolean) -> Unit,
    ): Prefix {
        val other = ByteArray(buffer.size)
        try {
            FileInputStream(part).use { partIn ->
                var done = 0L
                while (done < length) {
                    coroutineContext.ensureActive()
                    val want = minOf(buffer.size.toLong(), length - done).toInt()
                    val n = try {
                        readFully(source.input, buffer, want)
                    } catch (e: IOException) {
                        return Prefix.Failed(source.classify(e))
                    }
                    // The plain file is as long as the manifest says (checked before), so a short read is the stick; an
                    // unpacked stream that ends before the part file does is not this part file's source
                    if (n < want) return if (source.compressed) Prefix.Different else Prefix.Failed(UsbImportError.SourceUnreadable)
                    val m = try {
                        readFully(partIn, other, want)
                    } catch (_: IOException) {
                        return Prefix.PartError
                    }
                    if (m < want) return Prefix.PartError
                    if (!buffer.contentEquals(other, want)) return Prefix.Different
                    digest.update(buffer, 0, want)
                    done += want
                    progress(done, false)
                }
            }
        } catch (_: IOException) {
            return Prefix.Failed(UsbImportError.SourceUnreadable)
        }
        return Prefix.Ok
    }

    private fun ByteArray.contentEquals(other: ByteArray, length: Int): Boolean {
        for (i in 0 until length) if (this[i] != other[i]) return false
        return true
    }

    // Bytes read (less than [want] only at the end of the stream); an error of the stream is thrown
    private fun readFully(input: InputStream, buffer: ByteArray, want: Int): Int {
        var got = 0
        while (got < want) {
            val n = input.read(buffer, got, want - got)
            if (n < 0) break
            got += n
        }
        return got
    }

    private fun truncate(part: File, length: Long): Boolean = try {
        RandomAccessFile(part, "rw").use { it.setLength(length) }
        true
    } catch (_: IOException) {
        false
    }

    // What the import reads from the stick: the item's bytes as the installed file has them
    private interface Source : Closeable {
        val input: InputStream
        val compressed: Boolean

        // The error of an exception thrown by input
        fun classify(e: IOException): UsbImportError

        // After the end of input: checks that the whole source was read (throws like input)
        fun finish()
    }

    private class StoredSource(files: List<File>, storage: UsbStorage, bufferSize: Int) : Source {
        // One identity part is the plain file itself: its SHA-256 is checked on the output, not twice
        private val raw = VerifyingPartsInputStream(
            files,
            storage.parts,
            hashParts = storage.gzip || storage.parts.size > 1,
            wholeSha256 = storage.sha256.takeIf { storage.parts.size > 1 },
        )

        // The gzip header is read here: a damaged first part fails at once (classified by failedSource)
        override val input: InputStream = if (storage.gzip) {
            try {
                GZIPInputStream(raw, maxOf(bufferSize, 64 * 1024))
            } catch (e: IOException) {
                raw.close()
                throw e
            }
        } else {
            raw
        }
        override val compressed = storage.gzip

        override fun classify(e: IOException): UsbImportError = when {
            e is PartCheckException -> if (e.check == PartCheck.SIZE) UsbImportError.SourceBadSize else UsbImportError.HashMismatch
            // The stick itself could not be read: the part file stays for a resume
            raw.sourceFailed -> UsbImportError.SourceUnreadable
            // The inflater found damaged or missing data although every byte read so far came from the stick
            compressed && (e is ZipException || e is EOFException) -> UsbImportError.HashMismatch
            else -> UsbImportError.SourceUnreadable
        }

        override fun finish() = raw.finish()

        override fun close() = input.close()
    }
}

// What a part of a stored item failed: its size (shorter or longer than the manifest says) or its SHA-256
internal enum class PartCheck { SIZE, HASH }

internal class PartCheckException(val check: PartCheck, val index: Int) : IOException("part ${index + 1}: ${check.name.lowercase()} check failed")

// The parts of a stored item read as one stream, in order. Every part is counted (and hashed unless hashParts is false)
// as it is read; at the end of each part its size and SHA-256 are compared with files.json (PartCheckException). When
// wholeSha256 is given, the whole stream is hashed too and compared when the last part ends. sourceFailed: a read of the
// stick itself failed (not a check). finish() reads the rest of the parts (bytes behind the gzip end are checked too)
internal class VerifyingPartsInputStream(
    private val files: List<File>,
    private val parts: List<UsbPart>,
    private val hashParts: Boolean = true,
    private val wholeSha256: String? = null,
) : InputStream() {
    @Volatile
    var sourceFailed = false
        private set

    // A failed check stays failed: GZIPInputStream swallows an exception it meets while looking for another gzip member
    // behind the end of the stream, so the next read has to throw the same error again
    private var failure: PartCheckException? = null

    private fun fail(check: PartCheck): PartCheckException = PartCheckException(check, index).also { failure = it }

    private var index = 0
    private var current: FileInputStream? = null
    private var count = 0L
    private var digest = MessageDigest.getInstance("SHA-256")
    private val whole = if (wholeSha256 != null) MessageDigest.getInstance("SHA-256") else null
    private val one = ByteArray(1)

    override fun read(): Int {
        val n = read(one, 0, 1)
        return if (n < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        failure?.let { throw it }
        if (len == 0) return 0
        while (index < parts.size) {
            val part = parts[index]
            val input = current ?: open(index).also { current = it }
            val remaining = part.bytes - count
            if (remaining <= 0) {
                // The part must end here: one more byte means it is longer than the manifest says
                val extra = stick { input.read() }
                if (extra >= 0) throw fail(PartCheck.SIZE)
                endPart()
                continue
            }
            val n = stick { input.read(b, off, minOf(len.toLong(), remaining).toInt()) }
            if (n < 0) throw fail(PartCheck.SIZE)
            if (hashParts) digest.update(b, off, n)
            whole?.update(b, off, n)
            count += n
            return n
        }
        return -1
    }

    // Reads every part to its end (throws like read)
    fun finish() {
        val buffer = ByteArray(64 * 1024)
        while (read(buffer, 0, buffer.size) >= 0) Unit
    }

    private fun endPart() {
        val part = parts[index]
        closeCurrent()
        if (hashParts) {
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            if (!hash.equals(part.sha256, ignoreCase = true)) throw fail(PartCheck.HASH)
        }
        if (whole != null && index == parts.size - 1) {
            val all = whole.digest().joinToString("") { "%02x".format(it) }
            if (!all.equals(wholeSha256, ignoreCase = true)) throw fail(PartCheck.HASH)
        }
        index++
        count = 0L
        digest = MessageDigest.getInstance("SHA-256")
    }

    private fun open(i: Int): FileInputStream = stick { FileInputStream(files[i]) }

    private inline fun <T> stick(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        sourceFailed = true
        throw e
    }

    private fun closeCurrent() {
        runCatching { current?.close() }
        current = null
    }

    override fun close() = closeCurrent()
}
