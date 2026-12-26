package com.smsoft.carnavigationhelper.data.maps

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// Pure logic of the regions the owner installs or removes from the add-on's web UI ("Install on car app" /
// "Remove from car app"). The app polls the catalogue (flags install / remove per region) and acts on it. No Android.

// Failed installs of one region: how often, when the last one failed, for which catalogue version
data class RetryState(val version: String, val failures: Int, val lastFailMs: Long, val message: String = "")

sealed interface RetryVerdict {
    data object Go : RetryVerdict
    data class WaitUntil(val ms: Long) : RetryVerdict

    // All retries are used up: waits for a new catalogue version or a manual retry
    data object Blocked : RetryVerdict
}

object RetryBackoff {
    const val MINUTE = 60_000L
    const val HOUR = 60 * MINUTE

    // Wait after the 1st, 2nd and 3rd failure of one catalogue version; after the 4th the region is blocked
    val STEPS_MS = listOf(15 * MINUTE, 1 * HOUR, 6 * HOUR)

    fun waitMs(failures: Int): Long? = when {
        failures <= 0 -> 0L
        failures <= STEPS_MS.size -> STEPS_MS[failures - 1]
        else -> null
    }

    fun verdict(state: RetryState?, catalogueVersion: String, now: Long): RetryVerdict {
        if (state == null || state.failures <= 0 || state.version != catalogueVersion) return RetryVerdict.Go
        val wait = waitMs(state.failures) ?: return RetryVerdict.Blocked
        // A clock that went back must not block for longer than the step itself
        val due = minOf(state.lastFailMs + wait, now + wait)
        return if (now >= due) RetryVerdict.Go else RetryVerdict.WaitUntil(due)
    }

    fun recordFailure(old: RetryState?, version: String, now: Long, message: String): RetryState {
        val before = if (old != null && old.version == version) old.failures else 0
        return RetryState(version, before + 1, now, message)
    }
}

// What the app knows about one catalogue region when it decides
data class RegionFacts(
    // The pack of the add-on's catalogue (carries the flags install / remove)
    val pack: RegionPack,
    val builtIn: RegionPack?,
    // Finished files of the region on the device (add-on and built-in file names)
    val installedKinds: Set<RegionFileKind>,
    val info: InstalledInfo?,
    // A download of it is queued or running
    val workActive: Boolean,
    val retry: RetryState?,
    // The region is in use by a running navigation
    val inUse: Boolean,
    // The key of the install request the user deleted or cancelled on the device (RequestRevision.key), if any
    val declinedKey: String? = null,
    // Every region of both catalogues with what is on the device: a file that another one still uses is not deleted
    val others: List<FileReferences.Holder> = emptyList(),
    // The queued download waits for a WorkManager backoff (an earlier run ended with a retry)
    val inBackoff: Boolean = false,
    // The queued or running download was started for an owner-requested install (not by the user's own button)
    val ownerWork: Boolean = false,
    // The routing file on the disk (catalogue name, an older one of the group, none)
    val routing: RoutingDisk = RoutingDisk.NONE,
    // The user started the download of exactly this catalogue entry: it is resumed and retried
    val approved: Boolean = false,
    // The app started the first install (nothing was on the device) and it is not complete yet
    val firstInstall: Boolean = false,
    // Unfinished or superseded files that a removal would delete
    val hasPartial: Boolean = false,
    // The last download failed
    val failed: Boolean = false,
)

sealed interface AutoAction {
    data object Nothing : AutoAction
    data object Install : AutoAction

    // The download is queued but waits for a backoff: queue it again now (the network is back, the app was started)
    data object Resume : AutoAction

    // A cancel is final: the work (running, waiting or in a retry backoff) is still there although the user declined
    // the request or the owner withdrew it, so it is cancelled
    data object CancelWork : AutoAction
    data object Remove : AutoAction

    // The owner wants it gone but a navigation uses it: skipped now, tried again later
    data object DeferRemove : AutoAction

    // The user deleted or cancelled this request on the device: it stays so until the request changes
    data object Declined : AutoAction

    // A newer version of an installed region: shown, downloaded only when the user presses the button
    data object UpdateAvailable : AutoAction
    data class WaitRetry(val untilMs: Long) : AutoAction
    data object Blocked : AutoAction
}

object HaAutoInstallPolicy {
    // Complete on the device and not older than the catalogue
    fun isCurrent(f: RegionFacts): Boolean {
        if (PackState.status(f.pack, f.installedKinds) != PackStatus.COMPLETE) return false
        if (RegionMerge.updateAvailable(f.pack, f.installedKinds, f.info, f.builtIn, f.routing)) return false
        val info = f.info
        return info == null || info.version.isBlank() || f.pack.version.isBlank() || info.version == f.pack.version
    }

