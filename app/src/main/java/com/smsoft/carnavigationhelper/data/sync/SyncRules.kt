package com.smsoft.carnavigationhelper.data.sync

import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

// The decisions of the sync that need no Android classes, so they can be unit tested:
// which remote files fit, which synced files may be removed, how a remote name maps to a local one.
object SyncRules {
    // Unfinished copies are written as "<name>.sync.part" next to the target
    const val PART_SUFFIX = ".sync.part"

    // The temp copy is created with this type. With the audio type, Android's ExternalStorageProvider appends the
    // audio extension ("01.mp3.sync.part.mp3"), and an orphaned temp would look like a song to the player and to cyp
    const val TEMP_MIME = "application/octet-stream"

    // Same audio types the add-on extracts and the player plays
    val AUDIO_EXTS = setOf("mp3", "flac", "wav", "ogg", "m4a")

    // Removals of files the server no longer lists are held back above this many files (or 25 % of the synced files)
    const val MASS_REMOVAL_MIN_FILES = 20
    // Least age of a held mass removal for an automatic run to confirm it
    const val HOLD_MIN_AGE_MS = 30L * 60 * 1000
    // No automatic run after the user pressed Stop
    const val AUTO_PAUSE_AFTER_STOP_MS = 10L * 60 * 1000

    // Longest name part created on the device, in UTF-8 bytes. Below the 255-byte limit, so ".sync.part" and a " (1)"
    // still fit and the provider never shortens a name on its own
    const val MAX_NAME_BYTES = 240

    // Characters FAT storage can not hold; Android's ExternalStorageProvider stores them as '_'
    private const val FAT_INVALID = "\"*:<>?\\|"

    // "x.mp3.sync.part" and what the provider made of it: "x.mp3.sync (1).part" on a name collision, and with the
    // older audio type "x.mp3.sync.part.mp3" or "x.mp3.sync.part (1).mp3"
    private val SYNC_TEMP = Regex("""\.sync(?: \(\d+\))?\.part(?: \(\d+\))?(?:\.[A-Za-z0-9]+)?$""")

    private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")

    // A path such as "Album/CD 1/01.mp3" with safe parts only and an audio extension
    fun isSafeAudioName(name: String): Boolean {
        if (name.isBlank() || name.contains('\\')) return false
        val parts = name.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." || it.startsWith(".") }) return false
        return parts.last().substringAfterLast('.', "").lowercase() in AUDIO_EXTS
    }

    // A temp copy of the sync, finished or not (see SYNC_TEMP)
    fun isSyncTemp(fileName: String): Boolean = SYNC_TEMP.containsMatchIn(fileName)

    // The name a part gets on the device: FAT-invalid and control characters become '_' (as Android does), trailing
    // dots and spaces are dropped (FAT drops them), and long names are shortened to MAX_NAME_BYTES keeping the extension.
    // The sync asks for this name itself, so the name it gets back is the one it expects
    fun localName(part: String): String {
        val mapped = buildString(part.length) {
            for (ch in part) append(if (ch.code < 0x20 || ch.code == 0x7F || ch in FAT_INVALID) '_' else ch)
        }
        val trimmed = mapped.trimEnd('.', ' ').ifEmpty { "_" }
        return trimToBytes(trimmed, MAX_NAME_BYTES)
    }

    // Two names that Android shared storage treats as the same file: case-insensitive and, on casefolded ext4,
    // normalization-insensitive. FAT mapping is included, so "A?.mp3" and "a_.MP3" are the same file too
    fun canonical(part: String): String =
        Normalizer.normalize(localName(part), Normalizer.Form.NFC).lowercase(Locale.ROOT)

