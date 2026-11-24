package com.smsoft.carnavigationhelper.data.maps

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI
import java.net.URISyntaxException

// One downloadable file of a region (the single-file unit of RegionDownloader). The download address is the map
// server address, "/" and urlPath
@Serializable
data class MapRegion(
    val id: String,
    val name: String,
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String,
    val urlPath: String,
    // The compressed copy to download instead (null: the plain file). The default keeps older stored values readable
    val transfer: RegionTransfer? = null,
)

// What a region file is. Every kind has its own folder in the app's external files dir and its own file extension
enum class RegionFileKind(val key: String, val dirName: String, val extension: String) {
    MAP("map", "maps", ".pmtiles"),
    ROUTING("routing", "routing", ".tar"),
    PLACES("places", "places", ".sqlite");

    companion object {
        fun fromKey(key: String): RegionFileKind? = entries.firstOrNull { it.key == key }
    }
}

// One file of a region pack: kind, name on disk, address relative to the map server, size and SHA-256 (of the installed
// file), and the optional compressed copy that is downloaded instead (RegionTransfer)
data class RegionFile(
    val kind: RegionFileKind,
    val name: String,
    val urlPath: String,
    val bytes: Long,
    val sha256: String,
    val transfer: RegionTransfer? = null,
)

// A region: up to one file per kind (map, routing tiles, places database), in that order
data class RegionPack(
    val id: String,
    val name: String,
    val files: List<RegionFile>,
    // Catalogue of the Home Assistant add-on only (empty / null in the built-in catalogue)
    val version: String = "",
    val updatedAt: String = "",
    val routingGroup: String? = null,
    val source: RegionSource = RegionSource.BUILT_IN,
    // Home Assistant owner wishes: install it on this app / remove it from this app (absent in the catalogue = false)
    val install: Boolean = false,
    val remove: Boolean = false,
    // Home Assistant: identifies the current install / removal request (a new request has a new value). Empty when the
    // add-on does not send it (older add-on) or there is no request
    val installRevision: String = "",
    val removeRevision: String = "",
    // Home Assistant: 1-based place among the wanted regions in the order the owner asked (0 = not wanted / not sent)
    val installOrder: Int = 0,
    // Home Assistant: the owner cancelled the install (install is false then): a running download stops, finished files
    // stay (only remove deletes them), a later install request has a later installRevision
    val cancel: Boolean = false,
    val cancelRevision: String = "",
) {
    val totalBytes: Long get() = files.sumOf { it.bytes }

    fun file(kind: RegionFileKind): RegionFile? = files.firstOrNull { it.kind == kind }

    // The single-file download unit for one file of this pack
    fun unit(file: RegionFile) = MapRegion(id, name, file.name, file.bytes, file.sha256, file.urlPath, file.transfer)
}

@Serializable
private data class FileDto(
    val kind: String = "",
    val name: String = "",
    val url: String = "",
    val bytes: Long = 0,
    // Home Assistant catalogue: size under its contract name
    val sizeBytes: Long = 0,
    val sha256: String = "",
    // Home Assistant catalogue: "hashing" while the add-on still computes the SHA-256 (the file is not offered)
    val state: String? = null,
    // Optional compressed copy, read as raw JSON (RegionTransfer.parse): a malformed block is ignored, never an error
    val transfer: JsonElement? = null,
)

// Format v1 (flat: fileName, sizeBytes, sha256, urlPath) and v2 (files[]) in one shape
@Serializable
private data class RegionDto(
    val id: String = "",
    val name: String = "",
    val fileName: String = "",
    val sizeBytes: Long = 0,
    val sha256: String = "",
    val urlPath: String = "",
    val files: List<FileDto>? = null,
    val version: JsonElement? = null,
    val updatedAt: JsonElement? = null,
    val routingGroup: String? = null,
    // Home Assistant catalogue: owner wishes, read leniently (true / "true" / 1), anything else is false
    val install: JsonElement? = null,
    val remove: JsonElement? = null,
    // Home Assistant catalogue: revision of the request (string, read tolerantly; missing = the old behaviour)
    val installRevision: JsonElement? = null,
    val removeRevision: JsonElement? = null,
    val installOrder: JsonElement? = null,
    val cancel: JsonElement? = null,
    val cancelRevision: JsonElement? = null,
)

@Serializable
private data class CatalogueFile(val regions: List<RegionDto> = emptyList())

object RegionCatalogue {
    const val ASSET_NAME = "regions.json"

    private val json = Json { ignoreUnknownKeys = true }
    private val fileNameRegex = Regex("[A-Za-z0-9][A-Za-z0-9._-]*[.]pmtiles")
    private val baseNameRegex = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
    private val sha256Regex = Regex("[0-9a-fA-F]{64}")

    // Reads {"regions": [...]} in format v1 (one map file per entry) or v2 (files[] with kind map|routing|places).
    // Entries that could not be used safely (unknown kind, file name with a path or a wrong extension, no size, bad
    // hash, no files, two files of one kind, repeated id) are skipped as a whole. Throws IllegalArgumentException
    // (SerializationException) when the text is not a catalogue
    fun parsePacks(text: String): List<RegionPack> {
        val file = json.decodeFromString(CatalogueFile.serializer(), text)
        val seen = HashSet<String>()
        return file.regions.mapNotNull { toPack(it, RegionSource.BUILT_IN) }.filter { seen.add(it.id) }
    }

