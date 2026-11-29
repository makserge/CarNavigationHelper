package com.smsoft.carnavigationhelper.data.maps

import com.smsoft.carnavigationhelper.data.transfer.NoSignals
import com.smsoft.carnavigationhelper.data.transfer.ParallelRangeDownloader
import com.smsoft.carnavigationhelper.data.transfer.RangeJob
import com.smsoft.carnavigationhelper.data.transfer.RangeMap
import com.smsoft.carnavigationhelper.data.transfer.RangeMeta
import com.smsoft.carnavigationhelper.data.transfer.RangeResult
import com.smsoft.carnavigationhelper.data.transfer.SignalSource
import com.smsoft.carnavigationhelper.data.transfer.TransferCancel
import com.smsoft.carnavigationhelper.data.transfer.TransferConfig
import com.smsoft.carnavigationhelper.data.transfer.TransferHttp
import com.smsoft.carnavigationhelper.data.transfer.TransferHub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.coroutineContext

sealed interface RegionDownloadState {
    data class Progress(val bytesDone: Long, val totalBytes: Long) : RegionDownloadState

    // All bytes are here, the size and the SHA-256 are being checked
    data object Verifying : RegionDownloadState

    // The file is installed under its final name
    data object Done : RegionDownloadState

    data class Failed(val error: RegionDownloadError) : RegionDownloadState
}

sealed interface RegionDownloadError {
    data object InvalidServerUrl : RegionDownloadError
    data class NotEnoughSpace(val neededBytes: Long) : RegionDownloadError
    data class Http(val code: Int) : RegionDownloadError

    // Connection lost, refused or ended early. A partial file is kept, the next download continues it
    data object Network : RegionDownloadError

    // More bytes than the catalogue says; the partial file was deleted
    data object SizeMismatch : RegionDownloadError

    // Right size but another SHA-256; the partial file was deleted
    data object HashMismatch : RegionDownloadError

    // The folder or file can not be written
    data object Storage : RegionDownloadError
}

