package com.smsoft.carnavigationhelper.data.maps

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.ConcurrentHashMap

// Pure helpers that keep regions from damaging each other's files, remember what the user decided, and judge the
// network and the connection to the add-on. No Android here.

// One lock per target file (canonical path). Two regions of a routing group share one routing archive: whoever holds
// the lock is the only writer of its .part file, the other one waits and then checks the installed file
object FileLocks {
    private val locks = ConcurrentHashMap<String, Mutex>()

    fun keyOf(file: File): String = try {
        file.canonicalPath
    } catch (_: java.io.IOException) {
        file.absoluteFile.path
    }

    fun mutexFor(file: File): Mutex = locks.computeIfAbsent(keyOf(file)) { Mutex() }

    // Runs block while holding the locks of all files (taken in path order, so two callers can not deadlock)
    suspend fun <T> withLocks(files: Collection<File>, block: suspend () -> T): T {
        val sorted = files.map { keyOf(it) to it }.distinctBy { it.first }.sortedBy { it.first }.map { it.second }
        suspend fun nest(index: Int): T =
            if (index >= sorted.size) block() else mutexFor(sorted[index]).withLock { nest(index + 1) }
        return nest(0)
    }
}

// Which files of a region another region still needs (neighbouring regions share one routing archive)
object FileReferences {
    // A region as the deletion logic sees it
    data class Holder(
        val pack: RegionPack,
        val installedKinds: Set<RegionFileKind>,
        // An install record exists (it was installed from the add-on)
        val hasRecord: Boolean = false,
        // A download of it is queued or running
        val busy: Boolean = false,
    )

    // Another region keeps [file] when it names the same file and counts as installed or wanted: it has an install
    // record, the owner asks for it, or one of its OTHER files is on the device (the shared file alone does not say
    // anything, it is there for every region of the group)
    fun isReferenced(file: RegionFile, ownerId: String, holders: Collection<Holder>): Boolean =
        holders.any { h ->
            h.pack.id != ownerId &&
                h.pack.files.any { it.kind == file.kind && it.name == file.name } &&
                (
                    h.hasRecord ||
                        (h.pack.install && !h.pack.remove) ||
                        h.pack.files.any { other -> (other.kind != file.kind || other.name != file.name) && other.kind in h.installedKinds }
                    )
        }

    // The files of the pack that nobody else needs (these are the ones a removal or a delete may remove)
    fun deletable(pack: RegionPack, holders: Collection<Holder>): List<RegionFile> =
        pack.files.filter { !isReferenced(it, pack.id, holders) }

    // Names of the others that keep a shared file (for the "shared with" text of the delete dialog)
    fun sharedWith(pack: RegionPack, holders: Collection<Holder>): List<String> =
        holders.filter { h ->
            h.pack.id != pack.id && pack.files.any { isReferenced(it, pack.id, listOf(h)) }
        }.map { it.pack.name }.distinct()
}

// What a removal (the owner's, or the user's Delete) still has to delete, and the old routing files of a group
object RegionRemoval {
    // Another region still needs routing files of the group: it is in the group and has an install record, is wanted,
    // is downloading, or has files of its own on the device. The wide Central Europe file also serves regions that do
    // not name its group
    fun groupReferenced(group: String, ownerId: String, holders: Collection<FileReferences.Holder>): Boolean =
        holders.any { h ->
            h.pack.id != ownerId &&
                (group == "centraleurope" || h.pack.routingGroup == group) &&
                (
                    h.hasRecord || h.busy || (h.pack.install && !h.pack.remove) ||
                        h.installedKinds.any { it != RegionFileKind.ROUTING }
                    )
        }

