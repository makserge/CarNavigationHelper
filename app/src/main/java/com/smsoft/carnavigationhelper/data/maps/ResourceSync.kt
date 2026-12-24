package com.smsoft.carnavigationhelper.data.maps

import com.smsoft.carnavigationhelper.data.BoundedRead
import com.smsoft.carnavigationhelper.data.transfer.ParallelRangeDownloader
import com.smsoft.carnavigationhelper.data.transfer.PartFiles
import com.smsoft.carnavigationhelper.data.transfer.RangeJob
import com.smsoft.carnavigationhelper.data.transfer.RangeMap
import com.smsoft.carnavigationhelper.data.transfer.RangeResult
import com.smsoft.carnavigationhelper.data.transfer.TransferCancel
import com.smsoft.carnavigationhelper.data.transfer.TransferConfig
import com.smsoft.carnavigationhelper.data.transfer.TransferHttp
import com.smsoft.carnavigationhelper.data.transfer.runTransfer
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption

// The app's own small data files that go stale and have a source on the add-on: today the charger databases
// (chargers/*.sqlite). The add-on lists them at GET /api/resources/manifest; the app compares size and SHA-256 with what
// it has and replaces a file that differs. An add-on without the endpoint (404) is not an error. The pure parts are here
// and unit-tested, the file work follows below.

// One file of the manifest
data class RemoteResource(val kind: String, val name: String, val size: Long, val sha256: String)

