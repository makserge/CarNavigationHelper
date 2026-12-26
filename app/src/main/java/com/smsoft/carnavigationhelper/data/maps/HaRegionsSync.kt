package com.smsoft.carnavigationhelper.data.maps

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import com.smsoft.carnavigationhelper.nav.NavigationController
import com.smsoft.carnavigationhelper.nav.RoutingFiles
import com.smsoft.carnavigationhelper.nav.ev.EvTripController
import com.smsoft.carnavigationhelper.nav.ev.data.ChargerStore
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import com.smsoft.carnavigationhelper.service.NavigationServiceRules
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

// Regions the Home Assistant owner installs or removes from the add-on's web UI. The app polls the catalogue (flags
// install / remove), acts on it with HaAutoInstallPolicy, and reports its state back (fire-and-forget). Everything
// runs off the main thread; a failure of the add-on or the network is never an error for the user
@Singleton
class HaRegionsSync @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferences: UserPreferencesRepository,
    private val haRepo: HaRegionsRepository,
    private val holder: RegionDownloadHolder,
    private val navigation: Lazy<NavigationController>,
    private val evTrip: Lazy<EvTripController>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    // The weekly checks and the charger download, one at a time (not [mutex]: the checks call run(), which takes it)
    private val checksMutex = Mutex()
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private val _resourceDownload = MutableStateFlow(ResourceDownloadState.IDLE)
    val resourceDownload: StateFlow<ResourceDownloadState> = _resourceDownload.asStateFlow()

    @Volatile
    private var lastSentMs: Long? = null

    @Volatile
    private var lastNetworkRunMs = 0L
    private var started = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    // Idempotent: the report loop, the watch on the download states and the network callback
    @Synchronized
    fun start() {
        if (started) return
        started = true
        scope.launch { reportLoop() }
        scope.launch {
            var previous: Map<String, RegionDlState> = emptyMap()
            holder.states.collect { now ->
                if ((now.keys + previous.keys).any { ReportThrottle.significant(previous[it], now[it]) }) requestReport()
                previous = now
            }
        }
        registerNetworkCallback()
        scope.launch {
            run()
            runChecks()
        }
    }

    // The "Check now" button
    fun checkNow() {
        scope.launch {
            run(force = true)
            runChecks(forceResources = true)
        }
    }

    // Both weekly checks. The time of the last check is read inside the lock, so callers that come together check once
    suspend fun runChecks(forceResources: Boolean = false) = checksMutex.withLock {
        // The weekly checks must never take the app down
        try {
            runWeeklyIfDue()
            runResourcesIfDue(forceResources)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    // The weekly check of the downloaded regions (see WeeklyUpdateCheck): at most once a week, in the background, only on a
    // qualifying network. A forced catalogue check; act() then recounts the installed regions with a newer version
    // (the badge on the Regions screen). Nothing is downloaded by it
    private suspend fun runWeeklyIfDue() {
        val now = System.currentTimeMillis()
        val last = preferences.regionsUpdateCheckMsFlow.first()
        if (!WeeklyUpdateCheck.shouldRun(now, last, networkEligible())) return
        val status = run(force = true)
        WeeklyUpdateCheck.timeToStore(System.currentTimeMillis(), status.reachable)?.let { preferences.setRegionsUpdateCheckMs(it) }
    }

    // The same weekly gate for the app's own data files (the charger databases): the add-on lists them. The first
    // database is downloaded at once; files that differ later are only noted for the download button
    private suspend fun runResourcesIfDue(force: Boolean) {
        val (base, token) = addOn() ?: return
        val now = System.currentTimeMillis()
        val last = preferences.resourcesUpdateCheckMsFlow.first()
        if (!WeeklyUpdateCheck.shouldRun(now, last, networkEligible(), force)) return
        val updater = resourceUpdater()
        val outcome = withContext(Dispatchers.IO) {
            var result = updater.check(base, token)
            val checked = result as? ResourceOutcome.Done
            val hasDatabase = ChargerStore.files(ChargerStore.dir(context)).isNotEmpty()
            if (checked != null && checked.pending.isNotEmpty() &&
                ResourceRules.automatic(hasDatabase, preferences.resourcesFirstUnfinishedFlow.first())
            ) {
                preferences.setResourcesFirstUnfinished(true)
                val downloaded = updater.download(base, token, checked)
                if (downloaded.failed == 0) preferences.setResourcesFirstUnfinished(false)
                result = downloaded
            }
            result
        }
        storePending(outcome)
        WeeklyUpdateCheck.timeToStore(System.currentTimeMillis(), ResourceRules.succeeded(outcome))
            ?.let { preferences.setResourcesUpdateCheckMs(it) }
    }

    // The button of the charger databases
    fun downloadResources() {
        if (!_resourceDownload.compareAndSet(ResourceDownloadState.IDLE, ResourceDownloadState.DOWNLOADING) &&
            !_resourceDownload.compareAndSet(ResourceDownloadState.FAILED, ResourceDownloadState.DOWNLOADING) &&
            !_resourceDownload.compareAndSet(ResourceDownloadState.NEEDS_NETWORK, ResourceDownloadState.DOWNLOADING)
        ) {
            return
        }
        scope.launch {
            var end = ResourceDownloadState.FAILED
            try {
                checksMutex.withLock {
                    val (base, token) = addOn() ?: return@withLock
                    if (!networkEligible()) {
                        end = ResourceDownloadState.NEEDS_NETWORK
                        return@withLock
                    }
                    val updater = resourceUpdater()
                    val checked = updater.check(base, token) as? ResourceOutcome.Done ?: return@withLock
                    val done = updater.download(base, token, checked)
                    storePending(done)
                    if (done.failed == 0) end = ResourceDownloadState.IDLE
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            } finally {
                _resourceDownload.value = end
            }
        }
    }

    private fun resourceUpdater() = ResourceUpdater { ChargerStore.dir(context) }

    private suspend fun addOn(): Pair<String, String>? {
        val url = preferences.syncUrlFlow.first()
        val token = preferences.syncTokenFlow.first()
        if (!HaConfig.isConfigured(url, token)) return null
        return HaConfig.base(url)?.let { it to token }
    }

    // A check without a list says nothing: what was pending stays
    private suspend fun storePending(outcome: ResourceOutcome) {
        val done = outcome as? ResourceOutcome.Done ?: return
        if (done.listed == 0) return
        preferences.setResourcesPending(ResourcePending.of(done.pending)?.encode().orEmpty())
    }

    private suspend fun networkEligible(): Boolean = try {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val caps = manager?.getNetworkCapabilities(manager.activeNetwork)
        caps != null && NetworkEligibility.eligible(
            preferences.haRegionsMobileFlow.first(),
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING),
        )
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    // A network that qualifies (unmetered; with the mobile setting any validated network that is not roaming) checks
    // again; bursts of callbacks are collapsed. The capabilities arrive after onAvailable, so they are judged there
    private fun registerNetworkCallback() {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (System.currentTimeMillis() - lastNetworkRunMs < NETWORK_DEBOUNCE_MS) return
                val notMetered = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                val validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val notRoaming = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
                scope.launch {
                    val allowMobile = preferences.haRegionsMobileFlow.first()
                    if (!NetworkEligibility.eligible(allowMobile, notMetered, validated, notRoaming)) return@launch
                    val now = System.currentTimeMillis()
                    if (now - lastNetworkRunMs < NETWORK_DEBOUNCE_MS) return@launch
                    lastNetworkRunMs = now
                    run()
                    runChecks()
                }
            }

            // A network that went away (the box fell asleep, Wi-Fi dropped) ends the debounce: when it comes back, the
            // unfinished installs continue at once
            override fun onLost(network: Network) {
                lastNetworkRunMs = 0L
            }
        }
        runCatching { manager.registerNetworkCallback(request, callback) }.onSuccess { networkCallback = callback }
    }

    // Asks for a report; reports are sent at most every 10 s, the last request is always honoured
    fun requestReport() {
        signal.trySend(Unit)
    }

    private suspend fun reportLoop() {
        for (ignored in signal) {
            delay(ReportThrottle.delayMs(System.currentTimeMillis(), lastSentMs))
            lastSentMs = System.currentTimeMillis()
            try {
                sendReport()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Fire and forget
            }
        }
    }

    // One check: the catalogue, the actions the owner asked for, and a report. Safe to call from anywhere
    // Always on Dispatchers.IO (act() parses assets, reads the disk and may delete multi-GB files)
    suspend fun run(force: Boolean = false): HaStatus = withContext(Dispatchers.IO) {
        // The install queue goes on (app start, network back, periodic check): the first region starts when nothing runs
        RegionDownloadScheduler.restore(context)
        mutex.withLock {
            val status = haRepo.check(force)
            if (status.reachable) {
                try {
                    act(status)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The next check tries again
                }
            } else {
                // The network is there but the add-on does not answer yet (the car just woke up, the router or Home
                // Assistant is still starting): look again soon while an owner-requested install is unfinished
                try {
                    if (hasUnfinishedInstall(status)) RegionUpdateScheduler.runLater(context, UNREACHABLE_RECHECK_MS)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
            requestReport()
            status
        }
    }

    // An install the owner asked for (from the last catalogue we got) that is not complete and not declined on the device
    private fun hasUnfinishedInstall(status: HaStatus): Boolean {
        val dirs = RegionStore.dirs(context)
        return status.packs.any { pack ->
            pack.install && !pack.remove &&
                PackState.status(pack, RegionStore.installedKinds(dirs, pack)) != PackStatus.COMPLETE &&
                !RequestRevision.declined(pack, haRepo.declinedKey(pack.id), RegionStore.installedKinds(dirs, pack))
        }
    }

    // Every region of both catalogues with what is on the device, for the "does another region still need this
    // file" decision
    private fun holders(packs: List<RegionPack>, builtIn: List<RegionPack>, dirs: KindDirs, busy: Set<String>): List<FileReferences.Holder> =
        (packs + builtIn).map { pack ->
            FileReferences.Holder(pack, RegionStore.installedKinds(dirs, pack), haRepo.installed(pack.id) != null, pack.id in busy)
        }

    // A region is installed that no catalogue lists now: which routing group it needs is not known
    private fun unknownRecords(removedId: String, holders: List<FileReferences.Holder>): Boolean =
        haRepo.installedIds().any { id -> id != removedId && holders.none { it.pack.id == id } }

    private suspend fun act(status: HaStatus) {
        val builtIn = RegionUpdates.loadBuiltIn(context)
        val dirs = RegionStore.dirs(context)
        val phases = RegionDownloadScheduler.phases(context).first()
        val waitingForBackoff = RegionDownloadScheduler.inBackoff(context)
        val ownerWork = RegionDownloadScheduler.ownerWork(context)
        val queued = RegionQueueStore.load(context).map { it.id }.toSet()
        val allowMobile = preferences.haRegionsMobileFlow.first()
        val now = System.currentTimeMillis()
        val wanted = status.packs.filter { it.install || it.remove }
        // The routing file and the owners are only looked up when a removal is pending
        val inUse: Set<String> = if (wanted.none { it.remove }) emptySet() else inUseIds(status.packs, builtIn, dirs)
        val busy = queued + phases.filterValues { it != WorkPhase.NONE }.keys
        val holders = holders(status.packs, builtIn, dirs, busy)
        // A pack whose files are all installed is not declined any more (files copied in by hand, a reinstall by
        // other means): drop the stored record once so it does not come back after a later delete
        for (pack in status.packs) {
            // Every file is there already (another region of the group fetched the shared one): only the record is old
            if (HaAutoInstallPolicy.recordOutdated(pack, RegionStore.exactKinds(dirs, pack), haRepo.installed(pack.id))) {
                for (file in pack.files) haRepo.recordInstalled(pack.id, pack.version, file.kind, file.sha256)
            }
            if (PackState.status(pack, RegionStore.installedKinds(dirs, pack)) != PackStatus.COMPLETE) continue
            if (haRepo.declinedKey(pack.id) != null) haRepo.clearDeclined(pack.id)
            // Files copied in by hand have no install record: it is written now with the catalogue version, so the
            // report and the update check of later runs agree
            if (haRepo.installed(pack.id) == null) {
                for (file in pack.files) haRepo.recordInstalled(pack.id, pack.version, file.kind, file.sha256)
            }
        }
        val facts = status.packs.map { pack ->
            val own = builtIn.firstOrNull { it.id == pack.id }
            RegionFacts(
                pack = pack,
                builtIn = own,
                installedKinds = RegionStore.installedKinds(dirs, pack) + (own?.let { RegionStore.installedKinds(dirs, it) } ?: emptySet()),
                info = haRepo.installed(pack.id),
                workActive = (phases[pack.id] ?: WorkPhase.NONE) != WorkPhase.NONE ||
                    RegionDlRules.isActive(holder.state(pack.id)) || pack.id in queued,
                inBackoff = pack.id in waitingForBackoff,
                ownerWork = pack.id in ownerWork,
                retry = haRepo.retryState(pack.id),
                inUse = pack.id in inUse,
                declinedKey = haRepo.declinedKey(pack.id),
                others = holders,
                routing = RegionStore.routingDisk(dirs, pack),
                approved = haRepo.approvedKey(pack.id) == RequestRevision.updateKey(pack),
                firstInstall = haRepo.isFirstInstall(pack.id),
                hasPartial = pack.remove && RegionRemoval.leftovers(
                    dirs, pack.id, listOfNotNull(pack, own), holders, unknownRecords(pack.id, holders),
                ).isNotEmpty(),
                failed = haRepo.retryState(pack.id) != null || holder.state(pack.id) is RegionDlState.Failed,
            )
        }
        // A request that is gone (the owner cancelled it) ends the user's override: a new request is a new one
        for (f in facts) if (!f.pack.install) haRepo.clearDeclined(f.pack.id)
        for (f in facts) {
            val current = HaAutoInstallPolicy.isCurrent(f)
            if (!f.pack.install && !f.pack.remove && !f.approved || current) {
                if (f.retry != null) haRepo.clearFailure(f.pack.id)
            }
            // Done, or the owner cancelled: nothing to resume any more
            if (current && f.installedKinds.isNotEmpty() || f.pack.cancel && !f.pack.install) {
                haRepo.clearDownloadIntent(f.pack.id)
            }
        }
        var retryAt: Long? = null
        for ((id, action) in HaAutoInstallPolicy.plan(facts, now)) {
            val f = facts.first { it.pack.id == id }
            when (action) {
                AutoAction.Install -> {
                    if (!f.approved && f.installedKinds.none { it != RegionFileKind.ROUTING } && f.info == null) {
                        haRepo.setFirstInstall(id)
                    }
                    install(f, dirs, allowMobile)
                }
                // Queued behind a WorkManager backoff: the network is back or the app started, so go on now. The partial
                // files stay and the failed attempts are not touched
                AutoAction.Resume -> RegionDownloadScheduler.enqueue(context, f.pack.id, allowMobile, replace = true, owner = true, order = f.pack.installOrder)
                AutoAction.Remove -> remove(f, dirs)
                AutoAction.Declined, AutoAction.UpdateAvailable -> Unit
                // A cancelled or withdrawn request must not go on: stops the work and every queued retry of this region only
                AutoAction.CancelWork -> RegionDownloadScheduler.cancel(context, id)
                AutoAction.DeferRemove -> retryAt = minOf(retryAt ?: Long.MAX_VALUE, now + DEFER_REMOVE_MS)
                is AutoAction.WaitRetry -> retryAt = minOf(retryAt ?: Long.MAX_VALUE, action.untilMs)
                AutoAction.Blocked, AutoAction.Nothing -> Unit
            }
        }
        retryAt?.let { RegionUpdateScheduler.runLater(context, (it - now).coerceAtLeast(RetryBackoff.MINUTE)) }
        val count = RegionUpdates.countNow(context, builtIn, status, haRepo)
        haRepo.setUpdateCount(count)
    }

    private fun install(f: RegionFacts, dirs: KindDirs, allowMobile: Boolean) {
        val pack = f.pack
        val stale = RegionMerge.staleKinds(pack, f.installedKinds, f.info, f.builtIn, f.routing)
        val needed = RegionPackDownloader.neededSpace(pack, dirs, stale)
        val free = dirs(RegionFileKind.MAP).usableSpace
        if (!HaAutoInstallPolicy.hasSpace(needed, free)) {
            val error = RegionDownloadError.NotEnoughSpace(needed + RegionDownloader.RESERVE_BYTES)
            haRepo.recordFailure(pack.id, pack.version, ReportMessages.error(error))
            holder.set(pack.id, RegionDlState.Failed(error))
            return
        }
        holder.clear(pack.id)
        haRepo.resetAttempts(pack.id)
        RegionDownloadScheduler.enqueue(context, pack.id, allowMobile, owner = true, order = pack.installOrder)
    }

    // Cancels a running download of the region and waits until it has stopped (it must not move a verified file back
    // after the delete), then deletes the files that no other region needs, together with their partial downloads. A
    // file that is still locked by a transfer after the wait is left for the next check
    private suspend fun remove(f: RegionFacts, dirs: KindDirs) {
        val id = f.pack.id
        RegionDownloadScheduler.cancel(context, id)
        awaitWorkStopped(id)
        val keep = HaAutoInstallPolicy.keepFile(f)
        val packs = HaAutoInstallPolicy.removalPacks(f)
        val unknown = unknownRecords(id, f.others)
        val group = RegionRemoval.groupEntries(dirs, id, packs, f.others, unknown)
        val files = packs.flatMap { p -> p.files.filter { !keep(it) }.map { File(dirs(it.kind), it.name) } } +
            group.map { File(dirs(RegionFileKind.ROUTING), it.first) }.distinct()
        val done = withTimeoutOrNull(LOCK_WAIT_MS) {
            FileLocks.withLocks(files) {
                for (file in files) RegionDownloader.awaitTransfersStopped(file.parentFile ?: file, file.name)
                for (pack in packs) RegionStore.deletePack(dirs, pack, keep)
                RegionRemoval.deleteGroupEntries(RegionRemoval.groupEntries(dirs, id, packs, f.others, unknown))
            }
            true
        }
        if (done == null) return
        haRepo.forgetInstalled(id)
        haRepo.clearFailure(id)
        haRepo.resetAttempts(id)
        haRepo.clearDownloadIntent(id)
        holder.clear(id)
    }

    private suspend fun awaitWorkStopped(regionId: String) {
        withTimeoutOrNull(LOCK_WAIT_MS) {
            WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(RegionDownloadScheduler.workName(regionId))
                .first { infos -> infos.none { it.state == WorkInfo.State.RUNNING } }
        }
    }

    // True while a route is computed or followed. If that can not be told, it counts as running (nothing is deleted)
    private fun navigating(): Boolean = try {
        NavigationServiceRules.serviceWanted(navigation.get().state.value, evTrip.get().state.value.phase)
    } catch (_: Exception) {
        true
    }

    private fun inUseIds(packs: List<RegionPack>, builtIn: List<RegionPack>, dirs: KindDirs): Set<String> {
        val installed = HashMap<String, List<RegionPack>>()
        for (pack in packs) {
            val all = listOfNotNull(pack, builtIn.firstOrNull { it.id == pack.id })
            // An old routing file of the group may be the one in use
            val oldGroupFile = pack.routingGroup?.let {
                RegionStore.groupRoutingEntries(dirs(RegionFileKind.ROUTING), it).isNotEmpty()
            } == true
            if (oldGroupFile || all.any { RegionStore.installedKinds(dirs, it).isNotEmpty() }) installed[pack.id] = all
        }
        val routing = try {
            RoutingFiles.tilesFile(context)?.name
        } catch (_: Exception) {
            null
        }
        return HaAutoInstallPolicy.inUseIds(navigating(), routing, installed)
    }

    // What is reported: the regions the catalogue mentions plus the ones installed from the add-on
    private suspend fun buildReports(): List<RegionReport> {
        val status = haRepo.status.value
        val builtIn = RegionUpdates.loadBuiltIn(context)
        val dirs = RegionStore.dirs(context)
        val phases = RegionDownloadScheduler.phases(context).first()
        val allowMobile = preferences.haRegionsMobileFlow.first()
        val queue = RegionQueueStore.load(context)
        val positions = RegionQueue.positions(queue, phases.filterValues { it == WorkPhase.RUNNING }.keys)
        val ids = (status.packs.map { it.id } + haRepo.installedIds()).distinct()
        val holders = holders(status.packs, builtIn, dirs, queue.map { it.id }.toSet())
        return ids.map { id ->
            val pack = status.packs.firstOrNull { it.id == id }
            val own = builtIn.firstOrNull { it.id == id }
            val kinds = (pack?.let { RegionStore.installedKinds(dirs, it) } ?: emptySet()) +
                (own?.let { RegionStore.installedKinds(dirs, it) } ?: emptySet())
            val download = RegionDlRules.merge(
                held = holder.state(id),
                phase = phases[id] ?: WorkPhase.NONE,
                mobileDataAllowed = allowMobile,
                totalBytes = pack?.totalBytes ?: 0L,
                // Bytes of the partial files for queued and interrupted regions too
                partBytes = if (pack != null && ((phases[id] ?: WorkPhase.NONE) != WorkPhase.NONE || id in positions)) {
                    (pack.totalBytes - RegionPackDownloader.remainingBytes(pack, dirs)).coerceAtLeast(0L)
                } else {
                    0L
                },
                queuePosition = positions[id] ?: 0,
            )
            val approved = pack != null && haRepo.approvedKey(id) == RequestRevision.updateKey(pack)
            ReportState.of(
                id = id,
                pack = pack,
                installedKinds = kinds,
                info = haRepo.installed(id),
                download = download,
                retry = haRepo.retryState(id),
                builtIn = own,
                waitingMessage = if (allowMobile) ReportMessages.WAITING_NETWORK else ReportMessages.WAITING_WIFI,
                failedMessage = ReportMessages::error,
                declined = pack != null && RequestRevision.declined(pack, haRepo.declinedKey(id), kinds),
                routing = pack?.let { RegionStore.routingDisk(dirs, it) } ?: RoutingDisk.NONE,
                autoDownload = approved || haRepo.isFirstInstall(id),
                removalPending = pack != null && pack.remove && listOfNotNull(pack, own).let { packs ->
                    RegionRemoval.finished(dirs, id, packs, holders).isNotEmpty() ||
                        RegionRemoval.leftovers(dirs, id, packs, holders, unknownRecords(id, holders)).isNotEmpty()
                },
            )
        }
    }

    private suspend fun sendReport() {
        val url = preferences.syncUrlFlow.first()
        val token = preferences.syncTokenFlow.first()
        if (!HaConfig.isConfigured(url, token)) return
        val base = HaConfig.base(url) ?: return
        val body = DeviceReportBuilder.build(
            deviceId = preferences.haDeviceId(),
            name = preferences.haDeviceNameFlow.first(),
            appVersion = appVersion(),
            regions = buildReports(),
            fallbackName = Build.MODEL.orEmpty(),
        ) ?: return
        post("$base/api/regions/devices/report", token, body)
    }

    private fun appVersion(): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    } catch (_: Exception) {
        ""
    }

    // Short timeouts, no redirects (the token must not go to another host), the answer is ignored
    private fun post(address: String, token: String, body: String) {
        var connection: HttpURLConnection? = null
        try {
            connection = URL(address).openConnection() as HttpURLConnection
            connection.connectTimeout = REPORT_CONNECT_TIMEOUT_MS
            connection.readTimeout = REPORT_READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            for ((name, value) in HaConfig.bearer(token)) connection.setRequestProperty(name, value)
            val bytes = body.toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            connection.responseCode
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Ignored
        } finally {
            connection?.disconnect()
        }
    }

    companion object {
        const val NETWORK_DEBOUNCE_MS = 30_000L
        const val LOCK_WAIT_MS = 45_000L
        const val DEFER_REMOVE_MS = 10 * RetryBackoff.MINUTE
        const val UNREACHABLE_RECHECK_MS = 3 * RetryBackoff.MINUTE
        const val REPORT_CONNECT_TIMEOUT_MS = 3_000
        const val REPORT_READ_TIMEOUT_MS = 4_000
    }
}