    // Routing files of the region's groups that nobody needs any more, as (name of the .tar, file or folder).
    // unknownRecords: a region is installed that no catalogue lists now, so its group is not known: all stay
    fun groupEntries(
        dirs: KindDirs,
        ownerId: String,
        packs: List<RegionPack>,
        holders: Collection<FileReferences.Holder>,
        unknownRecords: Boolean,
    ): List<Pair<String, File>> {
        if (unknownRecords) return emptyList()
        return packs.mapNotNull { it.routingGroup }.distinct()
            .filter { !groupReferenced(it, ownerId, holders) }
            .flatMap { RegionStore.groupRoutingEntries(dirs(RegionFileKind.ROUTING), it) }
            .filter { (tar, _) ->
                !FileReferences.isReferenced(RegionFile(RegionFileKind.ROUTING, tar, "", 0, ""), ownerId, holders)
            }
    }

    // Unfinished and superseded files of the region that a removal deletes
    fun leftovers(
        dirs: KindDirs,
        ownerId: String,
        packs: List<RegionPack>,
        holders: Collection<FileReferences.Holder>,
        unknownRecords: Boolean = false,
    ): List<File> {
        val own = packs.flatMap { it.files }.filter { !FileReferences.isReferenced(it, ownerId, holders) }.flatMap { f ->
            val dir = dirs(f.kind)
            listOf(
                RegionStore.partFile(dir, f.name),
                RegionStore.partFile(dir, TransferNames.gzName(f.name)),
                TransferNames.unpackFile(dir, f.name),
            ).filter { it.exists() }
        }
        return (own + groupEntries(dirs, ownerId, packs, holders, unknownRecords).map { it.second }).distinct()
    }

    // Finished files of the region that a removal deletes
    fun finished(
        dirs: KindDirs,
        ownerId: String,
        packs: List<RegionPack>,
        holders: Collection<FileReferences.Holder>,
    ): List<File> = packs.flatMap { it.files }
        .filter { !FileReferences.isReferenced(it, ownerId, holders) }
        .map { File(dirs(it.kind), it.name) }
        .filter { it.exists() }
        .distinct()

    fun deleteGroupEntries(entries: List<Pair<String, File>>) {
        for ((_, f) in entries) if (f.isDirectory) f.deleteRecursively() else f.delete()
        if (entries.isNotEmpty()) RegionStore.notifyChanged()
    }
}

// "The user's delete or cancel wins until the request changes". The request is identified by the catalogue's
// installRevision; an old add-on without revisions is identified by the pair (flag, catalogue version)
object RequestRevision {
    // The key of the current install request of the pack
    // What the user approved when he started an update: this version with these files
    fun updateKey(pack: RegionPack): String =
        pack.version + ":" + pack.files.joinToString(",") { it.kind.key + "=" + it.sha256.take(16).lowercase() }

    fun key(pack: RegionPack): String =
        if (pack.installRevision.isNotBlank()) "rev:" + pack.installRevision.trim() else "flag:" + pack.install + ":" + pack.version

    // The user overrode exactly this request: the pack must not be installed again
    fun declined(pack: RegionPack, storedKey: String?): Boolean =
        pack.install && !pack.remove && storedKey != null && storedKey == key(pack)

    // The same, but a pack whose files are all on the device (every kind, also the shared routing file) is never
    // shown or treated as declined: the user's delete is over once everything is there again (files copied in by hand)
    fun declined(pack: RegionPack, storedKey: String?, installedKinds: Set<RegionFileKind>): Boolean =
        declined(pack, storedKey) && PackState.status(pack, installedKinds) != PackStatus.COMPLETE

    // Key of the failure backoff (and of a block): a new request in the add-on starts with a clean slate
    fun retryKey(pack: RegionPack): String =
        if (pack.installRevision.isBlank()) pack.version else pack.version + "#" + pack.installRevision.trim()
}

// How safe the connection to the add-on is for the bearer token
enum class TokenRisk {
    // https, not configured, or a private / loopback address
    NONE,

    // http:// to a host that is not on a private range
    CLEARTEXT_PUBLIC,
}