    fun pendingUpdate(f: RegionFacts): Boolean =
        RegionMerge.pendingUpdate(f.pack, f.installedKinds, f.info, f.builtIn, f.routing)

    // The record names another version or hash although every file is there under its catalogue name with the
    // recorded hash, or a name that carries the hash (fetched for another region of the group): nothing to download
    fun recordOutdated(pack: RegionPack, exactKinds: Set<RegionFileKind>, info: InstalledInfo?): Boolean {
        if (info == null) return false
        val same = pack.files.all { file ->
            file.kind in exactKinds && (
                info.shas[file.kind].equals(file.sha256, ignoreCase = true) ||
                    (file.kind == RegionFileKind.ROUTING && RegionStore.nameCarriesSha(file))
                )
        }
        return same && (info.version != pack.version ||
            pack.files.any { !info.shas[it.kind].equals(it.sha256, ignoreCase = true) })
    }

    fun decide(f: RegionFacts, now: Long): AutoAction {
        if (f.pack.remove) {
            val onDevice = f.installedKinds.isNotEmpty() || f.hasPartial
            return when {
                !onDevice && !f.workActive && !f.failed -> AutoAction.Nothing
                f.inUse && onDevice -> AutoAction.DeferRemove
                else -> AutoAction.Remove
            }
        }
        // The owner withdrew the request (install flag off): an owner-requested download that is still there stops; the
        // user's own download of the region is left alone
        // (the owner's cancel stops any download of the region, also a queued one the user started)
        if (!f.pack.install) {
            if (f.workActive) {
                return if (f.pack.cancel || (f.ownerWork && !f.approved)) AutoAction.CancelWork else AutoAction.Nothing
            }
            // An update the user started is finished
            return if (f.approved && !f.pack.cancel && !isCurrent(f)) retry(f, now) else AutoAction.Nothing
        }
        if (isCurrent(f)) return AutoAction.Nothing
        // The user cancelled or deleted exactly this request: never installed again until the request changes
        if (RequestRevision.declined(f.pack, f.declinedKey)) return if (f.workActive && f.ownerWork) AutoAction.CancelWork else if (f.workActive) AutoAction.Nothing else AutoAction.Declined
        if (f.workActive) return if (f.inBackoff) AutoAction.Resume else AutoAction.Nothing
        if (!f.approved && !f.firstInstall && pendingUpdate(f)) return AutoAction.UpdateAvailable
        return retry(f, now)
    }

    private fun retry(f: RegionFacts, now: Long): AutoAction =
        when (val verdict = RetryBackoff.verdict(f.retry, RequestRevision.retryKey(f.pack), now)) {
            RetryVerdict.Go -> AutoAction.Install
            is RetryVerdict.WaitUntil -> AutoAction.WaitRetry(verdict.ms)
            RetryVerdict.Blocked -> AutoAction.Blocked
        }

    // Only the regions of the catalogue are ever touched; a region without a flag is left alone
    fun plan(facts: List<RegionFacts>, now: Long): Map<String, AutoAction> =
        facts.associate { it.pack.id to decide(it, now) }

    // The network the owner-requested download needs: Wi-Fi (unmetered) unless the setting allows mobile data
    fun network(allowMobile: Boolean): NetworkRequirement = RegionDlRules.requirement(allowMobile)

    // What the work of an owner-requested install asks WorkManager for: unmetered, or with the mobile setting any
    // validated network that is not roaming (a phone hotspot counts as metered)
    fun ownerNetwork(allowMobile: Boolean): NetworkRequirement = RegionDlRules.ownerRequirement(allowMobile)

    // The download waits for Wi-Fi (shown as "queued until Wi-Fi") when the current network does not qualify
    fun queuedForWifi(allowMobile: Boolean, onUnmetered: Boolean): Boolean =
        network(allowMobile) == NetworkRequirement.UNMETERED && !onUnmetered

    // Free space check before a download is queued: the space the missing files still need
    // (RegionPackDownloader.neededSpace: compressed bytes to fetch plus the unpacked file) plus the reserve must fit
    fun hasSpace(neededBytes: Long, freeBytes: Long): Boolean =
        neededBytes <= 0 || neededBytes + RegionDownloader.Companion.RESERVE_BYTES <= freeBytes

