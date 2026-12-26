package com.smsoft.carnavigationhelper.data.maps

// Pure logic of the region sources (built-in catalogue and the Home Assistant add-on "Car Media Hub"): connection
// state, merge by id, update detection, resume headers, probe throttle and download ETA. No Android here.

enum class RegionSource { BUILT_IN, HOME_ASSISTANT }

enum class HaConnection { NOT_CONFIGURED, CHECKING, REACHABLE, UNREACHABLE, UNAUTHORIZED }

// What the app knows about the add-on: the connection and the last catalogue it got (kept while it is not reachable)
data class HaStatus(
    val connection: HaConnection = HaConnection.NOT_CONFIGURED,
    val lastCheckMs: Long? = null,
    val packs: List<RegionPack> = emptyList(),
) {
    val reachable: Boolean get() = connection == HaConnection.REACHABLE
}

// The address and token of the Home Assistant sync settings (the same for the music sync, trips and regions)
object HaConfig {
    fun isConfigured(url: String, token: String): Boolean =
        !MapServerUrl.normalize(url).isNullOrEmpty() && token.isNotBlank()

    // The address without trailing slashes, or null when it is not an http(s) address
    fun base(url: String): String? = MapServerUrl.normalize(url)?.takeIf { it.isNotEmpty() }

    fun bearer(token: String): Map<String, String> = mapOf("Authorization" to "Bearer ${token.trim()}")

    // The connection state for the answer of GET /api/regions/catalogue
    fun connectionFor(code: Int): HaConnection = when {
        code in 200..299 -> HaConnection.REACHABLE
        code == 401 || code == 403 -> HaConnection.UNAUTHORIZED
        else -> HaConnection.UNREACHABLE
    }
}

// What an installed region was installed from: catalogue version and SHA-256 of each file
data class InstalledInfo(val version: String, val shas: Map<RegionFileKind, String>)

// One region of the merged list (merged by id)
data class MergedRegion(
    val id: String,
    // The pack a download would fetch: the Home Assistant one when it is reachable, else the built-in one
    val pack: RegionPack,
    val builtIn: RegionPack?,
    val ha: RegionPack?,
    val onHa: Boolean,
    val downloadSource: RegionSource,
    // False for a region that only the (now unreachable) add-on offers
    val downloadable: Boolean,
)

object RegionMerge {
    // Home Assistant files take precedence over the built-in URLs while the add-on is reachable
    fun choose(builtIn: RegionPack?, ha: RegionPack?, haReachable: Boolean): RegionPack? = when {
        ha != null && haReachable -> ha
        builtIn != null -> builtIn
        else -> ha
    }

    // Built-in regions first (catalogue order), then the regions only the add-on offers (by name)
    fun merge(builtIn: List<RegionPack>, ha: List<RegionPack>, haReachable: Boolean): List<MergedRegion> {
        val haById = ha.associateBy { it.id }
        val builtById = builtIn.associateBy { it.id }
        val ids = builtIn.map { it.id } + ha.filter { it.id !in builtById }.sortedBy { it.name.lowercase() }.map { it.id }
        return ids.distinct().mapNotNull { id ->
            val b = builtById[id]
            val h = haById[id]
            val pack = choose(b, h, haReachable) ?: return@mapNotNull null
            val source = if (pack === h) RegionSource.HOME_ASSISTANT else RegionSource.BUILT_IN
            MergedRegion(
                id = id,
                pack = pack,
                builtIn = b,
                ha = h,
                onHa = h != null,
                downloadSource = source,
                downloadable = source == RegionSource.BUILT_IN || haReachable,
            )
        }
    }

    // Installed files whose content differs from the catalogue. The SHA-256 of the install is known from the
    // install record, or, for files that were installed before, from the built-in catalogue. Unknown: not stale.
    // A shared routing file is renamed when its content changes: with only an older file of the group on the disk the
    // recorded hash decides. A file there under a name that carries the catalogue's hash (another region of the group
    // fetched it) is current
    fun staleKinds(
        pack: RegionPack,
        installedKinds: Set<RegionFileKind>,
        info: InstalledInfo?,
        builtIn: RegionPack?,
        routing: RoutingDisk = RoutingDisk.NONE,
    ): Set<RegionFileKind> = pack.files.filter { file ->
        val isRouting = file.kind == RegionFileKind.ROUTING
        val known = when {
            isRouting && routing == RoutingDisk.OLDER -> info?.shas?.get(file.kind)
            file.kind !in installedKinds -> null
            isRouting && routing == RoutingDisk.EXACT && RegionStore.nameCarriesSha(file) -> null
            else -> info?.shas?.get(file.kind) ?: builtIn?.file(file.kind)?.sha256
        }
        known != null && !known.equals(file.sha256, ignoreCase = true)
    }.map { it.kind }.toSet()