object CleartextCheck {
    fun risk(url: String): TokenRisk {
        val base = MapServerUrl.normalize(url)?.takeIf { it.isNotEmpty() } ?: return TokenRisk.NONE
        if (!base.startsWith("http://", ignoreCase = true)) return TokenRisk.NONE
        val host = try {
            java.net.URI(base).host.orEmpty()
        } catch (_: java.net.URISyntaxException) {
            ""
        }
        return if (isPrivateHost(host)) TokenRisk.NONE else TokenRisk.CLEARTEXT_PUBLIC
    }

    // Loopback, link-local, private IPv4 / unique-local IPv6, the carrier-grade NAT range (VPN meshes use it) and plain
    // LAN names. No name lookup is made
    fun isPrivateHost(rawHost: String): Boolean {
        val host = rawHost.trim().removePrefix("[").removeSuffix("]").lowercase()
        if (host.isEmpty()) return false
        if (host == "localhost" || host.endsWith(".localhost")) return true
        if (host.contains(':')) {
            return host == "::1" || host.startsWith("fc") || host.startsWith("fd") ||
                host.startsWith("fe8") || host.startsWith("fe9") || host.startsWith("fea") || host.startsWith("feb")
        }
        val parts = host.split('.')
        if (parts.size == 4 && parts.all { p -> p.isNotEmpty() && p.all(Char::isDigit) && p.length <= 3 }) {
            val n = parts.map { it.toInt() }
            if (n.any { it > 255 }) return false
            return n[0] == 10 || n[0] == 127 ||
                (n[0] == 172 && n[1] in 16..31) ||
                (n[0] == 192 && n[1] == 168) ||
                (n[0] == 169 && n[1] == 254) ||
                (n[0] == 100 && n[1] in 64..127)
        }
        // A name without a dot is a LAN name; so are the usual local suffixes
        return !host.contains('.') || host.endsWith(".local") || host.endsWith(".lan") ||
            host.endsWith(".home.arpa") || host.endsWith(".internal") || host.endsWith(".home")
    }
}

// Which networks may start the checks and owner-requested installs
object NetworkEligibility {
    // Unmetered networks only, unless the user allowed mobile data for owner-requested regions: then every validated
    // network that is not roaming counts (a phone hotspot is metered but fine)
    fun eligible(allowMobile: Boolean, notMetered: Boolean, validated: Boolean, notRoaming: Boolean): Boolean =
        if (allowMobile) validated && notRoaming else notMetered
}

// Notification ids of the region downloads: one for the running download and one for its result, different for
// different regions (as far as a 30 bit hash goes) and never equal to each other
object RegionNotificationIds {
    private const val BASE = 4800
    private const val SPACE = 1 shl 28

    private fun slot(regionId: String): Int = (regionId.hashCode() and 0x7fffffff) % SPACE

    fun running(regionId: String): Int = BASE + slot(regionId) * 2

    fun result(regionId: String): Int = BASE + slot(regionId) * 2 + 1
}

// Name rules for the files of the add-on's regions: a region may only name files of its own id (or the routing group
// it is in), so a catalogue can not point a removal at the files of another region
object RegionNames {
    private val idRegex = Regex("[a-z0-9][a-z0-9_-]{1,40}")

    fun isValidId(id: String): Boolean = idRegex.matches(id)

    fun isOwnFile(id: String, group: String?, kind: RegionFileKind, name: String): Boolean {
        if (!isValidId(id)) return false
        return when (kind) {
            RegionFileKind.MAP -> name == "$id.pmtiles"
            RegionFileKind.PLACES -> name == "$id-places.sqlite"
            RegionFileKind.ROUTING -> {
                if (name == "$id-tiles.tar" || name == "$id-routing.tar") return true
                if (group.isNullOrEmpty() || !isValidId(group)) return false
                // <group>-tiles.tar and <group>-<hash>-tiles.tar
                name == "$group-tiles.tar" || Regex(Regex.escape(group) + "-[0-9a-f]{8,64}-tiles\\.tar").matches(name)
            }
        }
    }
}