// Downloads one region file into dir as fileName.part and renames it to fileName when size and SHA-256 match.
// Cancel = cancel the collecting coroutine; the .part file stays and the next download resumes it.
class RegionDownloader(
    private val dir: File,
    // Free bytes on the volume of the given folder
    private val freeSpace: (File) -> Long = { it.usableSpace },
    private val onChanged: () -> Unit = { RegionStore.notifyChanged() },
    private val connectTimeoutMs: Int = 10_000,
    // A transfer that gets no byte for this long is dead (also a half-open socket after the car woke up)
    private val readTimeoutMs: Int = 10_000,
    // Extra request headers (the bearer token of the Home Assistant add-on). With an Authorization header redirects
    // are not followed, so the token never goes to another host
    private val headers: Map<String, String> = emptyMap(),
    // An installed file of the same name is outdated: download the new one and replace it atomically
    private val replaceExisting: Boolean = false,
    // The caller found the file missing when it planned the download: a file that is there now was installed by
    // somebody else (a region that shares it), so its SHA-256 is checked instead of trusting it
    private val verifyExisting: Boolean = false,
    // Streams, buffers, segment sizes of the transfer engine (files of 32 MiB and more may use parallel ranges)
    private val transferConfig: TransferConfig = REGION_TRANSFER_CONFIG,
    // Thermal state, navigation, driving: fewer streams while they say so
    private val signals: SignalSource = NoSignals,
) {
    companion object {
        const val RESERVE_BYTES = 50L * 1024 * 1024
        private const val BUFFER_SIZE = 64 * 1024

        // Big files: up to 8 parallel ranges (an older add-on that does not say how many gets 2), the partial file is
        // forced to disk every 32 MiB by the writer's own thread. Small files (the tests, the places database) are one
        // stream
        val REGION_TRANSFER_CONFIG = TransferConfig(kMax = 8, startStreams = 4, legacyMaxStreams = 2)

        // The partial file is fsynced (and the meta file says so) after this many bytes: a power cut then loses at most
        // this much, and a resume continues at the synced length
        const val SYNC_EVERY_BYTES = 4L * 1024 * 1024

        // How often the watchdog of a transfer looks at the clock
        private const val WATCH_INTERVAL_MS = 1_000L

        // Transfer threads that are still running, by partial file. A cancelled transfer can stay blocked in a read
        // for a while; a new transfer of the same file waits for it to finish first
        private val running = ConcurrentHashMap<String, Thread>()

        // Waits (at most timeoutMs) until a cancelled transfer thread of the file has stopped writing
        fun awaitTransferStopped(part: File, timeoutMs: Long = 22_000L) {
            running[part.absolutePath]?.join(timeoutMs)
        }

        // The same for both variants of a file: the plain partial file and the compressed one (<name>.gz.part)
        fun awaitTransfersStopped(dir: File, fileName: String, timeoutMs: Long = 22_000L) {
            awaitTransferStopped(RegionStore.partFile(dir, fileName), timeoutMs)
            awaitTransferStopped(RegionStore.partFile(dir, TransferNames.gzName(fileName)), timeoutMs)
        }

        // The bytes still to download plus the reserve must fit on the volume
        fun neededSpace(sizeBytes: Long, alreadyHaveBytes: Long): Long =
            (sizeBytes - alreadyHaveBytes).coerceAtLeast(0) + RESERVE_BYTES

        fun hasEnoughSpace(sizeBytes: Long, alreadyHaveBytes: Long, freeBytes: Long): Boolean =
            freeBytes >= neededSpace(sizeBytes, alreadyHaveBytes)

        // A compressed transfer: the compressed bytes still to download, the unpacked file next to it (its whole size)
        // and the reserve. The old file that is replaced stays until the final rename, as for a plain download
        fun neededSpaceCompressed(transferBytes: Long, alreadyHaveTransferBytes: Long, plainBytes: Long): Long =
            (transferBytes - alreadyHaveTransferBytes).coerceAtLeast(0) + plainBytes + RESERVE_BYTES

        fun sha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        // Written to a temporary file, synced and renamed, so a power cut leaves the old or the new meta file, never half
        // of one. Without a meta file the partial file is continued only behind a safety margin (ResumeRules), so a failed
        // first write is safe; a failed update keeps the older meta file (a shorter synced length, also safe)
        internal fun saveMeta(metaFile: File, meta: PartMeta, keepOldOnFailure: Boolean) {
            val tmp = File(metaFile.path + ".tmp")
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(meta.encode().toByteArray(Charsets.UTF_8))
                    out.flush()
                    out.fd.sync()
                }
                try {
                    Files.move(tmp.toPath(), metaFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tmp.toPath(), metaFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } catch (_: IOException) {
                runCatching { tmp.delete() }
                if (!keepOldOnFailure) runCatching { metaFile.delete() }
            }
        }

        // "bytes 100-999/1000" -> 100
        internal fun contentRangeStart(header: String?): Long? {
            if (header == null) return null
            return Regex("bytes\\s+(\\d+)-").find(header)?.groupValues?.get(1)?.toLongOrNull()
        }
    }

    private sealed interface Outcome {
        // fromZero: the file was written from its first byte (a Range request that got a plain 200 included)
        data class Ok(val fromZero: Boolean, val sha256: String? = null) : Outcome

        // 416: the partial file does not fit the server's file
        data object RangeRefused : Outcome

        // More bytes than the catalogue says
        data object Overrun : Outcome

        // The server's file is not the one the transfer started with
        data object Changed : Outcome
        data class Failed(val error: RegionDownloadError) : Outcome
    }

    // error null = installed. resumed: the bytes came (partly) from a partial file of an earlier run
    private data class Attempt(val error: RegionDownloadError?, val resumed: Boolean)

    // The flow ends after Done or Failed. Progress values are conflated (a slow collector sees the latest)
    fun download(region: MapRegion, serverUrl: String): Flow<RegionDownloadState> = channelFlow {
        val error = run(
            region,
            serverUrl,
            onProgress = { done -> trySend(RegionDownloadState.Progress(done, region.sizeBytes)) },
            onVerifying = { trySend(RegionDownloadState.Verifying) },
        )
        send(if (error == null) RegionDownloadState.Done else RegionDownloadState.Failed(error))
    }.conflate()

    private suspend fun run(
        region: MapRegion,
        serverUrl: String,
        onProgress: (Long) -> Unit,
        onVerifying: () -> Unit,
    ): RegionDownloadError? = withContext(Dispatchers.IO) {
        val base = MapServerUrl.normalize(serverUrl)
        if (base.isNullOrEmpty()) return@withContext RegionDownloadError.InvalidServerUrl
        val url = try {
            URL(RegionCatalogue.downloadUrl(base, region.urlPath))
        } catch (_: MalformedURLException) {
            return@withContext RegionDownloadError.InvalidServerUrl
        }
        // The compressed copy's address; a copy whose address can not be built is ignored (the plain file is fetched)
        val transferUrl = region.transfer?.let { t ->
            try {
                URL(RegionCatalogue.downloadUrl(base, t.urlPath))
            } catch (_: MalformedURLException) {
                null
            }
        }
        if (!dir.isDirectory && !dir.mkdirs()) return@withContext RegionDownloadError.Storage

        val target = File(dir, region.fileName)
        // One writer per file: a routing archive shared by two regions is downloaded by whoever comes first, the other
        // request waits here and then checks the installed file instead of writing the same .part
        val mutex = FileLocks.mutexFor(target)
        val waited = !mutex.tryLock()
        if (waited) mutex.lock()
        try {
            runLocked(region, url, transferUrl, target, waited, onProgress, onVerifying)
        } finally {
            mutex.unlock()
        }
    }

    private suspend fun runLocked(
        region: MapRegion,
        url: URL,
        transferUrl: URL?,
        target: File,
        waited: Boolean,
        onProgress: (Long) -> Unit,
        onVerifying: () -> Unit,
    ): RegionDownloadError? {
        val part = RegionStore.partFile(dir, region.fileName)
        // A cancelled earlier transfer of this file (either variant) can still be blocked in a read: wait until it has
        // stopped
        awaitTransfersStopped(dir, region.fileName, readTimeoutMs + 2_000L)
        if (target.isFile) {
            if (waited || verifyExisting) {
                // Somebody else installed it while this request was waiting: trust the bytes, not the record
                onVerifying()
                val same = try {
                    sha256Hex(target).equals(region.sha256, ignoreCase = true)
                } catch (_: IOException) {
                    false
                }
                coroutineContext.ensureActive()
                if (same) return null
            } else if (!replaceExisting) {
                return null
            }
        }
        val transfer = region.transfer
        var compressed = transferUrl != null && transfer != null &&
            TransferChoice.compressed(transfer, region.sizeBytes, region.sha256, dir, region.fileName)
        if (compressed && transfer != null) {
            // Not enough room for compressed + unpacked, but enough for the plain file (and no compressed part under way):
            // download plain, as before the compressed transfer existed
            val haveGz = RegionStore.partBytes(dir, TransferNames.gzName(region.fileName), transfer.bytes)
            val free = freeSpace(dir) + TransferNames.unpackFile(dir, region.fileName).length()
            val plainHave = RegionStore.partBytes(dir, region.fileName, region.sizeBytes)
            if (haveGz == 0L &&
                free < neededSpaceCompressed(transfer.bytes, 0L, region.sizeBytes) &&
                free >= (region.sizeBytes - plainHave).coerceAtLeast(0L) + RESERVE_BYTES
            ) {
                compressed = false
            }
        }
        // The partial files of the variant that is not used, and an unpacked leftover, are of no use any more
        TransferNames.unpackFile(dir, region.fileName).delete()
        if (compressed) {
            RegionStore.deletePartFiles(dir, region.fileName)
        } else {
            RegionStore.deletePartFiles(dir, TransferNames.gzName(region.fileName))
        }
        suspend fun once(fresh: Boolean): Attempt =
            if (compressed) {
                attemptCompressed(transferUrl!!, transfer!!, region, target, fresh, onProgress, onVerifying)
            } else {
                attempt(url, region, part, target, fresh, onProgress, onVerifying)
            }
        var attempt = once(fresh = false)
        if ((attempt.error == RegionDownloadError.HashMismatch || attempt.error == RegionDownloadError.SizeMismatch) && attempt.resumed) {
            // The partial file was the problem, not the server: once more from zero before this counts as a failure
            val retry = once(fresh = true)
            attempt = if (retry.error is RegionDownloadError.NotEnoughSpace) attempt else retry
        }
        val gzError = attempt.error
        if (compressed && (
                (gzError is RegionDownloadError.Http && (gzError.code == 404 || gzError.code == 410)) ||
                    gzError == RegionDownloadError.HashMismatch || gzError == RegionDownloadError.SizeMismatch
                )
        ) {
            // The compressed copy is missing or does not match (stale, or the server only has the plain files): the plain
            // file describes the same content, so one plain try before this counts as a failure
            RegionStore.deletePartFiles(dir, TransferNames.gzName(region.fileName))
            TransferNames.unpackFile(dir, region.fileName).delete()
            attempt = this.attempt(url, region, part, target, true, onProgress, onVerifying)
        }
        return attempt.error
    }

    // The compressed variant: <name>.gz is downloaded with the same resumable engine (its own partial file, meta file and
    // SHA-256 identity, so resume, If-Range and parallel ranges work on the compressed bytes), checked, unpacked into
    // <name>.unpack, checked against the plain size and SHA-256 and installed like a plain download. Progress is reported
    // in installed-byte units (scaled)
    private suspend fun attemptCompressed(
        url: URL,
        gz: RegionTransfer,
        region: MapRegion,
        target: File,
        fresh: Boolean,
        onProgress: (Long) -> Unit,
        onVerifying: () -> Unit,
    ): Attempt {
        val gzName = TransferNames.gzName(region.fileName)
        val unit = MapRegion(region.id, region.name, gzName, gz.bytes, gz.sha256, gz.urlPath)
        val gzPart = RegionStore.partFile(dir, gzName)
        if (fresh) RegionStore.deletePart(dir, region.fileName)
        if (gzPart.isFile && gzPart.length() > gz.bytes) RegionStore.deletePartFiles(dir, gzName)
        // A part that was preallocated for parallel ranges is as long as the whole file: what is really there is in its meta
        val have = RegionStore.partBytes(dir, gzName, gz.bytes)
        val needed = neededSpaceCompressed(gz.bytes, have, region.sizeBytes)
        if (freeSpace(dir) < needed) return Attempt(RegionDownloadError.NotEnoughSpace(needed), false)

        val scaled: (Long) -> Unit = { done -> onProgress(TransferScale.installed(done, gz.bytes, region.sizeBytes)) }
        scaled(have)
        val result = transfer(url, unit, gzPart, scaled)
        if (result.error != null) return Attempt(result.error, result.resumed)
        return installCompressed(unit, region, gzPart, target, onVerifying, result.sha256, result.resumed)
    }

    private suspend fun installCompressed(
        unit: MapRegion,
        region: MapRegion,
        gzPart: File,
        target: File,
        onVerifying: () -> Unit,
        // SHA-256 of the compressed bytes computed while they arrived (null: read the file once to find out)
        knownHash: String?,
        resumed: Boolean,
    ): Attempt {
        val length = gzPart.length()
        // Shorter: the connection ended early, the partial file is kept for the next try
        if (length < unit.sizeBytes) return Attempt(RegionDownloadError.Network, resumed)
        if (length > unit.sizeBytes) {
            RegionStore.deletePartFiles(dir, unit.fileName)
            return Attempt(RegionDownloadError.SizeMismatch, resumed)
        }
        onVerifying()
        val hashStart = System.currentTimeMillis()
        val hash = try {
            knownHash ?: sha256Hex(gzPart)
        } catch (_: IOException) {
            return Attempt(RegionDownloadError.Storage, resumed)
        }
        coroutineContext.ensureActive()
        // The compressed bytes are never unpacked without this check
        if (!hash.equals(unit.sha256, ignoreCase = true)) {
            RegionStore.deletePartFiles(dir, unit.fileName)
            return Attempt(RegionDownloadError.HashMismatch, resumed)
        }
        // The compressed file is complete and verified: from here on its bytes are not the problem (no retry from zero).
        // It stays on the disk until the unpacked file is installed
        val needed = region.sizeBytes + RESERVE_BYTES
        if (freeSpace(dir) < needed) return Attempt(RegionDownloadError.NotEnoughSpace(needed), false)
        val unpack = TransferNames.unpackFile(dir, region.fileName)
        val unpackStart = System.currentTimeMillis()
        // A cancel deletes the half unpacked file (GzipUnpack) and keeps the verified compressed file: the next run unpacks
        // it without the network
        val unpacked = GzipUnpack.unpack(gzPart, unpack, region.sizeBytes)
        com.smsoft.carnavigationhelper.data.transfer.TransferLog.log(
            "region",
            "unpack ${region.fileName} gz=$length plain=${(unpacked as? GzipUnpack.Result.Ok)?.bytes ?: unpacked} " +
                "hash=${if (knownHash != null) "while-downloading" else "reread"} " +
                "hash_ms=${unpackStart - hashStart} unpack_ms=${System.currentTimeMillis() - unpackStart}",
        )
        when (unpacked) {
            is GzipUnpack.Result.Ok -> {
                if (unpacked.bytes != region.sizeBytes || !unpacked.sha256.equals(region.sha256, ignoreCase = true)) {
                    // The server's pair does not fit together: neither file is kept
                    unpack.delete()
                    RegionStore.deletePartFiles(dir, unit.fileName)
                    return Attempt(RegionDownloadError.HashMismatch, false)
                }
            }
            GzipUnpack.Result.Corrupt, GzipUnpack.Result.Overrun -> {
                RegionStore.deletePartFiles(dir, unit.fileName)
                return Attempt(RegionDownloadError.HashMismatch, false)
            }
            GzipUnpack.Result.Storage -> return Attempt(RegionDownloadError.Storage, false)
        }
        try {
            coroutineContext.ensureActive()
            // The verified file replaces an older one in one step, so the old file stays whole until then
            try {
                Files.move(unpack.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(unpack.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (_: IOException) {
            unpack.delete()
            return Attempt(RegionDownloadError.Storage, false)
        } finally {
            // Cancelled before the rename: no unpacked file is left behind
            if (unpack.exists() && !coroutineContext.isActive) unpack.delete()
        }
        RegionStore.deletePart(dir, region.fileName)
        RegionStore.deleteSupersededRouting(dir, region.fileName)
        onChanged()
        return Attempt(null, false)
    }

    private suspend fun attempt(
        url: URL,
        region: MapRegion,
        part: File,
        target: File,
        fresh: Boolean,
        onProgress: (Long) -> Unit,
        onVerifying: () -> Unit,
    ): Attempt {
        if (fresh) RegionStore.deletePart(dir, region.fileName)
        var have = if (part.isFile) part.length() else 0L
        if (have > region.sizeBytes) {
            RegionStore.deletePart(dir, region.fileName)
            have = 0
        }
        // A part that was preallocated for parallel ranges is as long as the whole file: what is really there is in its meta
        have = RegionStore.partBytes(dir, region.fileName, region.sizeBytes)
        val needed = neededSpace(region.sizeBytes, have)
        if (freeSpace(dir) < needed) return Attempt(RegionDownloadError.NotEnoughSpace(needed), false)

        onProgress(have)
        val transfer = transfer(url, region, part, onProgress)
        if (transfer.error != null) return Attempt(transfer.error, transfer.resumed)
        return Attempt(install(region, part, target, onVerifying, transfer.sha256), transfer.resumed)
    }

    private data class Transfer(val error: RegionDownloadError?, val resumed: Boolean, val sha256: String? = null)

    // Fetches the missing parts of the file, resuming a partial file with a Range header, but only a partial file that
    // was started from exactly this catalogue entry (its meta file says so). The engine writes the bytes with one writer,
    // keeps the meta file (written ranges) up to date from its own thread, and has the SHA-256 ready at the end
    private suspend fun transfer(
        url: URL,
        region: MapRegion,
        part: File,
        onProgress: (Long) -> Unit,
    ): Transfer {
        val metaFile = RegionStore.metaFile(dir, region.fileName)
        val metaText = if (metaFile.isFile) runCatching { metaFile.readText() }.getOrNull() else null
        val meta = PartMeta.decode(metaText)
        val rangeMeta = RangeMeta.decode(metaText)
        var have = if (part.isFile) part.length() else 0L
        var ifRange: String? = null
        var resumed = false
        // The ranges of the partial file that are known to be on the disk
        val initial = RangeMap()
        when (val decision = ResumeRules.decide(have, region.sizeBytes, meta, region.sha256)) {
            ResumeDecision.Fresh -> {
                RegionStore.deletePart(dir, region.fileName)
                have = 0L
            }
            is ResumeDecision.Resume -> {
                ifRange = decision.ifRange
                resumed = true
                // The bytes behind the written ranges may be garbage after a power cut: they are fetched again. A meta
                // file of an older build knows only the synced length
                val ranges = rangeMeta?.ranges
                if (ranges != null && decision.ifRange != null) {
                    for (r in ranges.ranges()) {
                        val end = minOf(r.last + 1, have)
                        if (end > r.first) initial.add(r.first, end)
                    }
                    if (initial.prefix() < decision.from) initial.add(0, decision.from)
                } else {
                    initial.add(0, decision.from)
                }
            }
            // All bytes are here and they belong to this entry: only the hash check is left
            ResumeDecision.Complete -> return Transfer(null, true)
        }
        var outcome = request(url, region, part, metaFile, initial, ifRange, allowParallel = true, onProgress = onProgress)
        if (outcome == Outcome.RangeRefused) {
            // The partial file is useless for this server: start again from zero
            RegionStore.deletePart(dir, region.fileName)
            resumed = false
            outcome = request(url, region, part, metaFile, RangeMap(), null, allowParallel = true, onProgress = onProgress)
        }
        if (outcome == Outcome.Changed) {
            // The server's file is not the one the transfer started with (or it dropped the ranges): nothing of the part can
            // be trusted; one stream from zero
            RegionStore.deletePart(dir, region.fileName)
            resumed = false
            outcome = request(url, region, part, metaFile, RangeMap(), null, allowParallel = false, onProgress = onProgress)
        }
        return when (outcome) {
            is Outcome.Ok -> Transfer(null, resumed && !outcome.fromZero, outcome.sha256)
            Outcome.RangeRefused -> Transfer(RegionDownloadError.Http(416), false)
            Outcome.Changed -> Transfer(RegionDownloadError.Network, false)
            Outcome.Overrun -> {
                RegionStore.deletePart(dir, region.fileName)
                Transfer(RegionDownloadError.SizeMismatch, resumed)
            }
            is Outcome.Failed -> Transfer(outcome.error, resumed)
        }
    }

    // The transfer runs on its own thread: a cancel returns at once, the engine closes the connections and stops without
    // writing another byte (it saves the written ranges first, so the next download continues)
    private suspend fun request(
        url: URL,
        region: MapRegion,
        part: File,
        metaFile: File,
        initial: RangeMap,
        ifRange: String?,
        allowParallel: Boolean,
        onProgress: (Long) -> Unit,
    ): Outcome = suspendCancellableCoroutine { continuation ->
        val key = part.absolutePath
        running[key]?.join(readTimeoutMs + 2_000L)
        val cancel = TransferCancel()
        val answered = AtomicBoolean(false)
        val finished = AtomicBoolean(false)
        // The first of the transfer thread and the watchdog gives the answer
        fun answer(outcome: Outcome) {
            if (answered.compareAndSet(false, true) && continuation.isActive) continuation.resume(outcome)
        }
        val worker = thread(isDaemon = true, start = false, name = "region-download") {
            val outcome = try {
                fetch(url, region, part, metaFile, initial, ifRange, allowParallel, cancel, onProgress)
            } catch (_: Exception) {
                Outcome.Failed(RegionDownloadError.Network)
            } finally {
                finished.set(true)
                running.remove(key, Thread.currentThread())
            }
            answer(outcome)
        }
        running[key] = worker
        worker.start()
        // A device that slept (the car went to sleep) keeps a half-open socket: the read would block until the read
        // timeout. A clock that ran on while the monotonic clock stood still means the device was suspended: drop every
        // connection at once and let the caller open fresh ones (the engine is abandoned: it writes and saves nothing
        // more, a newer transfer owns the files)
        thread(isDaemon = true, name = "region-download-watch") {
            var wall = System.currentTimeMillis()
            var mono = System.nanoTime() / 1_000_000
            while (!finished.get()) {
                try {
                    Thread.sleep(WATCH_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    return@thread
                }
                val nowWall = System.currentTimeMillis()
                val nowMono = System.nanoTime() / 1_000_000
                if (!finished.get() && SuspendDetector.jumped(wall, mono, nowWall, nowMono)) {
                    // The abandoned engine stays in `running` until its thread has ended (it stops writing at once and its
                    // connections are closed): the next attempt waits for it, so a save of the old run can not land after
                    // the new run's meta file
                    cancel.abandon()
                    answer(Outcome.Failed(RegionDownloadError.Network))
                    return@thread
                }
                wall = nowWall
                mono = nowMono
            }
        }
        continuation.invokeOnCancellation { cancel.cancel() }
    }

    private fun fetch(
        url: URL,
        region: MapRegion,
        part: File,
        metaFile: File,
        initial: RangeMap,
        ifRange: String?,
        allowParallel: Boolean,
        cancel: TransferCancel,
        onProgress: (Long) -> Unit,
    ): Outcome {
        val http = TransferHttp(headers, connectTimeoutMs, readTimeoutMs)
        val engine = ParallelRangeDownloader(http, transferConfig, signals, TransferHub.regions, allowParallel, tag = "region")
        val result = engine.download(
            RangeJob(
                url.toString(), region.sizeBytes, part, metaFile, region.sha256, initial, ifRange,
                expectedSha256 = region.sha256, onProgress = onProgress,
            ),
            cancel,
        )
        return when (result) {
            is RangeResult.Ok -> Outcome.Ok(result.fromZero, result.sha256)
            is RangeResult.Failed -> when (result.kind) {
                RangeResult.Kind.NETWORK, RangeResult.Kind.CANCELLED -> Outcome.Failed(RegionDownloadError.Network)
                RangeResult.Kind.HTTP -> Outcome.Failed(RegionDownloadError.Http(result.httpCode))
                RangeResult.Kind.STORAGE -> Outcome.Failed(RegionDownloadError.Storage)
                RangeResult.Kind.RANGE_REFUSED -> Outcome.RangeRefused
                RangeResult.Kind.OVERRUN -> Outcome.Overrun
                RangeResult.Kind.CHANGED -> Outcome.Changed
            }
        }
    }

    private suspend fun install(
        region: MapRegion,
        part: File,
        target: File,
        onVerifying: () -> Unit,
        // SHA-256 computed while the bytes arrived (null: read the file once to find out)
        knownHash: String? = null,
    ): RegionDownloadError? {
        val length = part.length()
        // Shorter: the connection ended early, the partial file is kept for the next try
        if (length < region.sizeBytes) return RegionDownloadError.Network
        if (length > region.sizeBytes) {
            RegionStore.deletePart(dir, region.fileName)
            return RegionDownloadError.SizeMismatch
        }
        onVerifying()
        val hashStart = System.currentTimeMillis()
        val hash = try {
            knownHash ?: sha256Hex(part)
        } catch (_: IOException) {
            return RegionDownloadError.Storage
        }
        com.smsoft.carnavigationhelper.data.transfer.TransferLog.log(
            "region",
            "install ${region.fileName} size=$length hash=${if (knownHash != null) "while-downloading" else "reread"} " +
                "hash_ms=${System.currentTimeMillis() - hashStart}",
        )
        coroutineContext.ensureActive()
        // A complete partial file is never installed without this check
        if (!hash.equals(region.sha256, ignoreCase = true)) {
            RegionStore.deletePart(dir, region.fileName)
            return RegionDownloadError.HashMismatch
        }
        // The verified file replaces an older one in one step, so the old file stays whole until then
        try {
            try {
                Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (_: IOException) {
            return RegionDownloadError.Storage
        }
        RegionStore.deletePart(dir, region.fileName)
        RegionStore.deleteSupersededRouting(dir, region.fileName)
        onChanged()
        return null
    }
}