object ResourceManifest {
    const val KIND_CHARGERS = "chargers"
    const val MAX_FILES = 20
    const val MAX_BYTES = 512L * 1024 * 1024
    private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,79}\\.sqlite")
    private val SHA = Regex("[0-9a-fA-F]{64}")
    private val json = Json { ignoreUnknownKeys = true }

    fun validName(name: String): Boolean = NAME.matches(name) && ".." !in name

    // Entries that fail the checks are skipped as a whole; a text that is not a manifest gives an empty list
    fun parse(text: String): List<RemoteResource> {
        val root = try {
            json.parseToJsonElement(text).jsonObject
        } catch (_: Exception) {
            return emptyList()
        }
        val array = root["resources"] as? JsonArray ?: return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<RemoteResource>()
        for (el in array) {
            val o = el as? JsonObject ?: continue
            val kind = (o["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
            val name = (o["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
            val size = (o["size"] as? JsonPrimitive)?.longOrNull ?: continue
            val sha = (o["sha256"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
            if (kind != KIND_CHARGERS || !validName(name) || size <= 0 || size > MAX_BYTES || !SHA.matches(sha)) continue
            if (!seen.add("$kind/$name")) continue
            out += RemoteResource(kind, name, size, sha.lowercase())
            if (out.size >= MAX_FILES) break
        }
        return out
    }

    // What to fetch: files the device does not have, or has with another size or hash. [localSha] gives the SHA-256 of the
    // installed file or null when there is none; it is asked only when the size already matches
    fun toFetch(remote: List<RemoteResource>, localSize: (RemoteResource) -> Long?, localSha: (RemoteResource) -> String?): List<RemoteResource> =
        remote.filter { r ->
            val size = localSize(r)
            size == null || size != r.size || !r.sha256.equals(localSha(r), ignoreCase = true)
        }

    // Enough room for the new file next to the old one (the old one stays until the new one is verified)
    fun hasSpace(r: RemoteResource, freeBytes: Long): Boolean = freeBytes >= r.size + RegionDownloader.RESERVE_BYTES
}

sealed interface ResourceOutcome {
    // The add-on did not answer (no network, timeout, wrong token): the weekly time is not stored, the next start tries again
    data object Unreachable : ResourceOutcome

    // The add-on answered but has no such endpoint (an older add-on): nothing to do
    data object NoEndpoint : ResourceOutcome
    // listed: usable entries of the manifest; pending: files the device does not have as listed
    data class Done(
        val updated: Int,
        val failed: Int,
        val listed: Int,
        val pending: List<RemoteResource> = emptyList(),
    ) : ResourceOutcome
}

// What waits for the download button
data class ResourcePending(val count: Int, val bytes: Long) {
    fun encode(): String = "$count:$bytes"

    companion object {
        fun of(files: List<RemoteResource>): ResourcePending? =
            if (files.isEmpty()) null else ResourcePending(files.size, files.sumOf { it.size })

        fun decode(text: String): ResourcePending? {
            val count = text.substringBefore(':', "").toIntOrNull()?.takeIf { it > 0 } ?: return null
            val bytes = text.substringAfter(':').toLongOrNull() ?: return null
            return ResourcePending(count, bytes)
        }
    }
}

enum class ResourceDownloadState { IDLE, DOWNLOADING, FAILED, NEEDS_NETWORK }

object ResourceRules {
    // The weekly time is stored only for a check that found a list and lost no file: an empty manifest or a missing
    // endpoint is asked again
    fun succeeded(outcome: ResourceOutcome): Boolean =
        outcome is ResourceOutcome.Done && outcome.listed > 0 && outcome.failed == 0

    // Only the first charger database is downloaded without the user (and an unfinished first download goes on);
    // everything else waits for the button
    fun automatic(hasDatabase: Boolean, firstUnfinished: Boolean): Boolean = !hasDatabase || firstUnfinished
}

// Downloads what the manifest says is new into the chargers folder. Each file goes to a ".part" file next to the target (not
// read by the charger source), size and SHA-256 are checked, then it replaces the old file in one atomic move. A failure
// deletes the part file and keeps the old file
class ResourceUpdater(private val dir: (String) -> File) {
    // Asks for the list and compares; nothing is downloaded
    suspend fun check(base: String, token: String): ResourceOutcome {
        val manifestText = try {
            httpText("$base/api/resources/manifest", token)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return ResourceOutcome.Unreachable
        }
        when (manifestText.code) {
            404, 405 -> return ResourceOutcome.NoEndpoint
            in 200..299 -> Unit
            else -> return ResourceOutcome.Unreachable
        }
        val remote = ResourceManifest.parse(manifestText.body.orEmpty())
        val todo = ResourceManifest.toFetch(
            remote,
            localSize = { r -> File(dir(r.kind), r.name).takeIf { it.isFile }?.length() },
            localSha = { r -> runCatching { RegionDownloader.sha256Hex(File(dir(r.kind), r.name)) }.getOrNull() },
        )
        return ResourceOutcome.Done(updated = 0, failed = 0, listed = remote.size, pending = todo)
    }

    // Downloads the pending files of a check. The result's pending files are the ones that failed
    suspend fun download(base: String, token: String, checked: ResourceOutcome.Done): ResourceOutcome.Done {
        val failed = checked.pending.filter { !fetch(base, token, it) }
        return ResourceOutcome.Done(checked.pending.size - failed.size, failed.size, checked.listed, failed)
    }

    private class Text(val code: Int, val body: String?)

    private fun httpText(address: String, token: String): Text {
        var c: HttpURLConnection? = null
        try {
            c = URL(address).openConnection() as HttpURLConnection
            c.connectTimeout = 4_000
            c.readTimeout = 8_000
            c.instanceFollowRedirects = false
            c.setRequestProperty("Accept", "application/json")
            for ((n, v) in HaConfig.bearer(token)) c.setRequestProperty(n, v)
            val code = c.responseCode
            val body = if (code in 200..299) c.inputStream.use { BoundedRead.textOrNull(it) } else null
            return Text(code, body)
        } finally {
            c?.disconnect()
        }
    }

    // A file goes through the transfer engine: a partial file with a meta file that survives a lost connection and is
    // continued with Range/If-Range, one writer, the SHA-256 computed while the bytes arrive. Big files of an add-on
    // that allows it come as parallel ranges; an older add-on (no X-Max-Streams) gets one stream
    private suspend fun fetch(base: String, token: String, r: RemoteResource): Boolean {
        val target = File(dir(r.kind), r.name)
        // The USB import writes the same part file: one writer at a time
        val mutex = FileLocks.mutexFor(target)
        val waited = !mutex.tryLock()
        if (waited) mutex.lock()
        try {
            return runTransfer { cancel ->
                // Whoever had the lock may have installed exactly this file
                (waited && isCurrent(target, r)) || fetchBlocking(base, token, r, cancel)
            }
        } finally {
            mutex.unlock()
        }
    }

    private fun isCurrent(target: File, r: RemoteResource): Boolean =
        target.isFile && target.length() == r.size &&
            runCatching { RegionDownloader.sha256Hex(target) }.getOrNull().equals(r.sha256, ignoreCase = true)

    private fun fetchBlocking(base: String, token: String, r: RemoteResource, cancel: TransferCancel): Boolean {
        val target = File(dir(r.kind), r.name)
        val folder = target.parentFile ?: return false
        val part = File(folder, r.name + ".part")
        val meta = File(folder, r.name + ".part.meta")
        try {
            if (!ResourceManifest.hasSpace(r, folder.usableSpace)) return false
            val http = TransferHttp(HaConfig.bearer(token), 4_000, 20_000)
            val url = "$base/api/resources/files/${r.kind}/${r.name}"
            var allowParallel = true
            var attempt = 0
            while (true) {
                // A partial file is continued only when it belongs to this manifest entry and the server can vouch for it
                val initial = RangeMap()
                var ifRange: String? = null
                val saved = PartFiles.loadMeta(meta)
                if (saved != null && saved.identity.equals(r.sha256, ignoreCase = true) && saved.size == r.size && part.isFile) {
                    val validator = saved.etag?.takeIf { !it.startsWith("W/") } ?: saved.lastModified
                    if (validator != null) {
                        ifRange = validator
                        for (range in saved.doneRanges().ranges()) {
                            val end = minOf(range.last + 1, part.length())
                            if (end > range.first) initial.add(range.first, end)
                        }
                    }
                }
                if (initial.isEmpty) {
                    part.delete()
                    meta.delete()
                }
                val engine = ParallelRangeDownloader(http, RESOURCE_CONFIG, tag = "resource", allowParallel = allowParallel)
                when (val result = engine.download(RangeJob(url, r.size, part, meta, r.sha256, initial, ifRange, r.sha256), cancel)) {
                    is RangeResult.Ok -> {
                        val hash = result.sha256 ?: RegionDownloader.sha256Hex(part)
                        if (part.length() != r.size || !r.sha256.equals(hash, ignoreCase = true)) {
                            part.delete()
                            meta.delete()
                            return false
                        }
                        Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                        meta.delete()
                        return true
                    }
                    is RangeResult.Failed -> when (result.kind) {
                        // The partial file stays: the next run continues it
                        RangeResult.Kind.NETWORK, RangeResult.Kind.CANCELLED -> return false
                        RangeResult.Kind.CHANGED, RangeResult.Kind.RANGE_REFUSED -> {
                            part.delete()
                            meta.delete()
                            allowParallel = false
                            if (attempt++ >= 1) return false
                        }
                        else -> {
                            part.delete()
                            meta.delete()
                            return false
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }
    }

    private companion object {
        // Resources: one stream unless the add-on says it allows more
        val RESOURCE_CONFIG = TransferConfig(kMax = 4, startStreams = 2, legacyMaxStreams = 1, connectTimeoutMs = 4_000, readTimeoutMs = 20_000)
    }
}
