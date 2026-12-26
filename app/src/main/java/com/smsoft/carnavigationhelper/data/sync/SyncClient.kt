package com.smsoft.carnavigationhelper.data.sync

import com.smsoft.carnavigationhelper.data.transfer.BandwidthProbe
import com.smsoft.carnavigationhelper.data.transfer.FileFetcher
import com.smsoft.carnavigationhelper.data.transfer.HttpFailure
import com.smsoft.carnavigationhelper.data.transfer.HttpReply
import com.smsoft.carnavigationhelper.data.transfer.ParallelRangeDownloader
import com.smsoft.carnavigationhelper.data.transfer.PartFiles
import com.smsoft.carnavigationhelper.data.transfer.ProbeResult
import com.smsoft.carnavigationhelper.data.transfer.ProbeRules
import com.smsoft.carnavigationhelper.data.transfer.RangeJob
import com.smsoft.carnavigationhelper.data.transfer.RangeMap
import com.smsoft.carnavigationhelper.data.transfer.RangeResult
import com.smsoft.carnavigationhelper.data.transfer.SignalSource
import com.smsoft.carnavigationhelper.data.transfer.NoSignals
import com.smsoft.carnavigationhelper.data.transfer.TransferCancel
import com.smsoft.carnavigationhelper.data.transfer.TransferConfig
import com.smsoft.carnavigationhelper.data.transfer.TransferHttp
import com.smsoft.carnavigationhelper.data.transfer.TransferLog
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLEncoder
import java.security.MessageDigest

