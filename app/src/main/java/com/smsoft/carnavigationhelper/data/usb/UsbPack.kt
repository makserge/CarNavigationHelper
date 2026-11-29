package com.smsoft.carnavigationhelper.data.usb

import com.smsoft.carnavigationhelper.data.maps.RegionFileKind
import com.smsoft.carnavigationhelper.data.maps.RegionNames
import com.smsoft.carnavigationhelper.data.maps.ResourceManifest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

// "Update from USB": the pack on the stick is the SAME folder layout as the Home Assistant regions folder
// (carnav-update/<regionId>/{manifest.json, files.json, map.pmtiles, routing.tar.gz, places.sqlite.gz, parts}, and
// .resources/chargers/), so the folders can be copied between the HA share and the stick directly. No Android here.
// files.json (layout 1) is the portable descriptor of the files. Neither it nor the folders are trusted: every kind,
// name, size and hash is checked. One bad file (or folder) is skipped and noted, the rest of the pack stays usable (a
// folder copied from HA can hold unrelated states).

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

// One stored file (a part, or the whole stored object) on the stick: name inside the item's folder, size, SHA-256
data class UsbPart(val file: String, val bytes: Long, val sha256: String)

// How an item is stored on the stick: encoding "gzip" (one gzip stream) or "identity" (the plain bytes), as one file or
// numbered parts (<stored name>.001 ...). bytes/sha256: of the whole stored stream (all parts joined)
data class UsbStorage(val encoding: String, val bytes: Long, val sha256: String, val parts: List<UsbPart>) {
    val gzip: Boolean get() = encoding == UsbLimits.GZIP
}

// One file of the pack. id: the region id (map, places), the region or routing group id (routing); for chargers the
// file name. file: the name it gets on the device. bytes and sha256 describe the INSTALLED (plain) file; storage how it is
// on the stick. folder: its folder inside the pack folder (the region folder, or ".resources/chargers")
data class UsbItem(
    val kind: UsbKind,
    val id: String,
    val version: String,
    val file: String,
    val bytes: Long,
    val sha256: String,
    val storage: UsbStorage,
    val folder: String = if (kind == UsbKind.CHARGERS) UsbLimits.CHARGERS_FOLDER else id,
) {
    // Identifies the item inside one pack (selection, results)
    val key: String get() = kind.key + ":" + id

    // Bytes of the item on the stick (all parts)
    val sourceBytes: Long get() = storage.bytes
}

// created: the newest files.json "created" of the pack. skipped: one short English line per file or folder that was
// left out (for the log)
data class UsbManifest(val created: String, val items: List<UsbItem>, val skipped: List<String> = emptyList())

enum class ManifestProblem {
    NOT_JSON, TOO_LARGE, FORMAT_VERSION, NO_ITEMS, TOO_MANY_ITEMS, BAD_ITEM, BAD_KIND, BAD_ID, BAD_VERSION, BAD_FILE,
    BAD_SIZE, BAD_HASH, DUPLICATE,
}

object UsbLimits {
    // files.json "layout" this app reads
    const val LAYOUT = 1L
    const val GZIP = "gzip"
    const val IDENTITY = "identity"

    // Parts of one stored object ("<stored name>.001" .. ".999")
    const val MAX_PARTS = 999

    // Installed size cap of a region file (its parts are each below the FAT32 limit, the device folder is not FAT32)
    const val MAX_UNPACKED_BYTES = 64L * 1024 * 1024 * 1024
    const val PACK_FOLDER = "carnav-update"
    const val RESOURCES_FOLDER = ".resources"
    const val CHARGERS_FOLDER = ".resources/chargers"
    const val DESCRIPTOR_NAME = "files.json"
    const val REGION_MANIFEST_NAME = "manifest.json"

    // A pre-layout pack has only this file: it is not read, the screen says the format is unknown
    const val OLD_MANIFEST_NAME = "MANIFEST.json"
    const val MAX_MANIFEST_BYTES = 256 * 1024
    const val MAX_DESCRIPTOR_BYTES = 1024 * 1024
    const val MAX_ITEMS = 256
    const val MAX_VERSION_LENGTH = 80
    const val MAX_FILE_NAME_LENGTH = 100