    // An update is offered when an installed file differs by hash, or (no hash of any installed file known) when
    // the installed version differs from the version of the catalogue
    fun updateAvailable(
        pack: RegionPack,
        installedKinds: Set<RegionFileKind>,
        info: InstalledInfo?,
        builtIn: RegionPack?,
        routing: RoutingDisk = RoutingDisk.NONE,
    ): Boolean {
        if (staleKinds(pack, installedKinds, info, builtIn, routing).isNotEmpty()) return true
        if (installedKinds.isEmpty()) return false
        val anyHashKnown = pack.files.any { f ->
            f.kind in installedKinds && (info?.shas?.get(f.kind) ?: builtIn?.file(f.kind)?.sha256) != null
        }
        return !anyHashKnown && versionDiffers(pack, info)
    }

    private fun versionDiffers(pack: RegionPack, info: InstalledInfo?): Boolean =
        info != null && info.version.isNotBlank() && pack.version.isNotBlank() && info.version != pack.version

    // The region is on the device (the routing file alone says nothing: it may be another region's) and what the
    // catalogue offers is newer. Such a download is never started by the app itself
    fun pendingUpdate(
        pack: RegionPack,
        installedKinds: Set<RegionFileKind>,
        info: InstalledInfo?,
        builtIn: RegionPack?,
        routing: RoutingDisk = RoutingDisk.NONE,
    ): Boolean {
        val onDevice = installedKinds.any { it != RegionFileKind.ROUTING } ||
            (info != null && (installedKinds.isNotEmpty() || routing == RoutingDisk.OLDER))
        return onDevice &&
            (updateAvailable(pack, installedKinds, info, builtIn, routing) || versionDiffers(pack, info))
    }
}

// Where to download from, resolved at the time the download runs
data class DownloadTarget(val pack: RegionPack, val baseUrl: String, val headers: Map<String, String>)

sealed interface TargetChoice {
    data class Use(val target: DownloadTarget) : TargetChoice

    // The add-on is configured but did not answer and no built-in file exists: try again later
    data object WaitForHomeAssistant : TargetChoice

    // The region is in no catalogue
    data object Unknown : TargetChoice
}

object RegionTargetRules {
    fun choose(
        builtIn: RegionPack?,
        ha: RegionPack?,
        haReachable: Boolean,
        haConfigured: Boolean,
        haBase: String?,
        haToken: String,
        mapServerUrl: String,
    ): TargetChoice {
        if (ha != null && haReachable && haBase != null) {
            return TargetChoice.Use(DownloadTarget(ha, haBase, HaConfig.bearer(haToken)))
        }
        if (builtIn != null) return TargetChoice.Use(DownloadTarget(builtIn, mapServerUrl, emptyMap()))
        return if (haConfigured && !haReachable) TargetChoice.WaitForHomeAssistant else TargetChoice.Unknown
    }
}

// How to continue a partial file
sealed interface ResumeDecision {
    data object Complete : ResumeDecision
    data object Fresh : ResumeDecision
    data class Resume(val from: Long, val ifRange: String?) : ResumeDecision
}

// What a partial file was started from: the SHA-256 and size of the catalogue entry and the validators of the response
// (stored next to it as <name>.part.meta). A partial file is continued only when this matches the current catalogue
// synced: how many bytes of the partial file are known to be on the disk (fsync done). After a power cut the bytes behind
// it can be zeros or garbage, so a resume continues at this length; null = not known (older builds)
data class PartMeta(
    val sha256: String,
    val size: Long,
    val etag: String? = null,
    val lastModified: String? = null,
    val synced: Long? = null,
) {
    fun encode(): String = buildString {
        append("sha256=").append(sha256.lowercase()).append('\n')
        append("size=").append(size).append('\n')
        synced?.let { append("synced=").append(it).append('\n') }
        etag?.takeIf { it.isNotBlank() }?.let { append("etag=").append(oneLine(it)).append('\n') }
        lastModified?.takeIf { it.isNotBlank() }?.let { append("lastModified=").append(oneLine(it)).append('\n') }
    }

    // True when the partial file belongs to this catalogue entry
    fun matches(sha256: String, size: Long): Boolean = this.sha256.equals(sha256, ignoreCase = true) && this.size == size

    companion object {
        private fun oneLine(text: String) = text.trim().replace('\n', ' ').replace('\r', ' ')

        fun decode(text: String?): PartMeta? {
            if (text == null) return null
            val values = HashMap<String, String>()
            for (line in text.lines()) {
                val eq = line.indexOf('=')
                if (eq > 0) values.putIfAbsent(line.substring(0, eq).trim(), line.substring(eq + 1).trim())
            }
            val sha = values["sha256"]?.takeIf { it.isNotEmpty() } ?: return null
            val size = values["size"]?.toLongOrNull() ?: return null
            return PartMeta(
                sha, size, values["etag"]?.takeIf { it.isNotEmpty() }, values["lastModified"]?.takeIf { it.isNotEmpty() },
                values["synced"]?.toLongOrNull()?.takeIf { it >= 0 },
            )
        }
    }
}