    // The packs whose files a removal deletes: every pack that names this region (add-on and built-in)
    fun removalPacks(f: RegionFacts): List<RegionPack> = listOfNotNull(f.pack, f.builtIn)

    // Files of the region that stay because another installed region still needs them (shared routing archive)
    fun keepFile(f: RegionFacts): (RegionFile) -> Boolean = { file -> FileReferences.isReferenced(file, f.pack.id, f.others) }

    // The same decision with the packs a delete removes (the user's Delete)
    fun keepFile(regionId: String, others: List<FileReferences.Holder>): (RegionFile) -> Boolean =
        { file -> FileReferences.isReferenced(file, regionId, others) }

    // Regions that a running navigation uses: the owner of the routing extract in use. When the owner can not be
    // told, every installed region counts as in use (nothing is deleted under a running navigation)
    fun inUseIds(navigating: Boolean, activeRoutingFile: String?, installed: Map<String, List<RegionPack>>): Set<String> {
        if (!navigating) return emptySet()
        val owners = installed.filterValues { packs ->
            activeRoutingFile != null && packs.any { p -> p.file(RegionFileKind.ROUTING)?.name == activeRoutingFile }
        }.keys
        return if (owners.isEmpty()) installed.keys else owners
    }
}

// One region of the device report
data class RegionReport(
    val id: String,
    val state: String,
    val version: String = "",
    val progress: Int = 0,
    val message: String = "",
    val bytesDone: Long = 0,
    val bytesTotal: Long = 0,
    // Smoothed transfer rate of the running download, 0 when unknown (queued and paused regions send 0)
    val bytesPerSecond: Double = 0.0,
    // SHA-256 of the installed files (from the install record)
    val files: Map<RegionFileKind, String> = emptyMap(),
)

object ReportState {
    const val INSTALLED = "installed"
    const val DOWNLOADING = "downloading"
    const val QUEUED = "queued"
    const val FAILED = "failed"
    const val REMOVED = "removed"
    const val ABSENT = "absent"
    // paused: interrupted by a lost connection, goes on by itself. cancelled: the cancel (device or add-on) is applied
    const val PAUSED = "paused"
    const val CANCELLED = "cancelled"
    val ALL = setOf(INSTALLED, DOWNLOADING, QUEUED, FAILED, REMOVED, ABSENT, PAUSED, CANCELLED)

