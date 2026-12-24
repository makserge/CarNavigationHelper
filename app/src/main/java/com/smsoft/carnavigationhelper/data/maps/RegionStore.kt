package com.smsoft.carnavigationhelper.data.maps

import android.content.Context
import com.smsoft.carnavigationhelper.nav.RoutingTileDir
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File

// Where the offline map files (one PMTiles file per region) are kept, and what is installed.
// The map layer reads installedFiles() and reloads when version changes
// Folder of each file kind
typealias KindDirs = (RegionFileKind) -> File

// The routing file of a pack on the disk: under its catalogue name, only an older file of the same routing group
// (another hash in the name), or neither
enum class RoutingDisk { NONE, EXACT, OLDER }

object RegionStore {
    const val EXTENSION = ".pmtiles"
    const val PART_EXTENSION = ".part"
    // What a partial file was started from (SHA-256, size, validators), see PartMeta
    const val META_SUFFIX = ".part.meta"
    // Older builds kept only the ETag
    private const val LEGACY_ETAG_SUFFIX = ".part.etag"

    fun partFile(dir: File, fileName: String) = File(dir, fileName + PART_EXTENSION)

    fun metaFile(dir: File, fileName: String) = File(dir, fileName + META_SUFFIX)

    // Bytes of a partial download that are really there. A part that was preallocated for parallel ranges is as long as the
    // whole file, so its meta file's written ranges say; without ranges (older builds, a single stream) it is the length
    fun partBytes(dir: File, fileName: String, size: Long): Long {
        val part = partFile(dir, fileName)
        if (!part.isFile) return 0L
        val length = part.length()
        if (length > size) return 0L
        val meta = com.smsoft.carnavigationhelper.data.transfer.PartFiles.loadMeta(metaFile(dir, fileName))
        // As long as the file but without a meta file: a preallocated part nothing was recorded for (RegionDownloader starts
        // it again)
        if (meta == null && length == size) return 0L
        val ranges = meta?.ranges
        return if (ranges != null) minOf(length, ranges.total()) else length
    }

    // Removes the partial download of a file together with its meta file, and the temporary files of a compressed
    // transfer of it (<name>.gz.part + meta, <name>.unpack)
    fun deletePart(dir: File, fileName: String) {
        deletePartFiles(dir, fileName)
        deletePartFiles(dir, TransferNames.gzName(fileName))
        TransferNames.unpackFile(dir, fileName).delete()
    }

    // Removes only the partial download of exactly this name (plain, or the ".gz" transfer unit) and its meta files
    fun deletePartFiles(dir: File, fileName: String) {
        partFile(dir, fileName).delete()
        metaFile(dir, fileName).delete()
        File(dir, fileName + META_SUFFIX + ".tmp").delete()
        File(dir, fileName + LEGACY_ETAG_SUFFIX).delete()
    }

    // A grouped routing file is named "<group>-<sha8>-tiles.tar". After a new one is installed, an older file of the
    // same group (another hash) is garbage: it is deleted with its tile folder and partial files, so the router
    // never sees two Germanys. Files of other groups and of other names are left alone.
    // A new file that must be unpacked first (RoutingTileDir) can not be routed with yet: an old one that can stays until
    // the router has switched to the new one (ValhallaRoutingEngine), so a failed unpack or a power cut leaves tiles to use
    private val GROUPED_ROUTING = Regex("^(.+)-[0-9a-f]{8}-tiles\\.tar$")

    fun deleteSupersededRouting(dir: File, keepName: String, sizeOf: (File) -> Long = { it.length() }): Int {
        val group = GROUPED_ROUTING.matchEntire(keepName)?.groupValues?.get(1) ?: return 0
        val keep = File(dir, keepName)
        RoutingTileDir.clearSuperseded(keep)
        val keepReady = sizeOf(keep) < RoutingTileDir.LIMIT_BYTES || RoutingTileDir.readyDir(keep) != null
        val retained = if (keepReady) emptySet() else retainOldRouting(dir, group, keep, sizeOf)
        var removed = 0
        dir.listFiles()?.forEach { f ->
            val base = f.name.removeSuffix(".d").removeSuffix(".d.tmp")
            val m = GROUPED_ROUTING.matchEntire(base)
            if (m == null || m.groupValues[1] != group || base == keepName || base in retained) return@forEach
            if (f.isDirectory) f.deleteRecursively() else if (f.name == base) { deletePart(dir, f.name); RoutingTileDir.clearSuperseded(f); if (f.delete()) removed++ } else f.delete()
        }
        if (removed > 0) notifyChanged()
        return removed
    }

    private val HASHED_ROUTING = Regex("^.+-([0-9a-f]{8,64})-tiles\\.tar$")

    // The name of the file says which content it has ("<group>-<sha>-tiles.tar" with the start of the catalogue's hash)
    fun nameCarriesSha(file: RegionFile): Boolean {
        val part = HASHED_ROUTING.matchEntire(file.name)?.groupValues?.get(1) ?: return false
        return file.sha256.startsWith(part, ignoreCase = true)
    }

    // Everything that belongs to a hashed routing file of the group, as (name of the .tar, file or folder): the tar,
    // its tile folder (also an unfinished one), partial downloads with their meta files and the unpack file
    fun groupRoutingEntries(dir: File, group: String): List<Pair<String, File>> {
        val entry = Regex(
            "^(" + Regex.escape(group) + "-[0-9a-f]{8,64}-tiles\\.tar)" +
                "(\\.d|\\.d\\.tmp|(\\.gz)?\\.part(\\.meta(\\.tmp)?|\\.etag)?|\\.unpack)?$",
        )
        return dir.listFiles().orEmpty().mapNotNull { f -> entry.matchEntire(f.name)?.let { it.groupValues[1] to f } }
    }