    private fun utf8Length(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    private fun trimToBytes(name: String, maxBytes: Int): String {
        if (utf8Length(name) <= maxBytes) return name
        val dot = name.lastIndexOf('.')
        val ext = if (dot > 0 && name.length - dot <= 16) name.substring(dot) else ""
        var stem = name.substring(0, name.length - ext.length)
        val budget = maxBytes - utf8Length(ext)
        while (stem.isNotEmpty() && utf8Length(stem) > budget) {
            // Whole code points only, so a surrogate pair is never split
            stem = stem.substring(0, stem.offsetByCodePoints(stem.length, -1))
        }
        return stem.trimEnd('.', ' ').ifEmpty { "_" } + ext
    }

    data class Window(
        // Newest first, all of them fit in the quota together
        val files: List<RemoteFile>,
        // Each larger than the whole quota on its own: never synced, and shown to the user
        val tooLarge: List<RemoteFile>,
    )

    // The newest files that fit in the quota, by the server's file date (arrival time). Strict FIFO: the first file
    // that does not fit ends the window, so older files never jump ahead. A file larger than the whole quota can never
    // fit and is skipped instead, so it does not cut off every older file. quota == null means no limit
    fun window(files: List<RemoteFile>, quota: Long?): Window {
        // Stable sort: files with the same date keep the server's order
        val newestFirst = files.sortedByDescending { it.mtime }
        if (quota == null) return Window(newestFirst, emptyList())
        val tooLarge = newestFirst.filter { it.size > quota }
        val window = mutableListOf<RemoteFile>()
        var used = 0L
        for (file in newestFirst) {
            val size = file.size.coerceAtLeast(0L)
            if (size > quota) continue
            if (used + size > quota) break
            used += size
            window += file
        }
        return Window(window, tooLarge)
    }

    data class Evictions(val paths: List<String>, val fits: Boolean)

    // Synced files to remove so that incoming bytes fit: the shortest oldest-first run of candidates.
    // candidates are (local path, local size), oldest first; used is what the synced files take now
    fun evictions(candidates: List<Pair<String, Long>>, used: Long, incoming: Long, quota: Long?): Evictions {
        if (quota == null) return Evictions(emptyList(), true)
        var over = used + incoming - quota
        val paths = mutableListOf<String>()
        for ((path, size) in candidates) {
            if (over <= 0) break
            paths += path
            over -= size.coerceAtLeast(0L)
        }
        return Evictions(paths, over <= 0)
    }

    data class AbsentRemoval(
        // Remove the synced files the server no longer lists, now
        val remove: Boolean,
        // Stored until the next sync; that sync removes the files if it reports the same ones
        val pendingKey: String,
        // When the hold began (epoch ms), 0 = no hold. Kept while the same hold continues
        val heldSince: Long = 0,
    )

    // Files the server no longer lists are removed (deleting a release in Media Watcher removes it from the phone).
    // An empty list, or more than max(20, 25 % of the synced files) missing at once, looks like a server outage or a
    // changed library root more than like deletions: such a removal waits until two syncs in a row report the same files.
    // The wait is also a time: an automatic run confirms only a hold that is at least HOLD_MIN_AGE_MS old, so a run
    // that follows the holding one at once can not defeat the time the user has to check the server. A manual
    // "Sync now" may confirm at any time. heldSince 0 (a hold stored by an older version) counts as old enough
    fun absentRemoval(
        absent: Collection<String>,
        trackedCount: Int,
        remoteEmpty: Boolean,
        previousKey: String,
        previousHeldSince: Long = 0,
        now: Long = 0,
        automatic: Boolean = false,
    ): AbsentRemoval {
        if (absent.isEmpty()) return AbsentRemoval(remove = false, pendingKey = "")
        val limit = maxOf(MASS_REMOVAL_MIN_FILES, trackedCount / 4)
        if (!remoteEmpty && absent.size <= limit) return AbsentRemoval(remove = true, pendingKey = "")
        val key = removalKey(absent)
        if (key != previousKey) return AbsentRemoval(remove = false, pendingKey = key, heldSince = now)
        // A clock set back makes the age negative: not old enough, and the hold keeps its time
        val oldEnough = previousHeldSince == 0L || now - previousHeldSince >= HOLD_MIN_AGE_MS
        return if (!automatic || oldEnough) {
            AbsentRemoval(remove = true, pendingKey = "")
        } else {
            AbsentRemoval(remove = false, pendingKey = key, heldSince = previousHeldSince)
        }
    }

    // An automatic run does not start within AUTO_PAUSE_AFTER_STOP_MS after the user pressed Stop. A stop time in
    // the future (clock set back) does not block for good
    fun automaticAllowed(now: Long, stoppedAt: Long): Boolean =
        stoppedAt <= 0 || now < stoppedAt || now - stoppedAt >= AUTO_PAUSE_AFTER_STOP_MS

    enum class FolderChange { SAME, ADOPT, CHANGED }

    // The records (tracked files, alias map, held removals) belong to one music folder. A stored folder that differs
    // from the chosen one means they are the old folder's: CHANGED. Nothing stored yet (records of an older version,
    // or none) is ADOPT: those records were made in the folder chosen now, so they are kept and the folder is stored
    fun folderChange(stored: String, current: String): FolderChange = when {
        stored == current -> FolderChange.SAME
        stored.isEmpty() -> FolderChange.ADOPT
        else -> FolderChange.CHANGED
    }

    // The synced files to store when a run ends. trackedNow is the stored set plus what this run tracked ahead of a copy
    // or copied, minus what it removed itself; previous is the set the run started with; onDisk is the run's listing
    // of the music folder with its own copies and removals applied.
    // - A file tracked ahead whose copy did not happen is not on disk and is dropped.
    // - A stored path missing from the listing is dropped only when that listing can be trusted (the folder listed
    //   without an error). After a storage failure it is not: a failing folder can list short without any error, and
    //   one short listing must not make the sync forget its files (they would never be removed or counted again).
    //   Those paths stay, and the next run with a sound listing decides
    fun trackedAfterRun(
        trackedNow: Set<String>,
        previous: Set<String>,
        listingTrusted: Boolean,
        onDisk: (String) -> Boolean,
    ): Set<String> = trackedNow.filterTo(HashSet()) { onDisk(it) || (!listingTrusted && it in previous) }

    // Short fingerprint of a set of paths, so the pending set does not have to be stored in full
    fun removalKey(paths: Collection<String>): String = sha256Hex(paths.sorted().joinToString("\n"))

    private fun sha256Hex(text: String): String =
        hex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    // The hash the server sent, when it is a usable SHA-256 (64 hex characters); null = do not check
    fun expectedSha256(file: RemoteFile): String? = file.sha256?.takeIf { SHA256_HEX.matches(it) }?.lowercase()

    // A copy the sync made itself that is now shorter than listed: cut by a power loss (or older than the server's file).
    // It is copied again. Files the user put there, and longer ones (tags edited on the device), stay a conflict
    fun isDamagedCopy(tracked: Boolean, localSize: Long, listedSize: Long): Boolean =
        tracked && localSize in 0 until listedSize

    enum class CopyCheck {
        // Listed length (when known) and listed hash (when sent)
        OK,
        // Listed length, and the same bytes as the previous attempt whose hash also differed from the same listed
        // hash: the server's hash is out of date (rss_downloader takes it from its state file, which a tag edit
        // of the same size does not update), the bytes are not damaged
        STALE_HASH,
        // Listed length, but another hash: kept as a HashMismatch for the next attempt, the copy is discarded
        HASH_MISMATCH,
        // Shorter or longer than listed: discarded
        INCOMPLETE,
    }

    // Whether a downloaded copy is kept. previous is the mismatch recorded for this file by an earlier sync.
    // A damaged transfer gives other bytes each time, so two identical results against the same listed hash mean
    // the hash is wrong: the file is accepted on its second download instead of being downloaded every hour
    fun checkCopy(file: RemoteFile, bytes: Long, sha256: String?, previous: HashMismatch?): CopyCheck {
        if (file.size > 0 && bytes != file.size) return CopyCheck.INCOMPLETE
        val expected = expectedSha256(file) ?: return CopyCheck.OK
        if (sha256 == null) return CopyCheck.INCOMPLETE
        if (sha256.equals(expected, ignoreCase = true)) return CopyCheck.OK
        return if (previous != null && previous.listed.equals(expected, ignoreCase = true) &&
            previous.got.equals(sha256, ignoreCase = true)
        ) {
            CopyCheck.STALE_HASH
        } else {
            CopyCheck.HASH_MISMATCH
        }
    }

    // A copy is kept only if it has the listed length (when known) and the listed hash (when sent)
    fun isComplete(file: RemoteFile, bytes: Long, sha256: String?): Boolean =
        checkCopy(file, bytes, sha256, null) == CopyCheck.OK

    // Recorded mismatches that still matter: the file is still listed with the same hash
    fun keptMismatches(mismatches: Map<String, HashMismatch>, remote: List<RemoteFile>): Map<String, HashMismatch> {
        val listed = remote.associate { it.name to expectedSha256(it) }
        return mismatches.filter { (name, mismatch) -> listed[name]?.equals(mismatch.listed, ignoreCase = true) == true }
    }

    // Files whose copy was cut off in earlier runs (for example the system stopped the job after its time limit) go
    // last, the least interrupted first, so big files can not block every older missing file or take turns at it.
    // Files never interrupted keep their order
    fun copyOrder(missing: List<RemoteFile>, interrupted: Map<String, Int>): List<RemoteFile> {
        if (interrupted.isEmpty()) return missing
        // Stable sort: files with the same count keep their order
        return missing.sortedBy { interrupted[it.name] ?: 0 }
    }

    // The single name an older version stored counts as one interruption
    fun copyOrder(missing: List<RemoteFile>, interrupted: String): List<RemoteFile> =
        copyOrder(missing, if (interrupted.isEmpty()) emptyMap() else mapOf(interrupted to 1))

    // The stored counts plus the name an older version stored; names the server no longer lists are dropped
    fun interruptedCounts(stored: Map<String, Int>, legacy: String, remote: Collection<RemoteFile>): Map<String, Int> {
        val merged = if (legacy.isNotEmpty() && legacy !in stored) stored + (legacy to 1) else stored
        val listed = remote.mapTo(HashSet()) { it.name }
        return merged.filter { (name, count) -> name in listed && count > 0 }
    }

    // Capacity and free bytes of the volume, or null when either is unknown or makes no sense. The limits (share of the
    // storage, reserve) need both, so a null here must stop the sync instead of switching them off
    fun usableSpace(total: Long?, free: Long?): Pair<Long, Long>? {
        if (total == null || free == null || total <= 0 || free < 0) return null
        return total to free
    }

    // Writing bytes must leave the reserve free
    fun hasRoom(free: Long, bytes: Long, reserve: Long): Boolean = free - bytes >= reserve

    // A big file is put together in the app's own folder (sync-tmp) and then copied into the music folder: both exist at once.
    // On the primary storage (and when the volume is not known) they share the free space, so the file needs its size twice
    // minus what the partial file already holds; on a card the partial file lives elsewhere and only the copy counts here
    // (the other volume is checked by SyncClient.downloadLarge)
    fun tmpSharesVolume(volumeId: String): Boolean = volumeId.isEmpty() || volumeId == "primary"

    // Free bytes the music volume needs to take this file. resumedBytes: already in the partial file (and so already gone
    // from the free space)
    fun reserveBytes(size: Long, large: Boolean, tmpSharesVolume: Boolean, resumedBytes: Long): Long {
        val own = size.coerceAtLeast(0L)
        if (!large || !tmpSharesVolume) return own
        return own + (own - resumedBytes.coerceIn(0L, own))
    }

    // The probe (a warm-up and three stages of a few MB each) is worth it only for a big run, never on a metered network
    fun shouldProbe(totalBytes: Long, metered: Boolean, restricted: Boolean): Boolean =
        com.smsoft.carnavigationhelper.data.transfer.ProbeRules.shouldProbe(totalBytes, metered, restricted)

    // Folders that may have been emptied by removing these files: every folder above them, deepest first, so a folder
    // that only held an emptied folder is tried after it. The music folder itself ("") is never in the list. The
    // caller still checks each one on the storage and removes it only if it holds nothing
    fun foldersToTry(removedPaths: Collection<String>): List<String> {
        val dirs = HashSet<String>()
        for (path in removedPaths) {
            var dir = path.substringBeforeLast('/', "")
            while (dir.isNotEmpty()) {
                dirs.add(dir)
                dir = dir.substringBeforeLast('/', "")
            }
        }
        return dirs.sortedWith(compareByDescending<String> { it.count { c -> c == '/' } }.thenBy { it })
    }
}

// The files and folders below the music folder by path, and how a remote name maps onto them.
// Android shared storage is case-insensitive and maps FAT-invalid characters, so a remote name may already exist under
// another spelling. The sync reuses such a folder and does not copy a file next to a twin it would collide with:
// otherwise the provider makes "X (1)", "X (2)", ... on every sync.
class LocalIndex(files: Map<String, Long>, dirs: Collection<String>) {
    private class Folder {
        val dirs = HashSet<String>()
        val files = HashSet<String>()
    }