    // The state of one region for the report. pack: the add-on's pack (null for a region that is installed from the
    // add-on but is not in the catalogue any more)
    fun of(
        id: String,
        pack: RegionPack?,
        installedKinds: Set<RegionFileKind>,
        info: InstalledInfo?,
        download: RegionDlState,
        retry: RetryState?,
        builtIn: RegionPack? = null,
        waitingMessage: String = "",
        failedMessage: (RegionDownloadError) -> String = { "" },
        // The user deleted or cancelled the current install request on this device
        declined: Boolean = false,
        routing: RoutingDisk = RoutingDisk.NONE,
        // The app may download on its own (approved by the user, or a first install)
        autoDownload: Boolean = false,
        // The owner asked for the removal and files of it are still there
        removalPending: Boolean = false,
    ): RegionReport {
        val hashes = info?.shas.orEmpty().filterKeys {
            it in installedKinds || (it == RegionFileKind.ROUTING && routing == RoutingDisk.OLDER)
        }
        val total = pack?.totalBytes ?: 0L
        val version = info?.version?.takeIf { it.isNotBlank() } ?: pack?.version.orEmpty()
        val complete = pack != null && PackState.status(pack, installedKinds) == PackStatus.COMPLETE
        val facts = pack?.let { RegionFacts(it, builtIn, installedKinds, info, false, retry, false, routing = routing) }
        val current = facts != null && HaAutoInstallPolicy.isCurrent(facts)
        // A newer version that waits for the user: the region counts as installed, with the installed version
        val updateWaits = facts != null && !facts.pack.remove && !(facts.pack.install && autoDownload) &&
            HaAutoInstallPolicy.pendingUpdate(facts)
        val stalledFailure = retry != null && retry.failures > 0 && retry.version == pack?.let { RequestRevision.retryKey(it) } && !current
        val report = when {
            download is RegionDlState.Downloading -> RegionReport(
                id, ReportState.DOWNLOADING, version, RegionDlRules.percent(download),
                bytesDone = download.bytesDone, bytesTotal = if (download.totalBytes > 0) download.totalBytes else total,
                bytesPerSecond = download.bytesPerSecond,
            )
            download is RegionDlState.Waiting && download.queuePosition <= 0 && download.interrupted -> RegionReport(
                id, ReportState.PAUSED, version, message = ReportMessages.INTERRUPTED,
                bytesDone = download.bytesDone, bytesTotal = if (download.totalBytes > 0) download.totalBytes else total,
            )
            download is RegionDlState.Waiting -> RegionReport(
                id, ReportState.QUEUED, version,
                message = if (download.queuePosition > 0) ReportMessages.queued(download.queuePosition)
                else if (download.needsUnmetered) waitingMessage else "",
                bytesDone = download.bytesDone, bytesTotal = if (download.totalBytes > 0) download.totalBytes else total,
            )
            // The owner's cancel is applied (nothing runs, nothing is queued): finished files stay. Never for a pack that is
            // completely installed (an old cancel in the add-on, files copied in by hand): that one is installed
            pack != null && pack.cancel && !pack.install && !pack.remove && !complete -> RegionReport(
                id, ReportState.CANCELLED, version, bytesDone = 0, bytesTotal = total,
            )
            download is RegionDlState.Failed -> RegionReport(
                id, ReportState.FAILED, version,
                message = retry?.message?.takeIf { it.isNotBlank() } ?: failedMessage(download.error), bytesTotal = total,
            )
            stalledFailure -> RegionReport(id, ReportState.FAILED, version, message = retry?.message.orEmpty(), bytesTotal = total)
            complete || (pack == null && info != null && installedKinds.isNotEmpty()) -> RegionReport(
                id, ReportState.INSTALLED, version, 100, bytesDone = total, bytesTotal = total,
            )
            updateWaits || (removalPending && pack?.remove == true) -> RegionReport(
                id, ReportState.INSTALLED, version, 100, bytesDone = total, bytesTotal = total,
            )
            installedKinds.isNotEmpty() -> RegionReport(
                id, if (pack?.install == true) ReportState.QUEUED else ReportState.ABSENT, version, bytesTotal = total,
            )
            pack?.remove == true -> RegionReport(id, ReportState.REMOVED, bytesTotal = total)
            pack != null && declined && pack.install ->
                RegionReport(id, ReportState.REMOVED, message = ReportMessages.DELETED_ON_DEVICE, bytesTotal = total)
            pack?.install == true -> RegionReport(id, ReportState.QUEUED, version, message = waitingMessage, bytesTotal = total)
            else -> RegionReport(id, ReportState.ABSENT, bytesTotal = total)
        }
        return report.copy(files = hashes)
    }
}

// The body of POST /api/regions/devices/report
object DeviceReportBuilder {
    const val MAX_BYTES = 8 * 1024
    const val MAX_NAME = 60
    const val MAX_MESSAGE = 200
    const val MAX_REGIONS = 200
    const val FILE_HASH_CHARS = 16
    private val deviceIdRegex = Regex("^[A-Za-z0-9_-]{8,64}$")

    fun isValidDeviceId(id: String): Boolean = deviceIdRegex.matches(id)

    // Control characters become spaces, the text is trimmed and cut at max characters (never inside a surrogate pair)
    fun clean(text: String, max: Int): String {
        val flat = text.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
        if (flat.length <= max) return flat
        var end = max
        if (end > 0 && Character.isHighSurrogate(flat[end - 1])) end--
        return flat.substring(0, end).trimEnd()
    }

    fun deviceName(name: String, fallback: String): String =
        clean(name, MAX_NAME).ifEmpty { clean(fallback, MAX_NAME) }.ifEmpty { "Android" }

    // The state that matters least is dropped first (no flag, nothing on the device), installed regions last
    private fun dropRank(state: String): Int = when (state) {
        ReportState.ABSENT -> 0
        ReportState.REMOVED -> 1
        ReportState.QUEUED -> 2
        ReportState.PAUSED -> 2
        ReportState.CANCELLED -> 1
        ReportState.FAILED -> 3
        ReportState.DOWNLOADING -> 4
        else -> 5
    }

    // Drops one entry: of the least important state the first one of the list (the oldest)
    internal fun dropOne(list: List<RegionReport>): List<RegionReport> {
        val index = list.indices.minWithOrNull(compareBy({ dropRank(list[it].state) }, { it })) ?: return list
        return list.filterIndexed { i, _ -> i != index }
    }

