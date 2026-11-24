package com.smsoft.carnavigationhelper.data.usb

import com.smsoft.carnavigationhelper.data.maps.RegionFileKind
import com.smsoft.carnavigationhelper.data.maps.RegionNames
import com.smsoft.carnavigationhelper.data.maps.ResourceManifest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File

// "Update from USB": the pack on the stick (folder carnav-update with MANIFEST.json and the files) and its strict
// validation. No Android here. A manifest is never trusted: every kind, id, file name and size is checked, and one bad
// entry rejects the whole manifest (a pack that is only partly valid is a damaged or hand-made pack).

// What an item is. The three region kinds are the files of the regions of the catalogue (maps / routing / places folder);
// CHARGERS is the charger database (chargers folder). The order is the order of the import (small files first)
enum class UsbKind(val key: String, val regionKind: RegionFileKind?) {
    CHARGERS("chargers", null),
    PLACES("places", RegionFileKind.PLACES),
    MAP("map", RegionFileKind.MAP),
    ROUTING("routing", RegionFileKind.ROUTING);

    companion object {
        fun fromKey(key: String): UsbKind? = entries.firstOrNull { it.key == key }
    }
}

// One numbered part of a compressed item on the stick ("<file>.gz.001", ...): size and SHA-256 of its bytes
data class UsbPart(val file: String, val bytes: Long, val sha256: String)

// The compressed form of an item on the stick: ONE gzip stream split into numbered parts (each below the FAT32 limit).
// bytes: the sum of the part sizes. encoding is always "gzip" (anything else is rejected by the parser)
data class UsbTransfer(val encoding: String, val bytes: Long, val parts: List<UsbPart>)

// One file of the pack. id: the region id (map, places), the region or routing group id (routing); for chargers the
// file name. file: plain file name inside the pack folder, and also the name it gets on the device. file, bytes and
// sha256 always describe the INSTALLED file; transfer (format 2): the item is on the stick as compressed parts instead
data class UsbItem(
    val kind: UsbKind,
    val id: String,
    val version: String,
    val file: String,
    val bytes: Long,
    val sha256: String,
    val transfer: UsbTransfer? = null,
) {
    // Identifies the item inside one pack (selection, results)
    val key: String get() = kind.key + ":" + id

    // Bytes of the item on the stick (all parts of a compressed item)
    val sourceBytes: Long get() = transfer?.bytes ?: bytes
}

data class UsbManifest(val formatVersion: Int, val created: String, val items: List<UsbItem>)

enum class ManifestProblem {
    NOT_JSON, TOO_LARGE, FORMAT_VERSION, NO_ITEMS, TOO_MANY_ITEMS, BAD_ITEM, BAD_KIND, BAD_ID, BAD_VERSION, BAD_FILE,
    BAD_SIZE, BAD_HASH, DUPLICATE,
}

sealed interface ManifestResult {
    data class Ok(val manifest: UsbManifest) : ManifestResult

    // detail: a short English text for the log (the screen shows its own text for the problem)
    data class Bad(val problem: ManifestProblem, val detail: String) : ManifestResult
}

object UsbLimits {
    // The newest manifest format this app reads: 2 = items may be compressed and split (transfer); 1 = plain items only
    const val FORMAT_VERSION = 2
    const val FORMAT_VERSION_PLAIN = 1
    const val GZIP = "gzip"

    // Parts of one compressed item ("<file>.gz.001" .. ".999")
    const val MAX_PARTS = 999

    // Installed size cap of a compressed region file (its parts are each below the FAT32 limit, the device folder is not
    // FAT32)
    const val MAX_UNPACKED_BYTES = 64L * 1024 * 1024 * 1024
    const val MANIFEST_NAME = "MANIFEST.json"
    const val PACK_FOLDER = "carnav-update"
    const val MAX_MANIFEST_BYTES = 256 * 1024
    const val MAX_ITEMS = 64
    const val MAX_VERSION_LENGTH = 80
    const val MAX_FILE_NAME_LENGTH = 100

    // FAT32 can not hold a file of 4 GiB or more
    const val FAT32_MAX_BYTES = 4L * 1024 * 1024 * 1024 - 1

    // Size cap per kind: the region files may be as big as FAT32 allows (the shared Germany routing file is 2.45 GB),
    // a charger database is small
    fun maxBytes(kind: UsbKind): Long = if (kind == UsbKind.CHARGERS) ResourceManifest.MAX_BYTES else FAT32_MAX_BYTES