    // The Home Assistant catalogue (same shape, file size as sizeBytes, relative url, per-file state). A file whose
    // state is "hashing" has no usable hash yet and is not offered; a region without a map file is not listed
    fun parseHaPacks(text: String): List<RegionPack> {
        val file = json.decodeFromString(CatalogueFile.serializer(), text)
        val seen = HashSet<String>()
        return file.regions.mapNotNull { dto ->
            toPack(dto.copy(files = dto.files?.filter { !it.state.equals(STATE_HASHING, ignoreCase = true) }), RegionSource.HOME_ASSISTANT)
        }.filter { it.file(RegionFileKind.MAP) != null }.filter { seen.add(it.id) }
    }

    const val STATE_HASHING = "hashing"

    // The map files only (v1 view of the catalogue)
    fun parse(text: String): List<MapRegion> =
        parsePacks(text).mapNotNull { pack -> pack.file(RegionFileKind.MAP)?.let { pack.unit(it) } }

    private fun flag(element: JsonElement?): Boolean =
        element is JsonPrimitive && element !is JsonNull &&
            (element.content.equals("true", ignoreCase = true) || element.content == "1")

    private fun text(element: JsonElement?): String =
        if (element is JsonPrimitive && element !is JsonNull) element.content else ""

    // A file name for an entry that has none: "<id>.pmtiles", "<id>-routing.tar", "<id>-places.sqlite"
    private fun defaultName(id: String, kind: RegionFileKind) =
        if (kind == RegionFileKind.MAP) id + kind.extension else id + "-" + kind.key + kind.extension

    private fun toPack(dto: RegionDto, source: RegionSource): RegionPack? {
        if (dto.id.isBlank() || dto.name.isBlank()) return null
        val files = if (dto.files != null) {
            dto.files.map { f ->
                val kind = RegionFileKind.fromKey(f.kind) ?: return null
                val name = if (f.name.isEmpty() && source == RegionSource.HOME_ASSISTANT) defaultName(dto.id, kind) else f.name
                RegionFile(kind, name, f.url, if (f.bytes > 0) f.bytes else f.sizeBytes, f.sha256, RegionTransfer.parse(f.transfer))
            }
        } else {
            listOf(RegionFile(RegionFileKind.MAP, dto.fileName, dto.urlPath, dto.sizeBytes, dto.sha256))
        }
        if (files.isEmpty() || files.map { it.kind }.toSet().size != files.size) return null
        if (!files.all { isUsable(it) }) return null
        val group = dto.routingGroup?.takeIf { it.isNotBlank() }
        // The add-on's regions may only name files of their own id or routing group (never another region's files)
        if (source == RegionSource.HOME_ASSISTANT && !files.all { RegionNames.isOwnFile(dto.id, group, it.kind, it.name) }) return null
        return RegionPack(
            dto.id, dto.name, files.sortedBy { it.kind.ordinal },
            version = text(dto.version), updatedAt = text(dto.updatedAt),
            routingGroup = group, source = source,
            install = source == RegionSource.HOME_ASSISTANT && flag(dto.install),
            remove = source == RegionSource.HOME_ASSISTANT && flag(dto.remove),
            installRevision = if (source == RegionSource.HOME_ASSISTANT) text(dto.installRevision).trim().take(80) else "",
            removeRevision = if (source == RegionSource.HOME_ASSISTANT) text(dto.removeRevision).trim().take(80) else "",
            installOrder = if (source == RegionSource.HOME_ASSISTANT) text(dto.installOrder).trim().toIntOrNull()?.coerceIn(0, 100_000) ?: 0 else 0,
            cancel = source == RegionSource.HOME_ASSISTANT && flag(dto.cancel),
            cancelRevision = if (source == RegionSource.HOME_ASSISTANT) text(dto.cancelRevision).trim().take(80) else "",
        )
    }

    fun isUsable(file: RegionFile): Boolean =
        isSafeName(file.name, file.kind) &&
            file.bytes > 0 &&
            sha256Regex.matches(file.sha256) &&
            isSafeUrlPath(file.urlPath)

    fun isSafeName(name: String, kind: RegionFileKind): Boolean =
        name.length > kind.extension.length &&
            name.endsWith(kind.extension) &&
            baseNameRegex.matches(name) &&
            !name.contains("..")

    fun isSafeUrlPath(urlPath: String): Boolean =
        urlPath.isNotBlank() &&
            urlPath.none { it.isWhitespace() || it == '\\' } &&
            !urlPath.contains("..") &&
            !urlPath.contains("://")

    fun isUsable(region: MapRegion): Boolean =
        region.id.isNotBlank() &&
            region.name.isNotBlank() &&
            fileNameRegex.matches(region.fileName) &&
            !region.fileName.contains("..") &&
            region.sizeBytes > 0 &&
            sha256Regex.matches(region.sha256) &&
            isSafeUrlPath(region.urlPath)

    fun downloadUrl(serverUrl: String, urlPath: String): String =
        serverUrl.trim().trimEnd('/') + "/" + urlPath.trimStart('/')
}

// The map server address typed by the user
object MapServerUrl {
    // "" for an empty text (no server), the address without trailing slashes, or null when it is not an http:// or
    // https:// address with a host
    fun normalize(input: String): String? {
        val text = input.trim()
        if (text.isEmpty()) return ""
        val lower = text.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
        val uri = try {
            URI(text)
        } catch (_: URISyntaxException) {
            return null
        }
        if (uri.host.isNullOrEmpty()) return null
        val schemeEnd = text.indexOf("://")
        return (lower.substring(0, schemeEnd) + text.substring(schemeEnd)).trimEnd('/')
    }
}