object ResumeRules {
    // Without a meta file nothing says how much of the partial file was really written (the car lost power before the
    // meta file reached the disk): the last bytes may be garbage, so a resume goes back by this much. The final SHA-256
    // is the safety net either way
    const val UNKNOWN_TAIL_MARGIN = 8L * 1024 * 1024

    // partLength: bytes of the partial file; meta: what it was started from (null: unknown); the catalogue entry is
    // given by expectedSize and expectedSha. A partial file that belongs to ANOTHER catalogue entry is never continued.
    // Resume.from can be shorter than the file: the bytes behind it are cut off first (not known to be on the disk)
    fun decide(partLength: Long, expectedSize: Long, meta: PartMeta?, expectedSha: String): ResumeDecision = when {
        partLength <= 0 -> ResumeDecision.Fresh
        partLength > expectedSize -> ResumeDecision.Fresh
        // As long as the whole file and no meta file: a preallocated (sparse) part of a parallel transfer that ended before
        // its first meta file was saved. Its bytes are zeros, not data
        meta == null && partLength == expectedSize -> ResumeDecision.Fresh
        meta == null -> {
            val from = partLength - UNKNOWN_TAIL_MARGIN
            if (from <= 0) ResumeDecision.Fresh else ResumeDecision.Resume(from, null)
        }
        !meta.matches(expectedSha, expectedSize) -> ResumeDecision.Fresh
        // A weak validator can not guard a byte range (RFC 9110): start again
        meta.etag != null && meta.etag.startsWith("W/") -> ResumeDecision.Fresh
        else -> {
            val safe = minOf(partLength, meta.synced ?: partLength)
            when {
                safe <= 0 -> ResumeDecision.Fresh
                safe == expectedSize -> ResumeDecision.Complete
                else -> ResumeDecision.Resume(safe, meta.etag?.takeIf { it.isNotBlank() } ?: meta.lastModified?.takeIf { it.isNotBlank() })
            }
        }
    }

    // Range and If-Range headers of a request that continues at [have]; none for a fresh start
    fun headers(have: Long, etag: String?): Map<String, String> {
        if (have <= 0) return emptyMap()
        val result = LinkedHashMap<String, String>()
        result["Range"] = "bytes=$have-"
        if (!etag.isNullOrBlank() && !etag.startsWith("W/")) result["If-Range"] = etag
        return result
    }
}

// Remaining time of a download from the speed of the last samples (smoothed)
class EtaEstimator(private val alpha: Double = 0.3, private val minElapsedMs: Long = 2_000) {
    private var firstMs = -1L
    private var lastMs = -1L
    private var lastBytes = 0L
    private var speed = 0.0

    // The smoothed transfer rate in bytes per second, 0 while it is not known yet
    val bytesPerSecond: Double get() = speed

    // Seconds left, or null while the speed is not known yet
    fun update(nowMs: Long, bytesDone: Long, totalBytes: Long): Long? {
        if (firstMs < 0) {
            firstMs = nowMs
            lastMs = nowMs
            lastBytes = bytesDone
            return null
        }
        val dt = nowMs - lastMs
        if (dt > 0 && bytesDone >= lastBytes) {
            val instant = (bytesDone - lastBytes) * 1000.0 / dt
            speed = if (speed == 0.0) instant else alpha * instant + (1 - alpha) * speed
            lastMs = nowMs
            lastBytes = bytesDone
        }
        if (nowMs - firstMs < minElapsedMs || speed <= 0.0) return null
        return ((totalBytes - bytesDone).coerceAtLeast(0) / speed).toLong() + 1
    }
}

// Lets a probe of the add-on through at most once per interval, unless forced (button)
object ProbeThrottle {
    const val MIN_INTERVAL_MS = 15_000L

    fun allow(nowMs: Long, lastMs: Long?, force: Boolean): Boolean =
        force || lastMs == null || nowMs - lastMs >= MIN_INTERVAL_MS || nowMs < lastMs
}