    // Installed size cap of an item that is on the stick compressed
    fun maxUnpackedBytes(kind: UsbKind): Long = if (kind == UsbKind.CHARGERS) ResourceManifest.MAX_BYTES else MAX_UNPACKED_BYTES

    // The name of part [index] (0-based) of a compressed item: "<file>.gz.001", "<file>.gz.002", ...
    fun partName(file: String, index: Int): String = file + ".gz." + "%03d".format(index + 1)
}

object UsbManifestParser {
    private val json = Json { ignoreUnknownKeys = true }
    private val sha = Regex("[0-9a-fA-F]{64}")
    private val plainName = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

    // A plain file name: no folder, no "..", no drive, nothing that is not a letter, digit, dot, dash or underscore
    fun isPlainFileName(name: String, maxLength: Int = UsbLimits.MAX_FILE_NAME_LENGTH): Boolean =
        name.length <= maxLength && plainName.matches(name) && !name.contains("..")

    // The name has to be the file name the catalogue gives the file of this kind and id, so the import leaves exactly
    // what a normal install leaves (and an id can never name a file of another region)
    fun isExpectedName(kind: UsbKind, id: String, file: String): Boolean {
        if (!isPlainFileName(file)) return false
        val regionKind = kind.regionKind ?: return ResourceManifest.validName(file)
        return RegionNames.isOwnFile(id, id, regionKind, file)
    }

    private fun bad(problem: ManifestProblem, detail: String) = ManifestResult.Bad(problem, detail)