    // The JSON text, or null when the device id is not valid (nothing is sent then). Messages are shortened first;
    // when the report is still too big (or has too many regions) entries are dropped, least important first, and the
    // report says "truncated": true so the add-on knows the list is not complete
    fun build(
        deviceId: String,
        name: String,
        appVersion: String,
        regions: List<RegionReport>,
        fallbackName: String = "Android",
    ): String? {
        if (!isValidDeviceId(deviceId)) return null
        var list = regions.filter { it.id.isNotBlank() && RegionNames.isValidId(it.id) }.distinctBy { it.id }
        var truncated = false
        while (list.size > MAX_REGIONS) {
            list = dropOne(list)
            truncated = true
        }
        var messageMax = MAX_MESSAGE
        var withFiles = true
        while (true) {
            val text = encode(deviceId, deviceName(name, fallbackName), clean(appVersion, 40), list, messageMax, truncated, withFiles)
            if (text.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) return text
            // The file hashes go first: the add-on manages without them
            if (withFiles) {
                withFiles = false
            } else if (messageMax > 40) {
                messageMax = 40
            } else if (list.isNotEmpty()) {
                list = dropOne(list)
                truncated = true
            } else {
                return text
            }
        }
    }

    private fun encode(
        deviceId: String,
        name: String,
        appVersion: String,
        regions: List<RegionReport>,
        messageMax: Int,
        truncated: Boolean,
        withFiles: Boolean,
    ): String {
        val array: JsonArray = buildJsonArray {
            for (r in regions) {
                add(
                    buildJsonObject {
                        put("id", clean(r.id, 64))
                        put("state", if (r.state in ReportState.ALL) r.state else ReportState.ABSENT)
                        put("version", clean(r.version, 64))
                        put("progress", r.progress.coerceIn(0, 100))
                        put("message", clean(r.message, messageMax))
                        put("bytesDone", r.bytesDone.coerceAtLeast(0))
                        put("bytesTotal", r.bytesTotal.coerceAtLeast(0))
                        // Only for a running download that knows its rate (keeps the report small)
                        if (r.bytesPerSecond.isFinite() && r.bytesPerSecond > 0.0) put("bytesPerSecond", r.bytesPerSecond)
                        if (withFiles && r.files.isNotEmpty()) {
                            put("files", buildJsonObject { for ((kind, sha) in r.files) put(kind.key, sha.take(FILE_HASH_CHARS)) })
                        }
                    },
                )
            }
        }
        val root: JsonObject = buildJsonObject {
            put("deviceId", deviceId)
            put("name", name)
            put("appVersion", appVersion)
            put("regions", array)
            if (truncated) put("truncated", true)
        }
        return root.toString()
    }
}

// Reports are sent at most once per interval (progress during a download); the first one goes out at once
object ReportThrottle {
    const val MIN_INTERVAL_MS = 10_000L

    // How long to wait before the next report may be sent
    fun delayMs(nowMs: Long, lastSentMs: Long?): Long = when {
        lastSentMs == null -> 0L
        nowMs < lastSentMs -> 0L
        else -> (lastSentMs + MIN_INTERVAL_MS - nowMs).coerceAtLeast(0L)
    }

    // A change of the download state worth a report: another kind of state, or a new whole percent
    fun significant(before: RegionDlState?, after: RegionDlState?): Boolean {
        if (before == after) return false
        if (before is RegionDlState.Downloading && after is RegionDlState.Downloading) {
            return before.verifying != after.verifying || RegionDlRules.percent(before) != RegionDlRules.percent(after)
        }
        return true
    }
}

// Plain English texts of the report (the add-on shows them as they are)
object ReportMessages {
    const val WAITING_WIFI = "Queued until Wi-Fi"
    const val WAITING_NETWORK = "Queued until a network is available"
    const val NO_SPACE = "Not enough free space"

    // A lost connection (the car went to sleep): the install goes on by itself
    const val INTERRUPTED = "Interrupted \u2014 continues when the car is awake and online"

    // Waiting behind the running download (one region installs at a time)
    fun queued(position: Int) = "Queued (position $position)"
    const val DELETED_ON_DEVICE = "Deleted on the device"

    fun error(error: RegionDownloadError): String = when (error) {
        RegionDownloadError.InvalidServerUrl -> "Server address not usable"
        is RegionDownloadError.NotEnoughSpace -> "Not enough free space (" + (error.neededBytes + 1024 * 1024 - 1) / (1024 * 1024) + " MB needed)"
        is RegionDownloadError.Http -> "Server answered HTTP " + error.code
        RegionDownloadError.Network -> "Connection lost"
        RegionDownloadError.SizeMismatch -> "Downloaded file has the wrong size"
        RegionDownloadError.HashMismatch -> "Downloaded file failed the SHA-256 check"
        RegionDownloadError.Storage -> "File could not be written"
    }
}
