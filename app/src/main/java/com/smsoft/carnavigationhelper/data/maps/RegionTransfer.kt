package com.smsoft.carnavigationhelper.data.maps

import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException
import kotlin.coroutines.coroutineContext

// Compressed transfers of region files. The catalogue entry (url, bytes, sha256) always describes the INSTALLED (plain)
// file; an optional "transfer" block describes a gzip copy of it that is smaller on the wire. The app downloads the
// compressed copy, checks its size and SHA-256, unpacks it next to the target, checks the size and SHA-256 of the plain
// result and installs it exactly like a plain download. The installed file never changes.

// The compressed copy of one region file: encoding (only "gzip" is known), address relative to the map server (or the
// add-on's absolute path), size and SHA-256 of the compressed bytes
@Serializable
data class RegionTransfer(
    val encoding: String,
    val urlPath: String,
    val bytes: Long,
    val sha256: String,
) {
    companion object {
        const val GZIP = "gzip"

        private val sha256Regex = Regex("[0-9a-fA-F]{64}")

        // The "transfer" object of a catalogue file entry, read leniently: anything that is not a complete, safe gzip
        // description (not an object, unknown encoding, bad url, bytes missing / not a number / <= 0, bad hash) is null,
        // and the file stays a plain file. Never throws
        fun parse(element: JsonElement?): RegionTransfer? {
            val o = element as? JsonObject ?: return null
            fun text(name: String): String? = (o[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val encoding = text("encoding") ?: return null
            if (encoding != GZIP) return null
            val url = text("url") ?: return null
            if (!RegionCatalogue.isSafeUrlPath(url)) return null
            val bytes = (o["bytes"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: return null
            if (bytes <= 0) return null
            val sha = text("sha256") ?: return null
            if (!sha256Regex.matches(sha)) return null
            return RegionTransfer(encoding, url, bytes, sha)
        }
    }
}

// Names of the temporary files of a compressed transfer, next to the target in its folder
object TransferNames {
    // The transfer unit "<name>.gz": its partial download is "<name>.gz.part" (+ ".gz.part.meta"), resumable like a plain one
    const val GZ = ".gz"

    // "<name>.unpack": the unpacked result before it is checked and renamed. Never resumed, no meta file
    const val UNPACK = ".unpack"

    fun gzName(fileName: String) = fileName + GZ

    fun unpackFile(dir: File, fileName: String) = File(dir, fileName + UNPACK)
}

object TransferChoice {
    // True = download the compressed copy. The same answer for RegionDownloader, remainingBytes and neededSpace.
    // A plain download that is already under way (its partial file belongs to this entry) and no compressed part yet: it
    // is finished plain instead of being thrown away
    fun compressed(transfer: RegionTransfer?, plainBytes: Long, plainSha: String, dir: File, name: String): Boolean {
        if (transfer == null || transfer.encoding != RegionTransfer.GZIP) return false
        if (transfer.bytes <= 0 || transfer.bytes >= plainBytes) return false
        if (RegionStore.partBytes(dir, name, plainBytes) > 0) {
            val metaFile = RegionStore.metaFile(dir, name)
            val meta = if (metaFile.isFile) PartMeta.decode(runCatching { metaFile.readText() }.getOrNull()) else null
            if (meta != null && meta.matches(plainSha, plainBytes) &&
                RegionStore.partBytes(dir, TransferNames.gzName(name), transfer.bytes) == 0L
            ) {
                return false
            }
        }
        return true
    }
}

object TransferScale {
    // Bytes of the compressed transfer -> installed-byte units (progress, "bytes here"). Double maths: done * plain in
    // Long overflows above about 3 GiB x 3 GiB
    fun installed(done: Long, transferBytes: Long, plainBytes: Long): Long {
        if (transferBytes <= 0 || plainBytes <= 0) return 0L
        val scaled = (done.coerceAtLeast(0L).toDouble() / transferBytes.toDouble() * plainBytes.toDouble()).toLong()
        return minOf(plainBytes, scaled).coerceAtLeast(0L)
    }
}

// Streams a gzip file (or stream) into a fresh output file: SHA-256 of the output while it is written, fsync at the end.
// Stops as soon as more than expectedBytes come out (a gzip bomb never fills the disk). The output is deleted on every
// result except Ok and on a cancel (it is never resumed)
object GzipUnpack {
    const val BUFFER_SIZE = 256 * 1024

    sealed interface Result {
        data class Ok(val bytes: Long, val sha256: String) : Result

        // Not gzip, damaged or cut short
        data object Corrupt : Result

        // The folder or the file can not be written (or the input file can not be read)
        data object Storage : Result

        // More bytes than expected came out
        data object Overrun : Result
    }

    suspend fun unpack(source: File, out: File, expectedBytes: Long, bufferSize: Int = BUFFER_SIZE): Result {
        val input = try {
            FileInputStream(source)
        } catch (_: IOException) {
            return Result.Storage
        }
        return input.use { unpack(it, out, expectedBytes, bufferSize) }
    }

    suspend fun unpack(compressed: InputStream, out: File, expectedBytes: Long, bufferSize: Int = BUFFER_SIZE): Result {
        var ok = false
        try {
            val result = run(compressed, out, expectedBytes, bufferSize)
            ok = result is Result.Ok
            return result
        } finally {
            if (!ok) runCatching { out.delete() }
        }
    }

    private suspend fun run(compressed: InputStream, out: File, expectedBytes: Long, bufferSize: Int): Result {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(bufferSize)
        var done = 0L
        val gz = try {
            GZIPInputStream(compressed, bufferSize)
        } catch (_: ZipException) {
            return Result.Corrupt
        } catch (_: EOFException) {
            return Result.Corrupt
        } catch (_: IOException) {
            return Result.Storage
        }
        val output = try {
            FileOutputStream(out)
        } catch (_: IOException) {
            return Result.Storage
        }
        // gz is closed too (releases the inflater's native memory now, not at finalization)
        gz.use { output.use {
            while (true) {
                coroutineContext.ensureActive()
                val n = try {
                    gz.read(buffer)
                } catch (_: ZipException) {
                    return Result.Corrupt
                } catch (_: EOFException) {
                    return Result.Corrupt
                } catch (_: IOException) {
                    return Result.Storage
                }
                if (n < 0) break
                if (done + n > expectedBytes) return Result.Overrun
                try {
                    output.write(buffer, 0, n)
                } catch (_: IOException) {
                    return Result.Storage
                }
                digest.update(buffer, 0, n)
                done += n
            }
            try {
                output.flush()
                output.fd.sync()
            } catch (_: IOException) {
                return Result.Storage
            }
        } }
        return Result.Ok(done, digest.digest().joinToString("") { "%02x".format(it) })
    }
}