    private fun text(o: JsonObject, name: String): String? = (o[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    fun parse(text: String): ManifestResult {
        if (text.length > UsbLimits.MAX_MANIFEST_BYTES) return bad(ManifestProblem.TOO_LARGE, "manifest is too large")
        val root = try {
            json.parseToJsonElement(text) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return bad(ManifestProblem.NOT_JSON, "not a JSON object")
        val format = (root["formatVersion"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
        if (format != UsbLimits.FORMAT_VERSION_PLAIN.toLong() && format != UsbLimits.FORMAT_VERSION.toLong()) {
            return bad(
                ManifestProblem.FORMAT_VERSION,
                "formatVersion ${format ?: "missing"}, only ${UsbLimits.FORMAT_VERSION_PLAIN}..${UsbLimits.FORMAT_VERSION} are known",
            )
        }
        val created = text(root, "created").orEmpty().filter { it >= ' ' }.take(64)
        val array = root["items"] as? JsonArray ?: return bad(ManifestProblem.NO_ITEMS, "items is missing")
        if (array.isEmpty()) return bad(ManifestProblem.NO_ITEMS, "items is empty")
        if (array.size > UsbLimits.MAX_ITEMS) return bad(ManifestProblem.TOO_MANY_ITEMS, "too many items")
        val items = ArrayList<UsbItem>()
        val keys = HashSet<String>()
        val files = HashSet<String>()
        for ((index, element) in array.withIndex()) {
            val o = element as? JsonObject ?: return bad(ManifestProblem.BAD_ITEM, "item $index is not an object")
            val kindKey = text(o, "kind") ?: return bad(ManifestProblem.BAD_KIND, "item $index has no kind")
            val kind = UsbKind.fromKey(kindKey) ?: return bad(ManifestProblem.BAD_KIND, "item $index: unknown kind")
            val file = text(o, "file") ?: return bad(ManifestProblem.BAD_FILE, "item $index has no file")
            if (!isPlainFileName(file)) return bad(ManifestProblem.BAD_FILE, "item $index: file is not a plain file name")
            val rawId = text(o, "regionId") ?: text(o, "group") ?: text(o, "id")
            val id = if (kind == UsbKind.CHARGERS) file else rawId.orEmpty()
            if (kind != UsbKind.CHARGERS && !RegionNames.isValidId(id)) return bad(ManifestProblem.BAD_ID, "item $index: bad region id")
            if (!isExpectedName(kind, id, file)) return bad(ManifestProblem.BAD_FILE, "item $index: file name does not fit the kind and id")
            val version = text(o, "version").orEmpty().trim()
            if (version.length > UsbLimits.MAX_VERSION_LENGTH || version.any { it < ' ' || it == '|' || it == ';' }) {
                return bad(ManifestProblem.BAD_VERSION, "item $index: bad version")
            }
            if (kind != UsbKind.CHARGERS && version.isEmpty()) return bad(ManifestProblem.BAD_VERSION, "item $index: version is missing")
            // Format 1 is plain only: a "transfer" key there is ignored (as an older app does)
            val transferElement = if (format == UsbLimits.FORMAT_VERSION.toLong()) o["transfer"]?.takeIf { it !is JsonNull } else null
            val bytes = (o["bytes"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
            val maxBytes = if (transferElement != null) UsbLimits.maxUnpackedBytes(kind) else UsbLimits.maxBytes(kind)
            if (bytes == null || bytes <= 0 || bytes > maxBytes) {
                return bad(ManifestProblem.BAD_SIZE, "item $index: bytes is missing or out of range")
            }
            val hash = text(o, "sha256") ?: return bad(ManifestProblem.BAD_HASH, "item $index has no sha256")
            if (!sha.matches(hash)) return bad(ManifestProblem.BAD_HASH, "item $index: sha256 is not 64 hex digits")
            val transfer = if (transferElement != null) {
                when (val t = parseTransfer(transferElement, file, index)) {
                    is TransferParse.Ok -> t.transfer
                    is TransferParse.Bad -> return t.bad
                }
            } else {
                null
            }
            val item = UsbItem(kind, id, version, file, bytes, hash.lowercase(), transfer)
            if (!keys.add(item.key) || !files.add(file.lowercase())) return bad(ManifestProblem.DUPLICATE, "item $index repeats an entry or a file")
            for (part in transfer?.parts.orEmpty()) {
                if (!files.add(part.file.lowercase())) return bad(ManifestProblem.DUPLICATE, "item $index: a part repeats a file")
            }
            items.add(item)
        }
        return ManifestResult.Ok(UsbManifest(format?.toInt() ?: UsbLimits.FORMAT_VERSION_PLAIN, created, items))
    }

    private sealed interface TransferParse {
        data class Ok(val transfer: UsbTransfer) : TransferParse
        data class Bad(val bad: ManifestResult.Bad) : TransferParse
    }

    // The "transfer" block of an item (format 2): gzip, parts "<file>.gz.001".. in order without gaps, each 1 byte ..
    // FAT32 limit with its SHA-256, and bytes = the sum of the parts
    private fun parseTransfer(element: JsonElement, file: String, index: Int): TransferParse {
        fun fail(problem: ManifestProblem, detail: String) = TransferParse.Bad(bad(problem, "item $index: $detail"))
        val o = element as? JsonObject ?: return fail(ManifestProblem.BAD_ITEM, "transfer is not an object")
        val encoding = text(o, "encoding")
        if (encoding != UsbLimits.GZIP) return fail(ManifestProblem.FORMAT_VERSION, "unknown transfer encoding")
        val array = o["parts"] as? JsonArray ?: return fail(ManifestProblem.BAD_FILE, "transfer has no parts")
        if (array.isEmpty() || array.size > UsbLimits.MAX_PARTS) return fail(ManifestProblem.BAD_FILE, "transfer has no parts or too many")
        val parts = ArrayList<UsbPart>(array.size)
        var sum = 0L
        for ((i, element2) in array.withIndex()) {
            val p = element2 as? JsonObject ?: return fail(ManifestProblem.BAD_FILE, "part ${i + 1} is not an object")
            val name = text(p, "file") ?: return fail(ManifestProblem.BAD_FILE, "part ${i + 1} has no file")
            if (name != UsbLimits.partName(file, i) || !isPlainFileName(name, UsbLimits.MAX_FILE_NAME_LENGTH + 8)) {
                return fail(ManifestProblem.BAD_FILE, "part ${i + 1} is not named ${UsbLimits.partName(file, i)}")
            }
            val bytes = (p["bytes"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
            if (bytes == null || bytes < 1 || bytes > UsbLimits.FAT32_MAX_BYTES) {
                return fail(ManifestProblem.BAD_SIZE, "part ${i + 1}: bytes is missing or out of range")
            }
            val hash = text(p, "sha256") ?: return fail(ManifestProblem.BAD_HASH, "part ${i + 1} has no sha256")
            if (!sha.matches(hash)) return fail(ManifestProblem.BAD_HASH, "part ${i + 1}: sha256 is not 64 hex digits")
            sum += bytes
            parts.add(UsbPart(name, bytes, hash.lowercase()))
        }
        val total = (o["bytes"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
        if (total == null || total <= 0 || total > UsbLimits.MAX_UNPACKED_BYTES || total != sum) {
            return fail(ManifestProblem.BAD_SIZE, "transfer bytes is missing, out of range or not the sum of the parts")
        }
        return TransferParse.Ok(UsbTransfer(UsbLimits.GZIP, total, parts))
    }
}

// Versions are catalogue strings (dates, numbers, "v12"). Compared chunk by chunk: digits as numbers, the rest as text
object VersionOrder {
    private val chunk = Regex("\\d+|\\D+")

    fun compare(a: String, b: String): Int {
        val x = chunk.findAll(a.trim()).map { it.value }.toList()
        val y = chunk.findAll(b.trim()).map { it.value }.toList()
        for (i in 0 until minOf(x.size, y.size)) {
            val p = x[i]
            val q = y[i]
            val c = if (p[0].isDigit() && q[0].isDigit()) {
                val pa = p.trimStart('0')
                val qa = q.trimStart('0')
                if (pa.length != qa.length) pa.length.compareTo(qa.length) else pa.compareTo(qa)
            } else {
                p.compareTo(q)
            }
            if (c != 0) return c.coerceIn(-1, 1)
        }
        return x.size.compareTo(y.size).coerceIn(-1, 1)
    }
}

// The pack folder on a volume and what is in it
object UsbPackFiles {
    fun packDir(filesDir: File) = File(filesDir, UsbLimits.PACK_FOLDER)

    sealed interface ReadResult {
        data object NoPack : ReadResult
        data class Found(val manifest: UsbManifest) : ReadResult
        data class Bad(val problem: ManifestProblem, val detail: String) : ReadResult
        data object Unreadable : ReadResult
    }

    // Reads and checks MANIFEST.json of a pack folder
    fun read(packDir: File): ReadResult {
        val manifest = File(packDir, UsbLimits.MANIFEST_NAME)
        if (!packDir.isDirectory) return ReadResult.NoPack
        // A folder that is there but closed to the app (made by "adb push" on a new Android: it belongs to the shell)
        if (!packDir.canRead()) return ReadResult.Unreadable
        if (!manifest.isFile) return ReadResult.NoPack
        val text = try {
            manifest.inputStream().use { input ->
                com.smsoft.carnavigationhelper.data.BoundedRead.textOrNull(input, UsbLimits.MAX_MANIFEST_BYTES)
                    ?: return ReadResult.Bad(ManifestProblem.TOO_LARGE, "manifest is too large")
            }.removePrefix("﻿")
        } catch (_: java.io.IOException) {
            return ReadResult.Unreadable
        }
        return when (val r = UsbManifestParser.parse(text)) {
            is ManifestResult.Ok -> ReadResult.Found(r.manifest)
            is ManifestResult.Bad -> ReadResult.Bad(r.problem, r.detail)
        }
    }

    // The file of an item inside the pack folder. Null when the name is not plain or the file is not directly inside
    // the folder (a link that leads out of it)
    fun sourceFile(packDir: File, item: UsbItem): File? = inside(packDir, item.file, UsbLimits.MAX_FILE_NAME_LENGTH)

    // The part files of a compressed item inside the pack folder, in order. Null when a name is not plain or a part is not
    // directly inside the folder; empty for a plain item
    fun sourceParts(packDir: File, item: UsbItem): List<File>? {
        val transfer = item.transfer ?: return emptyList()
        return transfer.parts.map { inside(packDir, it.file, UsbLimits.MAX_FILE_NAME_LENGTH + 8) ?: return null }
    }

    // Size of the item on the stick: plain, the file's length; compressed, the sum of the parts when every part has its
    // manifest size, -1 when a part has another size. Null when the file or a part is not there
    fun sourceSize(packDir: File, item: UsbItem): Long? {
        val transfer = item.transfer ?: return sourceFile(packDir, item)?.takeIf { it.isFile }?.length()
        val files = sourceParts(packDir, item) ?: return null
        if (files.any { !it.isFile }) return null
        for ((file, part) in files.zip(transfer.parts)) {
            if (file.length() != part.bytes) return -1L
        }
        return transfer.bytes
    }

    private fun inside(packDir: File, name: String, maxLength: Int): File? {
        if (!UsbManifestParser.isPlainFileName(name, maxLength)) return null
        val file = File(packDir, name)
        return try {
            if (file.canonicalFile.parentFile == packDir.canonicalFile) file else null
        } catch (_: java.io.IOException) {
            null
        }
    }
}