// HTTP client for the add-on's sync API. Blocking calls: run them on Dispatchers.IO.
// Network errors are IOException (retry later); everything else is SyncException. For a single file, a 4xx answer
// (SyncException, not retryable) means "skip this file" and a 5xx answer (retryable) means "try the rest later".
// The connections are kept alive and shared by the parallel file workers (a body that was read to its end is never
// disconnected). Older add-ons that do not know Range, X-Max-Streams or /api/probe keep working: they get plain
// single-stream downloads.
class SyncClient(
    baseUrl: String,
    token: String,
    private val signals: SignalSource = NoSignals,
    val config: TransferConfig = MUSIC_CONFIG,
    // Largest music list that is read (a big library passes the 5 MB of BoundedRead). Lower only in tests
    private val maxListingBytes: Long = MAX_LISTING_BYTES,
) {
    private val base = baseUrl.trim().trimEnd('/')
    private val json = Json { ignoreUnknownKeys = true }
    private val http = TransferHttp(mapOf("Authorization" to "Bearer $token"), connectTimeoutMs = 10_000, readTimeoutMs = 60_000)
    private val fetcher = FileFetcher(http, config)

    init {
        if (!base.startsWith("http://", ignoreCase = true) && !base.startsWith("https://", ignoreCase = true)) {
            throw SyncException(SyncFailure.BAD_ADDRESS, retryable = false)
        }
    }

    // X-Max-Streams of the last answer of the add-on (null: an older add-on)
    @Volatile
    var serverMaxStreams: Int? = null
        private set

    @OptIn(ExperimentalSerializationApi::class)
    fun listFiles(): List<RemoteFile> {
        val reply = http.get("$base/api/v1/files")
        reply.use { r ->
            checkStatus(r.code, r)
            r.maxStreams?.let { serverMaxStreams = it }
            // Decoded from the stream (the text is never held whole). An IOException of the network stays one (retry later)
            val body = CappedInputStream(r.input, maxListingBytes)
            try {
                val files = json.decodeFromStream(ListSerializer(RemoteFile.serializer()), body)
                r.bodyConsumed = true
                return files
            } catch (_: ListingTooLarge) {
                throw SyncException(SyncFailure.BAD_ANSWER, retryable = false)
            } catch (_: SerializationException) {
                throw SyncException(SyncFailure.BAD_ANSWER, retryable = false)
            }
        }
    }

    private class ListingTooLarge : IOException("The list is too large")

    // Counts what is read and fails as soon as there is more than max
    private class CappedInputStream(input: InputStream, private val max: Long) : FilterInputStream(input) {
        private var count = 0L

        override fun read(): Int = super.read().also { if (it >= 0) add(1) }

        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) add(it) }

        private fun add(n: Int) {
            count += n
            if (count > max) throw ListingTooLarge()
        }
    }

    // Bytes copied, and their SHA-256 (hex) when the list sent one to compare with
    data class Downloaded(val bytes: Long, val sha256: String?)

    // Copies one file into out (writes of 1 MiB, reads that fill a 256 KiB buffer). The cancel is checked between buffers
    // and closes the connection, so a stop does not wait for the whole file. The hash is computed while streaming, so a
    // same-size corruption is caught without reading the file again. onBytes gets the bytes handed to out
    //
    // A 503 is the add-on's stream budget ("busy", with Retry-After): the file is asked for again after the time it names,
    // up to BUSY_RETRIES times, and onBusy tells the caller's stream controller (it takes a stream away). Only when the
    // add-on stays busy, or answers another 5xx, does the failure reach the caller as a retryable SyncException
    fun download(
        file: RemoteFile,
        out: OutputStream,
        cancel: TransferCancel,
        onBytes: (Long) -> Unit = {},
        onBusy: () -> Unit = {},
    ): Downloaded {
        var busy = 0
        while (true) {
            try {
                val result = fetcher.fetch(fileUrl(file), out, cancel, wantHash = SyncRules.expectedSha256(file) != null, onBytes = onBytes)
                val ms = result.totalMs.coerceAtLeast(1)
                TransferLog.log(
                    "music",
                    "file ${file.name} bytes=${result.bytes} first_byte_ms=${result.firstByteMs} transfer_ms=$ms " +
                        "mbps=${"%.2f".format(result.bytes / 1048576.0 / (ms / 1000.0))}",
                )
                return Downloaded(result.bytes, result.sha256)
            } catch (e: HttpFailure) {
                if (e.code == 503) {
                    onBusy()
                    if (busy++ < BUSY_RETRIES) {
                        waitFor(busyWaitMs(e.retryAfterSeconds), cancel)
                        continue
                    }
                }
                throw statusException(e.code)
            }
        }
    }

    // Waits, ending at once (CancellationException) when the transfer is cancelled
    private fun waitFor(ms: Long, cancel: TransferCancel) {
        val until = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < until) {
            cancel.throwIfCancelled()
            Thread.sleep(minOf(50L, ms.coerceAtLeast(1)))
        }
        cancel.throwIfCancelled()
    }

    // A big file: parallel Range requests (or one stream) into a partial file in tmpDir that survives a stop and is
    // continued by the next run, then one large copy into out. The partial file belongs to this exact listing entry
    // (name, size, date) and is only continued with a validator (strong ETag / Last-Modified), so a changed file can not
    // be mixed in. Falls back to the plain stream when the local disk can not hold the partial file
    fun downloadLarge(
        file: RemoteFile,
        // Opens the target; called after the bytes are here (the caller closes nothing, the stream is closed here)
        openOut: () -> OutputStream,
        tmpDir: File,
        cancel: TransferCancel,
        onBytes: (Long) -> Unit = {},
        maxStreams: Int = config.kMax,
        onBusy: () -> Unit = {},
    ): Downloaded {
        val key = partKey(file)
        if (!tmpDir.isDirectory && !tmpDir.mkdirs()) return openOut().use { download(file, it, cancel, onBytes, onBusy) }
        val part = File(tmpDir, "$key.part")
        val meta = File(tmpDir, "$key.part.meta")
        var allowParallel = true
        var attempt = 0
        while (true) {
            val initial = RangeMap()
            var ifRange: String? = null
            val saved = PartFiles.loadMeta(meta)
            if (saved != null && saved.identity == key && saved.size == file.size && part.isFile) {
                val validator = saved.etag?.takeIf { !it.startsWith("W/") } ?: saved.lastModified
                if (validator != null) {
                    ifRange = validator
                    saved.doneRanges().ranges().forEach { r ->
                        val end = minOf(r.last + 1, part.length())
                        if (end > r.first) initial.add(r.first, end)
                    }
                }
            }
            if (initial.isEmpty) {
                part.delete()
                meta.delete()
            }
            val resumedBytes = initial.total()
            if (tmpDir.usableSpace < file.size - resumedBytes + RESERVE_BYTES) {
                return openOut().use { download(file, it, cancel, onBytes, onBusy) }
            }
            if (resumedBytes > 0) onBytes(resumedBytes)
            var reported = resumedBytes
            val downloader = ParallelRangeDownloader(
                http, config.copy(kMax = minOf(config.kMax, maxStreams)), signals, tracker = null, allowParallel = allowParallel, tag = "music-large",
            )
            val result = downloader.download(
                RangeJob(
                    fileUrl(file), file.size, part, meta, key, initial, ifRange, SyncRules.expectedSha256(file),
                    onProgress = { total ->
                        val delta = total - reported
                        if (delta > 0) {
                            reported = total
                            onBytes(delta)
                        }
                    },
                ),
                cancel,
            )
            when (result) {
                is RangeResult.Ok -> {
                    val done = try {
                        openOut().use { out -> copyPart(part, out, cancel, onBytes = { }, knownSha = result.sha256) }
                    } catch (e: StorageException) {
                        // The music folder could not take the copy (a full disk): the complete part would be copied and fail
                        // again at every run, holding as much space as the file. It is downloaded again when there is room
                        part.delete()
                        meta.delete()
                        throw e
                    }
                    part.delete()
                    meta.delete()
                    return done
                }
                is RangeResult.Failed -> when (result.kind) {
                    RangeResult.Kind.CANCELLED -> throw CancellationException("Sync stopped")
                    RangeResult.Kind.NETWORK -> throw IOException("Connection lost during a large file")
                    RangeResult.Kind.HTTP -> {
                        if (result.httpCode == 503) onBusy()
                        throw statusException(result.httpCode)
                    }
                    RangeResult.Kind.OVERRUN -> {
                        part.delete()
                        meta.delete()
                        return Downloaded(file.size + 1, null)
                    }
                    RangeResult.Kind.STORAGE -> {
                        part.delete()
                        meta.delete()
                        return openOut().use { download(file, it, cancel, onBytes, onBusy) }
                    }
                    RangeResult.Kind.CHANGED, RangeResult.Kind.RANGE_REFUSED -> {
                        part.delete()
                        meta.delete()
                        allowParallel = false
                        if (attempt++ >= 1) throw IOException("The file keeps changing on the server")
                    }
                }
            }
        }
    }

    // The bytes already in the partial file counted when the plan was made; here only the copy into the target
    private fun copyPart(part: File, out: OutputStream, cancel: TransferCancel, onBytes: (Long) -> Unit, knownSha: String?): Downloaded {
        val digest = if (knownSha == null) MessageDigest.getInstance("SHA-256") else null
        val buffer = ByteArray(1024 * 1024)
        var total = 0L
        java.io.FileInputStream(part).use { input ->
            while (true) {
                cancel.throwIfCancelled()
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                digest?.update(buffer, 0, n)
                total += n
                onBytes(n.toLong())
            }
        }
        out.flush()
        return Downloaded(total, knownSha ?: digest?.digest()?.joinToString("") { "%02x".format(it) })
    }

    // The network's speed ceiling and the best stream count (the add-on's /api/probe); null while navigating or driving,
    // unsupported = an older add-on
    fun probe(cancel: TransferCancel): ProbeResult? {
        // A result of the last hours for this server is reused: the link has not changed since the last sync
        ProbeRules.cached(base, System.currentTimeMillis())?.let {
            it.serverMaxStreams?.let { max -> serverMaxStreams = max }
            TransferLog.log("probe", "cached ceiling=${"%.1f".format(it.cNet / 1048576.0)} MB/s k0=${it.k0}")
            return it
        }
        val result = BandwidthProbe(http, base, signals).measure(cancel, config.kMax)
        result?.serverMaxStreams?.let { serverMaxStreams = it }
        result?.let { ProbeRules.remember(base, it, System.currentTimeMillis()) }
        return result
    }

    private fun fileUrl(file: RemoteFile): String {
        val encoded = URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")
        return "$base/api/v1/files/$encoded"
    }

    private fun checkStatus(code: Int, reply: HttpReply) {
        if (code == 200) return
        reply.discardBody()
        throw statusException(code)
    }

    private fun statusException(code: Int): SyncException = when (code) {
        401 -> SyncException(SyncFailure.WRONG_TOKEN, retryable = false)
        else -> SyncException(SyncFailure.SERVER_ERROR, retryable = code >= 500)
    }

    companion object {
        // Times a file is asked for again after a 503 (the add-on's stream budget) before it counts as a server problem
        const val BUSY_RETRIES = 3

        const val MAX_LISTING_BYTES = 32L * 1024 * 1024

        // The pause after a 503: what Retry-After says (the add-on says 2), between 0 and 5 seconds, 2 when it says nothing
        fun busyWaitMs(retryAfterSeconds: Int?): Long = (retryAfterSeconds ?: 2).coerceIn(0, 5) * 1000L

        // Bytes of a big file that its partial file in tmpDir already holds (0 = none, or it is not this listing entry's)
        fun resumedBytes(file: RemoteFile, tmpDir: File): Long {
            val key = partKey(file)
            val part = File(tmpDir, "$key.part")
            val saved = PartFiles.loadMeta(File(tmpDir, "$key.part.meta"))
            if (saved == null || saved.identity != key || saved.size != file.size || !part.isFile) return 0L
            if (saved.etag?.takeIf { !it.startsWith("W/") } == null && saved.lastModified == null) return 0L
            val have = RangeMap()
            saved.doneRanges().ranges().forEach { r ->
                val end = minOf(r.last + 1, part.length())
                if (end > r.first) have.add(r.first, end)
            }
            return have.total()
        }

        // Name of the partial file of a big file: it belongs to exactly this listing entry
        fun partKey(file: RemoteFile): String =
            MessageDigest.getInstance("SHA-256").digest("${file.name}|${file.size}|${file.mtime}".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        // Music files: up to 6 files at once (the SAF/FUSE write path of a weak box is the usual limit), files above
        // LARGE_FILE_BYTES as parallel ranges
        val MUSIC_CONFIG = TransferConfig(kMax = 6, startStreams = 3, parallelMinBytes = 32L * 1024 * 1024, legacyMaxStreams = 2)

        // Files above this size use the resumable range download
        const val LARGE_FILE_BYTES = 32L * 1024 * 1024
        private const val RESERVE_BYTES = 64L * 1024 * 1024
    }
}