    // FAT32 can not hold a file of 4 GiB or more: a stored file (part) is at most this
    const val FAT32_MAX_BYTES = 4L * 1024 * 1024 * 1024 - 1

    // Installed size cap per kind
    fun maxBytes(kind: UsbKind): Long = if (kind == UsbKind.CHARGERS) ResourceManifest.MAX_BYTES else MAX_UNPACKED_BYTES

    // The fixed plain names inside a region folder (the keys of files.json) of each region kind
    fun plainName(kind: UsbKind): String? = when (kind) {
        UsbKind.MAP -> "map.pmtiles"
        UsbKind.ROUTING -> "routing.tar"
        UsbKind.PLACES -> "places.sqlite"
        UsbKind.CHARGERS -> null
    }

    // The stored name of a plain name: "<name>.gz" for gzip, the name itself for identity
    fun storedName(plain: String, encoding: String): String = if (encoding == GZIP) "$plain.gz" else plain

    // The name of part [index] (0-based) of a split stored object
    fun partName(stored: String, index: Int): String = stored + "." + "%03d".format(index + 1)
}

object UsbFolderReader {
    private val json = Json { ignoreUnknownKeys = true }
    private val sha = Regex("[0-9a-fA-F]{64}")
    private val plainName = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

    // A plain file name: no folder, no "..", no drive, nothing that is not a letter, digit, dot, dash or underscore
    fun isPlainFileName(name: String, maxLength: Int = UsbLimits.MAX_FILE_NAME_LENGTH): Boolean =
        name.length <= maxLength && plainName.matches(name) && !name.contains("..")

    // The installed name has to be the file name the catalogue gives the file of this kind and id, so the import leaves
    // exactly what a normal install leaves (and an id can never name a file of another region)
    fun isExpectedName(kind: UsbKind, id: String, file: String): Boolean {
        if (!isPlainFileName(file)) return false
        val regionKind = kind.regionKind ?: return ResourceManifest.validName(file)
        return RegionNames.isOwnFile(id, id, regionKind, file)
    }

    // The folder of an item: a region id or the chargers folder, nothing else
    fun isValidFolder(folder: String): Boolean = folder == UsbLimits.CHARGERS_FOLDER || RegionNames.isValidId(folder)

    // One file entry of files.json, checked
    class Entry(val plainName: String, val kind: UsbKind, val bytes: Long, val sha256: String, val storage: UsbStorage)

    sealed interface DescriptorResult {
        data class Ok(val created: String, val entries: List<Entry>, val problems: List<String>) : DescriptorResult
        data class Bad(val problem: ManifestProblem, val detail: String) : DescriptorResult
    }

