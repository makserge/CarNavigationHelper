package com.smsoft.carnavigationhelper.vehicle.ota

import java.io.File
import java.io.InputStream

// Where a package was found
enum class OtaSource { APP_FILES, INTERNAL, STICK }

data class OtaFolder(val dir: File, val source: OtaSource)

// One file of a firmware folder as the list shows it: the header when the file looks like a package, else why it is refused
data class OtaPackageEntry(
    val file: File,
    val source: OtaSource,
    val size: Long,
    val header: OtaHeader?,
    val problem: OtaPackageProblem?,
) {
    val usable: Boolean get() = header != null && problem == null
    val name: String get() = file.name

    // Newer than what the adapter runs, and above its anti-rollback floor
    fun isNewerThan(info: OtaInfo): Boolean = header != null && header.fwVersion > info.minAcceptable
}

// Pure file handling of the package folders (unit-tested with temporary folders)
object OtaPackageScanner {
    // A package is at most 128 + 1 MiB + 64 bytes; bigger files are not read
    const val MAX_FILE = OtaFormat.HEADER_SIZE + OtaFormat.MAX_IMAGE + OtaFormat.SIGNATURE_SIZE

    fun scan(folders: List<OtaFolder>): List<OtaPackageEntry> {
        val out = ArrayList<OtaPackageEntry>()
        val seen = HashSet<String>()
        for (folder in folders) {
            val files = try {
                folder.dir.listFiles()
            } catch (_: SecurityException) {
                null
            } ?: continue
            for (f in files.sortedBy { it.name }) {
                if (!f.isFile || !f.name.endsWith("." + OtaFormat.EXTENSION, ignoreCase = true)) continue
                if (!seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) continue
                out += entry(f, folder.source)
            }
        }
        return out.sortedWith(compareByDescending<OtaPackageEntry> { it.usable }.thenByDescending { it.header?.fwVersion ?: 0L }.thenBy { it.name })
    }

    private fun entry(f: File, source: OtaSource): OtaPackageEntry {
        val size = f.length()
        if (size > MAX_FILE) return OtaPackageEntry(f, source, size, null, OtaPackageProblem.SIZE_MISMATCH)
        val start = try {
            f.inputStream().use { readUpTo(it, OtaFormat.HEADER_SIZE) }
        } catch (_: Exception) {
            return OtaPackageEntry(f, source, size, null, OtaPackageProblem.UNREADABLE)
        } catch (_: LinkageError) {
            return OtaPackageEntry(f, source, size, null, OtaPackageProblem.UNREADABLE)
        }
        val peek = OtaPackageParser.peek(start, size)
        return OtaPackageEntry(f, source, size, peek.header, peek.problem)
    }

    // Up to [n] bytes from the start of [input] (fewer at the end of the file). InputStream.readNBytes(int) is API 33,
    // the app runs from API 26
    internal fun readUpTo(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var got = 0
        while (got < n) {
            val r = input.read(buf, got, n - got)
            if (r < 0) break
            got += r
        }
        return if (got == n) buf else buf.copyOf(got)
    }

    // The whole file with every check of the app (including the SHA-256 of the image)
    fun load(f: File): OtaParse {
        if (f.length() > MAX_FILE) return OtaParse.Bad(OtaPackageProblem.SIZE_MISMATCH)
        val bytes = try {
            f.readBytes()
        } catch (_: Exception) {
            return OtaParse.Bad(OtaPackageProblem.UNREADABLE)
        }
        return OtaPackageParser.parse(bytes)
    }
}