    fun routingDisk(dirs: KindDirs, pack: RegionPack): RoutingDisk {
        val file = pack.file(RegionFileKind.ROUTING) ?: return RoutingDisk.NONE
        val dir = dirs(RegionFileKind.ROUTING)
        if (File(dir, file.name).isFile) return RoutingDisk.EXACT
        val group = pack.routingGroup ?: return RoutingDisk.NONE
        if (!HASHED_ROUTING.matches(file.name)) return RoutingDisk.NONE
        val older = groupRoutingEntries(dir, group).any { (tar, f) -> f.name == tar && f.isFile }
        return if (older) RoutingDisk.OLDER else RoutingDisk.NONE
    }

    // The kinds whose file is there under exactly the catalogue's name
    fun exactKinds(dirs: KindDirs, pack: RegionPack): Set<RegionFileKind> =
        pack.files.filter { File(dirs(it.kind), it.name).isFile }.map { it.kind }.toSet()

    // Names of the old files of the group that go on working until keep is unpacked
    private fun retainOldRouting(dir: File, group: String, keep: File, sizeOf: (File) -> Long): Set<String> {
        val old = dir.listFiles()?.filter { f ->
            f.isFile && f != keep && GROUPED_ROUTING.matchEntire(f.name)?.groupValues?.get(1) == group &&
                (sizeOf(f) < RoutingTileDir.LIMIT_BYTES || RoutingTileDir.readyDir(f) != null)
        }.orEmpty()
        val marked = old.filter { RoutingTileDir.markSuperseded(it, keep) }
        // Only the extract the router waits for is ever unpacked: behind a larger one of another group nothing would
        // end the wait
        val waitedFor = RoutingTileDir.choose(dir.listFiles()?.toList().orEmpty(), sizeOf).pending == keep
        return if (waitedFor) marked.mapTo(HashSet()) { it.name } else emptySet()
    }

    private val _version = MutableStateFlow(0)

    // Incremented whenever the app adds or deletes a region file
    val version: StateFlow<Int> = _version.asStateFlow()

    // Created when missing
    fun mapsDir(context: Context): File {
        val dir = context.getExternalFilesDir("maps") ?: File(context.filesDir, "maps")
        dir.mkdirs()
        return dir
    }

    // All *.pmtiles files, sorted by name. Unfinished downloads (*.part) are not included
    fun installedFiles(context: Context): List<File> = installedFiles(mapsDir(context))

    fun installedFiles(dir: File): List<File> =
        dir.listFiles { file -> file.isFile && file.name.endsWith(EXTENSION) }
            ?.sortedBy { it.name }
            ?: emptyList()

    // Removes a region file and a leftover partial download. True when no file with that name is left
    fun delete(dir: File, fileName: String): Boolean {
        val file = File(dir, fileName)
        val removed = !file.exists() || file.delete()
        deletePart(dir, fileName)
        notifyChanged()
        return removed
    }

    // The folder of one file kind (maps, routing, places). Same folders as MapLayer, RoutingFiles and PlacesStore use
    fun dirFor(context: Context, kind: RegionFileKind): File {
        val dir = context.getExternalFilesDir(kind.dirName) ?: File(context.filesDir, kind.dirName)
        dir.mkdirs()
        return dir
    }

    fun dirs(context: Context): KindDirs = { kind -> dirFor(context, kind) }

    // The kinds of the pack whose file is installed (finished files only, not *.part)
    fun installedKinds(dirs: KindDirs, pack: RegionPack): Set<RegionFileKind> =
        pack.files.filter { File(dirs(it.kind), it.name).isFile || (it.kind == RegionFileKind.ROUTING && hasWideRouting(dirs(it.kind))) }
            .map { it.kind }.toSet()

    // One routing file for all of Central Europe ("centraleurope-<sha8>-tiles.tar", from a USB pack or a group
    // download) already holds the roads of every region of the list: the region's own routing file is then not missing
    private val WIDE_ROUTING = Regex("^centraleurope-[0-9a-f]{8}-tiles[.]tar$")

    fun hasWideRouting(routingDir: File): Boolean =
        routingDir.listFiles { f -> f.isFile && WIDE_ROUTING.matches(f.name) }?.isNotEmpty() == true

    // Removes the files of the pack and leftover partial downloads, except the files for which keep is true (shared
    // with another region that still needs them: neither the file nor a download of it is touched). True when no file
    // of the pack that was meant to go is left
    fun deletePack(dirs: KindDirs, pack: RegionPack, keep: (RegionFile) -> Boolean = { false }): Boolean {
        var removed = true
        for (file in pack.files) {
            if (keep(file)) continue
            val target = File(dirs(file.kind), file.name)
            // Older routing files that only waited for this one to be ready go with it
            if (file.kind == RegionFileKind.ROUTING) RoutingTileDir.deleteSupersededBy(target)
            if (target.exists() && !target.delete()) removed = false
            deletePart(dirs(file.kind), file.name)
        }
        notifyChanged()
        return removed
    }

    fun notifyChanged() {
        _version.update { it + 1 }
    }
}