    private val sizes = HashMap<String, Long>()
    private val folders = HashMap<String, Folder>()

    init {
        folders[""] = Folder()
        dirs.sortedBy { it.length }.forEach { addDir(it) }
        files.forEach { (path, size) -> addFile(path, size) }
    }

    val files: Map<String, Long> get() = sizes

    fun size(path: String): Long? = sizes[path]

    fun addFile(path: String, size: Long) {
        val parent = path.substringBeforeLast('/', "")
        addDir(parent)
        folder(parent).files += path.substringAfterLast('/')
        sizes[path] = size
    }

    fun removeFile(path: String) {
        sizes.remove(path)
        folders[path.substringBeforeLast('/', "")]?.files?.remove(path.substringAfterLast('/'))
    }

    private fun addDir(path: String) {
        if (path.isEmpty() || folders.containsKey(path)) return
        val parent = path.substringBeforeLast('/', "")
        addDir(parent)
        folder(parent).dirs += path.substringAfterLast('/')
        folders[path] = Folder()
    }

    private fun folder(path: String): Folder = folders.getOrPut(path) { Folder() }

    data class Target(
        // Local path the remote file has or gets
        val path: String,
        // Size of the local file at that path, null if there is none
        val size: Long?,
        // Another local file the provider would treat as the same name; the remote file is then a conflict
        val twin: String?,
    )

    // alias is the local path recorded when a copy came back under an unexpected name
    fun resolve(remoteName: String, alias: String? = null): Target {
        if (alias != null) sizes[alias]?.let { return Target(alias, it, null) }
        val parts = remoteName.split('/')
        var dir = ""
        for (part in parts.dropLast(1)) {
            val names = folders[dir]?.dirs.orEmpty()
            val name = if (part in names) part else matching(names, part) ?: SyncRules.localName(part)
            dir = join(dir, name)
        }
        val base = parts.last()
        val names = folders[dir]?.files.orEmpty()
        val local = SyncRules.localName(base)
        val exact = when {
            base in names -> base
            local in names -> local
            else -> null
        }
        if (exact != null) return join(dir, exact).let { Target(it, sizes[it], null) }
        return Target(join(dir, local), null, matching(names, base)?.let { join(dir, it) })
    }

    // The first name (in sort order, so the result does not depend on listing order) equal to part on Android storage
    private fun matching(names: Collection<String>, part: String): String? {
        val wanted = SyncRules.canonical(part)
        return names.filter { SyncRules.canonical(it) == wanted }.minOrNull()
    }

    private fun join(dir: String, name: String) = if (dir.isEmpty()) name else "$dir/$name"
}