    private fun text(o: JsonObject, name: String): String? = (o[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun number(o: JsonObject, name: String): Long? = (o[name] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

    // files.json: layout must be 1; an entry that is wrong is left out and noted, it does not reject the others
    fun parseDescriptor(text: String, chargers: Boolean): DescriptorResult {
        if (text.length > UsbLimits.MAX_DESCRIPTOR_BYTES) return DescriptorResult.Bad(ManifestProblem.TOO_LARGE, "files.json is too large")
        val root = try {
            json.parseToJsonElement(text) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return DescriptorResult.Bad(ManifestProblem.NOT_JSON, "files.json is not a JSON object")
        val layout = number(root, "layout")
        if (layout != UsbLimits.LAYOUT) {
            return DescriptorResult.Bad(ManifestProblem.FORMAT_VERSION, "files.json layout ${layout ?: "missing"}, only ${UsbLimits.LAYOUT} is known")
        }
        val created = text(root, "created").orEmpty().filter { it >= ' ' }.take(64)
        val files = root["files"] as? JsonObject ?: return DescriptorResult.Bad(ManifestProblem.NO_ITEMS, "files is missing")
        val entries = ArrayList<Entry>()
        val problems = ArrayList<String>()
        for ((name, element) in files) {
            when (val e = parseEntry(name, element, chargers)) {
                is EntryParse.Ok -> entries.add(e.entry)
                is EntryParse.Bad -> problems.add("$name: ${e.detail}")
            }
        }
        return DescriptorResult.Ok(created, entries, problems)
    }

    private sealed interface EntryParse {
        data class Ok(val entry: Entry) : EntryParse
        data class Bad(val detail: String) : EntryParse
    }

    private fun parseEntry(name: String, element: JsonElement, chargers: Boolean): EntryParse {
        fun fail(detail: String) = EntryParse.Bad(detail)
        val o = element as? JsonObject ?: return fail("entry is not an object")
        val kind = if (chargers) {
            if (!isPlainFileName(name) || !ResourceManifest.validName(name)) return fail("not a charger file name")
            UsbKind.CHARGERS
        } else {
            UsbKind.entries.firstOrNull { it.regionKind != null && UsbLimits.plainName(it) == name } ?: return fail("not a region file name")
        }
        if (text(o, "kind") != kind.key) return fail("kind does not fit the name")
        val bytes = number(o, "bytes")
        if (bytes == null || bytes <= 0 || bytes > UsbLimits.maxBytes(kind)) return fail("bytes is missing or out of range")
        val hash = text(o, "sha256") ?: return fail("no sha256")
        if (!sha.matches(hash)) return fail("sha256 is not 64 hex digits")
        val s = o["storage"] as? JsonObject ?: return fail("no storage")
        val encoding = text(s, "encoding")
        if (encoding != UsbLimits.GZIP && encoding != UsbLimits.IDENTITY) return fail("unknown encoding")
        val stored = UsbLimits.storedName(name, encoding)
        val array = s["parts"] as? JsonArray ?: return fail("storage has no parts")
        if (array.isEmpty() || array.size > UsbLimits.MAX_PARTS) return fail("no parts or too many")
        val parts = ArrayList<UsbPart>(array.size)
        var sum = 0L
        for ((i, e) in array.withIndex()) {
            val p = e as? JsonObject ?: return fail("part ${i + 1} is not an object")
            val file = text(p, "file") ?: return fail("part ${i + 1} has no file")
            val expected = if (array.size == 1) stored else UsbLimits.partName(stored, i)
            if (file != expected || !isPlainFileName(file, UsbLimits.MAX_FILE_NAME_LENGTH + 8)) return fail("part ${i + 1} is not named $expected")
            val pb = number(p, "bytes")
            if (pb == null || pb < 1 || pb > UsbLimits.FAT32_MAX_BYTES) return fail("part ${i + 1}: bytes is missing or out of range")
            val ph = text(p, "sha256") ?: return fail("part ${i + 1} has no sha256")
            if (!sha.matches(ph)) return fail("part ${i + 1}: sha256 is not 64 hex digits")
            sum += pb
            parts.add(UsbPart(file, pb, ph.lowercase()))
        }
        val total = number(s, "bytes")
        if (total == null || total <= 0 || total != sum) return fail("storage bytes is missing or not the sum of the parts")
        val storedHash = text(s, "sha256") ?: return fail("storage has no sha256")
        if (!sha.matches(storedHash)) return fail("storage sha256 is not 64 hex digits")
        if (encoding == UsbLimits.IDENTITY && (total != bytes || !storedHash.equals(hash, ignoreCase = true))) {
            return fail("identity storage differs from the plain file")
        }
        return EntryParse.Ok(Entry(name, kind, bytes, hash.lowercase(), UsbStorage(encoding, total, storedHash.lowercase(), parts)))
    }

    // What manifest.json of a region folder gives: the version and the routing group (invalid values are dropped)
    data class RegionInfo(val version: String, val group: String?)

    fun parseRegionManifest(text: String?): RegionInfo {
        val o = try {
            text?.let { json.parseToJsonElement(it) as? JsonObject }
        } catch (_: Exception) {
            null
        } ?: return RegionInfo("", null)
        val version = text(o, "version").orEmpty().trim().takeIf { isValidVersion(it) }.orEmpty()
        val group = text(o, "routingGroup")?.trim()?.takeIf { RegionNames.isValidId(it) }
        return RegionInfo(version, group)
    }

    fun isValidVersion(version: String): Boolean =
        version.length <= UsbLimits.MAX_VERSION_LENGTH && version.none { it < ' ' || it == '|' || it == ';' }

    // The installed name of the routing file: its own "<id>-tiles.tar", or a group's "<group>-<sha8>-tiles.tar"
    fun routingName(id: String, group: String?, plainSha: String): String =
        if (group == null) "$id-tiles.tar" else "$group-${plainSha.take(8).lowercase()}-tiles.tar"

    fun installedName(kind: UsbKind, id: String, group: String?, entry: Entry): String = when (kind) {
        UsbKind.MAP -> "$id.pmtiles"
        UsbKind.PLACES -> "$id-places.sqlite"
        UsbKind.ROUTING -> routingName(id, group, entry.sha256)
        UsbKind.CHARGERS -> entry.plainName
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

    private class Region(val id: String, val info: UsbFolderReader.RegionInfo, val created: String, val entries: List<UsbFolderReader.Entry>)

    private fun isRealDir(f: File): Boolean = Files.isDirectory(f.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun isRealFile(f: File): Boolean = Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun readText(f: File, max: Int): String? = try {
        f.inputStream().use { com.smsoft.carnavigationhelper.data.BoundedRead.textOrNull(it, max) }?.removePrefix("﻿")
    } catch (_: java.io.IOException) {
        null
    }

    private fun parse(file: File, chargers: Boolean): UsbFolderReader.DescriptorResult {
        val text = readText(file, UsbLimits.MAX_DESCRIPTOR_BYTES)
            ?: return UsbFolderReader.DescriptorResult.Bad(ManifestProblem.TOO_LARGE, "files.json is unreadable or too large")
        return UsbFolderReader.parseDescriptor(text, chargers)
    }

    // Reads the pack folder: every region folder with a valid files.json, and .resources/chargers. Folders and files with
    // another name (HA's want.json, .devices, temp files) are ignored; one bad folder or entry is noted and left out
    fun read(packDir: File): ReadResult {
        if (!packDir.isDirectory) return ReadResult.NoPack
        // A folder that is there but closed to the app (made by "adb push" on a new Android: it belongs to the shell)
        if (!packDir.canRead()) return ReadResult.Unreadable
        val names = (packDir.list() ?: return ReadResult.Unreadable).sorted()
        val skipped = ArrayList<String>()
        var firstBad: ReadResult.Bad? = null
        val regions = ArrayList<Region>()
        for (name in names) {
            if (!RegionNames.isValidId(name)) continue
            val dir = File(packDir, name)
            if (!isRealDir(dir)) continue
            val descriptor = File(dir, UsbLimits.DESCRIPTOR_NAME)
            if (!isRealFile(descriptor)) continue
            when (val parsed = parse(descriptor, chargers = false)) {
                is UsbFolderReader.DescriptorResult.Bad -> {
                    skipped.add("$name: ${parsed.detail}")
                    if (firstBad == null) firstBad = ReadResult.Bad(parsed.problem, "$name: ${parsed.detail}")
                }
                is UsbFolderReader.DescriptorResult.Ok -> {
                    parsed.problems.forEach { skipped.add("$name/$it") }
                    val manifestFile = File(dir, UsbLimits.REGION_MANIFEST_NAME)
                    val manifestText = if (isRealFile(manifestFile)) readText(manifestFile, UsbLimits.MAX_MANIFEST_BYTES) else null
                    regions.add(Region(name, UsbFolderReader.parseRegionManifest(manifestText), parsed.created, parsed.entries))
                }
            }
        }
        val items = ArrayList<UsbItem>()
        val keys = HashSet<String>()
        fun add(item: UsbItem) {
            if (keys.add(item.key)) items.add(item) else skipped.add("${item.folder}/${item.file}: repeats ${item.key}")
        }
        // The routing file of a group lives once, in the first region folder (by id) of the group that has one
        val providers = HashMap<String, String>()
        for (r in regions) {
            val group = r.info.group ?: continue
            if (r.entries.any { it.kind == UsbKind.ROUTING }) providers.putIfAbsent(group, r.id)
        }
        for (r in regions) {
            for (e in r.entries) {
                val version = r.info.version.ifEmpty { r.created.take(10) }
                val group = r.info.group
                val id: String
                val itemGroup: String?
                if (e.kind == UsbKind.ROUTING && group != null) {
                    if (providers[group] != r.id) {
                        skipped.add("${r.id}/${e.plainName}: the group $group has its routing file in ${providers[group]}")
                        continue
                    }
                    id = group
                    itemGroup = group
                } else {
                    id = r.id
                    itemGroup = null
                }
                val file = UsbFolderReader.installedName(e.kind, id, itemGroup, e)
                if (!UsbFolderReader.isExpectedName(e.kind, id, file)) {
                    skipped.add("${r.id}/${e.plainName}: bad installed name")
                    continue
                }
                add(UsbItem(e.kind, id, version, file, e.bytes, e.sha256, e.storage, r.id))
            }
        }
        var created = regions.maxOfOrNull { it.created }.orEmpty()
        val resources = File(packDir, UsbLimits.RESOURCES_FOLDER)
        val chargersDir = File(resources, "chargers")
        val chargersDescriptor = File(chargersDir, UsbLimits.DESCRIPTOR_NAME)
        if (isRealDir(resources) && isRealDir(chargersDir) && isRealFile(chargersDescriptor)) {
            when (val parsed = parse(chargersDescriptor, chargers = true)) {
                is UsbFolderReader.DescriptorResult.Bad -> {
                    skipped.add("chargers: ${parsed.detail}")
                    if (firstBad == null) firstBad = ReadResult.Bad(parsed.problem, "chargers: ${parsed.detail}")
                }
                is UsbFolderReader.DescriptorResult.Ok -> {
                    parsed.problems.forEach { skipped.add("chargers/$it") }
                    if (parsed.created > created) created = parsed.created
                    for (e in parsed.entries) {
                        add(UsbItem(UsbKind.CHARGERS, e.plainName, "", e.plainName, e.bytes, e.sha256, e.storage, UsbLimits.CHARGERS_FOLDER))
                    }
                }
            }
        }
        if (items.isEmpty()) {
            firstBad?.let { return it }
            // Only an old MANIFEST.json (formats 1 and 2 are not read): "a format this app does not know"
            if (isRealFile(File(packDir, UsbLimits.OLD_MANIFEST_NAME))) return ReadResult.Bad(ManifestProblem.FORMAT_VERSION, "old MANIFEST.json pack")
            return if (regions.isNotEmpty()) ReadResult.Bad(ManifestProblem.NO_ITEMS, "no usable file in the pack") else ReadResult.NoPack
        }
        if (items.size > UsbLimits.MAX_ITEMS) return ReadResult.Bad(ManifestProblem.TOO_MANY_ITEMS, "too many files")
        return ReadResult.Found(UsbManifest(created, items, skipped))
    }

    // The folder of an item inside the pack folder. Null when the folder is not a region id or the chargers folder
    fun itemDir(packDir: File, item: UsbItem): File? {
        if (!UsbFolderReader.isValidFolder(item.folder)) return null
        return if (item.folder == UsbLimits.CHARGERS_FOLDER) File(File(packDir, UsbLimits.RESOURCES_FOLDER), "chargers") else File(packDir, item.folder)
    }

    // The stored files (parts) of an item in order. Null when a name is not plain or a file is not directly inside the
    // item's folder (a link that leads out of it)
    fun sourceParts(packDir: File, item: UsbItem): List<File>? {
        val dir = itemDir(packDir, item) ?: return null
        return item.storage.parts.map { inside(dir, it.file) ?: return null }
    }

    // Size of the item on the stick: the stored size when every part has its recorded size, -1 when a part has another
    // size. Null when a part is not there
    fun sourceSize(packDir: File, item: UsbItem): Long? {
        val files = sourceParts(packDir, item) ?: return null
        if (files.any { !it.isFile }) return null
        for ((file, part) in files.zip(item.storage.parts)) {
            if (file.length() != part.bytes) return -1L
        }
        return item.storage.bytes
    }

    private fun inside(dir: File, name: String): File? {
        if (!UsbFolderReader.isPlainFileName(name, UsbLimits.MAX_FILE_NAME_LENGTH + 8)) return null
        val file = File(dir, name)
        return try {
            if (file.canonicalFile.parentFile == dir.canonicalFile) file else null
        } catch (_: java.io.IOException) {
            null
        }
    }
}
