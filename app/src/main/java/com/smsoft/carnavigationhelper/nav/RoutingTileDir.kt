package com.smsoft.carnavigationhelper.nav

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Precaution for tile extracts of [LIMIT_BYTES] or more. Added on 2026-11-24 when a 4.7 GB extract failed every route;
 * the cause turned out to be that extract itself (built without Valhalla's hierarchy, level 2 tiles only - see
 * tools/routing_check.py), NOT its size. Whether the routing library reads tiles past 4 GiB in a .tar is untested; the
 * folder avoids the question. Such an extract is unpacked once into a tile folder
 * `<name>.tar.d/` (the tar's own `2/000/789/881.gph` layout), which Valhalla reads with `usingTilesDir` - each tile is
 * its own small file there, so no offset is large. The folder carries a [MARKER] with the size and date of the .tar it
 * was made from; a replaced or deleted .tar makes it stale.
 */
object RoutingTileDir {
    const val LIMIT_BYTES = 4L * 1024 * 1024 * 1024
    const val SUFFIX = ".d"
    const val MARKER = ".complete"
    private const val TEMP_SUFFIX = ".d.tmp"
    private const val RESERVE_BYTES = 200L * 1024 * 1024

    fun needsDir(tar: File): Boolean = tar.length() >= LIMIT_BYTES

    fun dirFor(tar: File): File = File(tar.parentFile, tar.name + SUFFIX)

    fun stamp(tar: File): String = "${tar.length()}|${tar.lastModified()}"

    /** The tile folder of [tar] when it is complete and made from this very file, else null. */
    fun readyDir(tar: File): File? {
        val dir = dirFor(tar)
        val marker = File(dir, MARKER)
        return if (marker.isFile && runCatching { marker.readText().trim() }.getOrNull() == stamp(tar)) dir else null
    }

    /**
     * The tile source to route with from the files of the routing folder: the largest extract, as a folder when it
     * needs one. While that folder is not ready, the largest extract below the limit (or null) is used instead, and
     * [pending] is the extract that still has to be unpacked.
     */
    data class Choice(val tar: File?, val dir: File?, val pending: File?)

    fun choose(files: List<File>, sizeOf: (File) -> Long = { it.length() }): Choice {
        val tars = files.filter { it.isFile && it.extension == "tar" }.sortedBy { it.name }
        val largest = tars.maxByOrNull(sizeOf) ?: return Choice(null, null, null)
        if (sizeOf(largest) < LIMIT_BYTES) return Choice(largest, null, null)
        readyDir(largest)?.let { return Choice(largest, it, null) }
        val fallback = tars.filter { sizeOf(it) < LIMIT_BYTES }.maxByOrNull(sizeOf)
        return Choice(fallback, null, largest)
    }

    /** Deletes tile folders (and unfinished ones) whose .tar is gone or no longer matches. */
    fun cleanup(routingDir: File) {
        routingDir.listFiles()?.forEach { f ->
            if (!f.isDirectory) return@forEach
            when {
                f.name.endsWith(TEMP_SUFFIX) -> f.deleteRecursively()
                f.name.endsWith(".tar$SUFFIX") -> {
                    val tar = File(routingDir, f.name.removeSuffix(SUFFIX))
                    if (!tar.isFile || readyDir(tar) == null) f.deleteRecursively()
                }
            }
        }
    }

    /**
     * Unpacks [tar] into its tile folder: into `<name>.tar.d.tmp` first, then the marker, then a rename, so a
     * half-written folder is never used. [freeBytes] is the free space of the routing folder. Returns the folder.
     */
    fun unpack(tar: File, freeBytes: () -> Long = { tar.parentFile?.usableSpace ?: 0L }, cancelled: () -> Boolean = { false }): File {
        val stampBefore = stamp(tar)
        val dir = dirFor(tar)
        val temp = File(tar.parentFile, tar.name + TEMP_SUFFIX)
        temp.deleteRecursively()
        if (freeBytes() < tar.length() + RESERVE_BYTES) {
            throw IOException("Not enough free space to unpack ${tar.name}: ${tar.length() + RESERVE_BYTES} bytes needed")
        }
        try {
            BufferedInputStream(FileInputStream(tar), 1 shl 20).use { input ->
                TarReader.extract(input, temp, cancelled)
            }
            if (stamp(tar) != stampBefore) throw IOException("${tar.name} changed while it was unpacked")
            File(temp, MARKER).writeText(stampBefore)
            dir.deleteRecursively()
            if (!temp.renameTo(dir)) throw IOException("Could not rename ${temp.name}")
            return dir
        } finally {
            temp.deleteRecursively()
        }
    }

    // One unpack at a time per process; a route that needs a folder starts it and routes with the fallback meanwhile
    private val running = AtomicBoolean(false)

    fun unpackInBackground(tar: File, onDone: () -> Unit = {}) {
        if (!running.compareAndSet(false, true)) return
        Thread({
            try {
                cleanup(tar.parentFile ?: return@Thread)
                if (readyDir(tar) == null) unpack(tar)
                onDone()
            } catch (_: Exception) {
                // Tried again on the next route
            } finally {
                running.set(false)
            }
        }, "routing-tile-dir").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    fun isUnpacking(): Boolean = running.get()
}

/**
 * A minimal reader for the tar files Valhalla writes (ustar with pax `x` headers, GNU `L` long names). Regular files
 * are written under [target] with their relative path; directories, links and other entries are skipped. A path that
 * is absolute or contains `..` is refused.
 */
internal object TarReader {
    private const val BLOCK = 512

    fun extract(input: InputStream, target: File, cancelled: () -> Boolean = { false }): Int {
        val root = target.canonicalFile
        root.mkdirs()
        val header = ByteArray(BLOCK)
        val buffer = ByteArray(1 shl 16)
        var paxPath: String? = null
        var paxSize: Long? = null
        var longName: String? = null
        var count = 0
        while (true) {
            if (cancelled()) throw IOException("cancelled")
            if (!readBlock(input, header)) throw EOFException("tar ended without its end blocks")
            if (header.all { it.toInt() == 0 }) return count
            val type = header[156].toInt().toChar()
            val size = paxSize ?: parseSize(header)
            val name = longName ?: paxPath ?: headerName(header)
            when (type) {
                'x' -> {
                    val pax = parsePax(readData(input, size))
                    paxPath = pax["path"]
                    paxSize = pax["size"]?.toLongOrNull()
                    continue
                }
                'L' -> {
                    longName = String(readData(input, size), Charsets.UTF_8).trimEnd('\u0000')
                    continue
                }
                '0', '\u0000', '7' -> {
                    val out = safeFile(root, name)
                    out.parentFile?.mkdirs()
                    out.outputStream().buffered(1 shl 16).use { o ->
                        var left = size
                        while (left > 0) {
                            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                            if (n < 0) throw EOFException("tar entry $name is cut short")
                            o.write(buffer, 0, n)
                            left -= n
                        }
                    }
                    skipPadding(input, size)
                    count++
                }
                else -> skipFully(input, padded(size)) // 'g' global pax, directories, links: not needed
            }
            paxPath = null
            paxSize = null
            longName = null
        }
    }

    internal fun safeFile(root: File, name: String): File {
        var clean = name
        while (clean.startsWith("./")) clean = clean.removePrefix("./")
        if (clean.isEmpty() || clean.startsWith("/") || clean.contains('\\') || clean.split('/').any { it == ".." }) {
            throw IOException("unsafe path in tar: $name")
        }
        val file = File(root, clean).canonicalFile
        if (!file.path.startsWith(root.path + File.separator)) throw IOException("unsafe path in tar: $name")
        return file
    }

    private fun headerName(h: ByteArray): String {
        val name = cString(h, 0, 100)
        val prefix = if (String(h, 257, 5, Charsets.US_ASCII) == "ustar") cString(h, 345, 155) else ""
        return if (prefix.isEmpty()) name else "$prefix/$name"
    }

    internal fun parseSize(h: ByteArray): Long {
        if (h[124].toInt() and 0x80 != 0) { // base-256 (GNU) for sizes that do not fit 11 octal digits
            var v = 0L
            for (i in 125 until 136) v = (v shl 8) or (h[i].toLong() and 0xff)
            return v
        }
        val s = cString(h, 124, 12).trim()
        return if (s.isEmpty()) 0L else s.toLong(8)
    }

    internal fun parsePax(data: ByteArray): Map<String, String> {
        val map = HashMap<String, String>()
        var pos = 0
        while (pos < data.size) {
            val space = (pos until data.size).firstOrNull { data[it] == ' '.code.toByte() } ?: break
            val len = String(data, pos, space - pos, Charsets.US_ASCII).toIntOrNull() ?: break
            if (len <= 0 || pos + len > data.size) break
            val record = String(data, space + 1, pos + len - space - 2, Charsets.UTF_8) // without the trailing \n
            val eq = record.indexOf('=')
            if (eq > 0) map[record.substring(0, eq)] = record.substring(eq + 1)
            pos += len
        }
        return map
    }

    private fun cString(b: ByteArray, off: Int, len: Int): String {
        var end = off
        while (end < off + len && b[end].toInt() != 0) end++
        return String(b, off, end - off, Charsets.UTF_8)
    }

    private fun padded(size: Long) = (size + BLOCK - 1) / BLOCK * BLOCK

    private fun readData(input: InputStream, size: Long): ByteArray {
        if (size < 0 || size > 1 shl 20) throw IOException("tar header data too large: $size")
        val data = ByteArray(size.toInt())
        var got = 0
        while (got < data.size) {
            val n = input.read(data, got, data.size - got)
            if (n < 0) throw EOFException("tar header data cut short")
            got += n
        }
        skipPadding(input, size)
        return data
    }

    private fun skipPadding(input: InputStream, size: Long) = skipFully(input, padded(size) - size)

    private fun skipFully(input: InputStream, count: Long) {
        var left = count
        while (left > 0) {
            val n = input.skip(left)
            if (n <= 0) {
                if (input.read() < 0) throw EOFException("tar cut short")
                left--
            } else {
                left -= n
            }
        }
    }

    private fun readBlock(input: InputStream, block: ByteArray): Boolean {
        var got = 0
        while (got < BLOCK) {
            val n = input.read(block, got, BLOCK - got)
            if (n < 0) return false
            got += n
        }
        return true
    }
}
