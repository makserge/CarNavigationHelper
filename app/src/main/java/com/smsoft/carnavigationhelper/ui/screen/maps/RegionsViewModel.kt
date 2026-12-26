package com.smsoft.carnavigationhelper.ui.screen.maps

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.smsoft.carnavigationhelper.data.maps.CleartextCheck
import com.smsoft.carnavigationhelper.data.maps.FileLocks
import com.smsoft.carnavigationhelper.data.maps.FileReferences
import com.smsoft.carnavigationhelper.data.maps.HaAutoInstallPolicy
import com.smsoft.carnavigationhelper.data.maps.HaRegionsRepository
import com.smsoft.carnavigationhelper.data.maps.RegionDownloader
import com.smsoft.carnavigationhelper.data.maps.RequestRevision
import com.smsoft.carnavigationhelper.data.maps.TokenRisk
import com.smsoft.carnavigationhelper.data.maps.HaRegionsSync
import com.smsoft.carnavigationhelper.data.maps.HaStatus
import com.smsoft.carnavigationhelper.data.maps.KindDirs
import com.smsoft.carnavigationhelper.data.maps.MapServerUrl
import com.smsoft.carnavigationhelper.data.maps.MergedRegion
import com.smsoft.carnavigationhelper.data.maps.PackState
import com.smsoft.carnavigationhelper.data.maps.PackStatus
import com.smsoft.carnavigationhelper.data.maps.RegionCatalogue
import com.smsoft.carnavigationhelper.data.maps.RegionDlRules
import com.smsoft.carnavigationhelper.data.maps.RegionDlState
import com.smsoft.carnavigationhelper.data.maps.RegionDownloadHolder
import com.smsoft.carnavigationhelper.data.maps.RegionDownloadScheduler
import com.smsoft.carnavigationhelper.data.maps.RegionFileKind
import com.smsoft.carnavigationhelper.data.maps.RegionMerge
import com.smsoft.carnavigationhelper.data.maps.RegionPack
import com.smsoft.carnavigationhelper.data.maps.RegionPackDownloader
import com.smsoft.carnavigationhelper.data.maps.QueueEntry
import com.smsoft.carnavigationhelper.data.maps.RegionQueue
import com.smsoft.carnavigationhelper.data.maps.RegionQueueStore
import com.smsoft.carnavigationhelper.data.maps.RegionRemoval
import com.smsoft.carnavigationhelper.data.maps.ResourceDownloadState
import com.smsoft.carnavigationhelper.data.maps.ResourcePending
import com.smsoft.carnavigationhelper.data.maps.RegionSource
import com.smsoft.carnavigationhelper.data.maps.RegionStore
import com.smsoft.carnavigationhelper.data.maps.WorkPhase
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

data class RegionItem(
    val region: RegionPack,
    val installedKinds: Set<RegionFileKind>,
    // What the background download of this region is doing (live, from the application-wide holder)
    val download: RegionDlState,
    // The add-on offers this region (badge "on Home Assistant")
    val onHa: Boolean = false,
    // An installed file differs from the one on the add-on
    val updateAvailable: Boolean = false,
    val downloadSource: RegionSource = RegionSource.BUILT_IN,
    // A download can be started now (the add-on is reachable, or the built-in server address is set)
    val canStart: Boolean = true,
    // Packs whose files a delete removes (the built-in and the add-on pack can name their files differently)
    val allPacks: List<RegionPack> = listOf(region),
    // The Home Assistant owner asked for this region on the app (install) or off it (remove)
    val requested: Boolean = false,
    val removeRequested: Boolean = false,
    // The user deleted or cancelled the current request on this device: it stays so until the request changes
    val declined: Boolean = false,
    // Names of other regions that use a file of this one (a shared routing archive stays when this one is deleted)
    val sharedWith: List<String> = emptyList(),
) {
    val status: PackStatus get() = PackState.status(region, installedKinds)
    val missingKinds: List<RegionFileKind> get() = PackState.missing(region, installedKinds)
}

data class RegionsUiState(
    val serverUrl: String = "",
    val items: List<RegionItem> = emptyList(),
    // Some region is downloading or waiting (the screen starts one download at a time)
    val downloading: Boolean = false,
    val mobileData: Boolean = false,
    val catalogueFailed: Boolean = false,
    val ha: HaStatus = HaStatus(),
    val updateCount: Int = 0,
    // Regions the owner requested may use mobile data (default off)
    val haMobile: Boolean = false,
    // Name of this device in Home Assistant as typed (empty = the device model)
    val deviceName: String = "",
    // The token goes over http:// to a host that is not on a private range (warning line in the source section)
    val tokenRisk: TokenRisk = TokenRisk.NONE,
    // An install runs, the app may be put to sleep by battery optimisation and the notice was not answered yet
    val batteryNotice: Boolean = false,
)

// The downloads run in WorkManager (RegionDownloadWorker) and are owned by RegionDownloadHolder, so this view model
// only observes them and sends enqueue / cancel. The Home Assistant add-on is probed when the screen opens and when
// the network changes (never on the main thread)
@HiltViewModel
class RegionsViewModel @Inject constructor(
    private val userPreferencesRepository: UserPreferencesRepository,
    private val holder: RegionDownloadHolder,
    private val haRepository: HaRegionsRepository,
    private val haSync: HaRegionsSync,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    private data class Loaded(val regions: List<RegionPack>, val failed: Boolean)

    private val catalogue = MutableStateFlow<Loaded?>(null)
    private data class Downloads(
        val held: Map<String, RegionDlState>,
        val phases: Map<String, WorkPhase>,
        val mobile: Boolean,
        val haMobile: Boolean,
        val deviceName: String,
        val queue: List<QueueEntry> = emptyList(),
    )

    private val downloads = combine(
        combine(
            holder.states,
            RegionDownloadScheduler.phases(context),
            userPreferencesRepository.mapsMobileDataFlow,
            userPreferencesRepository.haRegionsMobileFlow,
            userPreferencesRepository.haDeviceNameFlow,
        ) { held, phases, mobile, haMobile, name -> Downloads(held, phases, mobile, haMobile, name) },
        RegionQueueStore.flow(context),
    ) { d, queue -> d.copy(queue = queue) }

    private data class Sources(val serverUrl: String, val loaded: Loaded?, val ha: HaStatus, val updates: Int)

    private val sources = combine(
        userPreferencesRepository.mapServerUrlFlow,
        catalogue,
        haRepository.status,
        haRepository.updateCount,
        RegionStore.version,
    ) { serverUrl, loaded, ha, updates, _ -> Sources(serverUrl, loaded, ha, updates) }

    val uiState: StateFlow<RegionsUiState> = combine(
        sources, downloads, userPreferencesRepository.syncUrlFlow, userPreferencesRepository.regionsBatteryNoticeDoneFlow,
    ) { src, dl, haUrl, batteryDone ->
        val held = dl.held
        val phases = dl.phases
        val mobile = dl.mobile
        val dirs = RegionStore.dirs(context)
        val merged = RegionMerge.merge(src.loaded?.regions.orEmpty(), src.ha.packs, src.ha.reachable)
        val serverSet = src.serverUrl.isNotEmpty()
        val holders = holdersOfMerged(dirs, merged)
        val positions = RegionQueue.positions(dl.queue, phases.filterValues { it == WorkPhase.RUNNING }.keys)
        val items = merged.map { m ->
            val installed = installedUnion(dirs, m)
            val info = haRepository.installed(m.id)
            RegionItem(
                region = m.pack,
                installedKinds = RegionStore.installedKinds(dirs, m.pack),
                download = RegionDlRules.merge(
                    held = held[m.id] ?: RegionDlState.Idle,
                    phase = phases[m.id] ?: WorkPhase.NONE,
                    mobileDataAllowed = if (m.ha?.install == true) dl.haMobile else mobile,
                    totalBytes = m.pack.totalBytes,
                    // Bytes on the disk, read only while a download is queued or running (stat calls)
                    partBytes = if ((phases[m.id] ?: WorkPhase.NONE) == WorkPhase.NONE) 0L else bytesHere(dirs, m.pack),
                    queuePosition = positions[m.id] ?: 0,
                ),
                onHa = m.onHa,
                updateAvailable = m.ha != null && RegionMerge.pendingUpdate(
                    m.ha, installed, info, m.builtIn, RegionStore.routingDisk(dirs, m.ha),
                ),
                downloadSource = m.downloadSource,
                canStart = m.downloadable && (m.downloadSource == RegionSource.HOME_ASSISTANT || serverSet),
                allPacks = listOfNotNull(m.builtIn, m.ha).ifEmpty { listOf(m.pack) },
                requested = m.ha?.install == true && m.ha.remove.not(),
                removeRequested = m.ha?.remove == true,
                declined = m.ha != null && RequestRevision.declined(m.ha, haRepository.declinedKey(m.id), RegionStore.installedKinds(dirs, m.ha)),
                sharedWith = listOfNotNull(m.builtIn, m.ha).ifEmpty { listOf(m.pack) }
                    .flatMap { FileReferences.sharedWith(it, holders) }.distinct(),
            )
        }
        // While the add-on answers the badge is the live number, else what the last check found
        val updates = if (src.ha.reachable) items.count { it.updateAvailable } else src.updates
        RegionsUiState(
            serverUrl = src.serverUrl,
            items = items,
            downloading = items.any { RegionDlRules.isActive(it.download) },
            mobileData = mobile,
            catalogueFailed = src.loaded?.failed == true,
            ha = src.ha,
            updateCount = updates,
            haMobile = dl.haMobile,
            deviceName = dl.deviceName,
            tokenRisk = CleartextCheck.risk(haUrl),
            batteryNotice = !batteryDone && items.any { RegionDlRules.isActive(it.download) } && !ignoringBatteryOptimisation(),
        )
    }.flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RegionsUiState())

    // Bytes of the pack on the disk: finished files and the partial files of the missing ones
    private fun bytesHere(dirs: KindDirs, pack: RegionPack): Long =
        (pack.totalBytes - RegionPackDownloader.remainingBytes(pack, dirs)).coerceAtLeast(0L)

    // Every pack of the list with what is on the device (for "does another region still need this file")
    private fun holdersOfMerged(dirs: KindDirs, merged: List<MergedRegion>): List<FileReferences.Holder> =
        merged.flatMap { m ->
            val recorded = haRepository.installed(m.id) != null
            listOfNotNull(m.builtIn, m.ha).map { FileReferences.Holder(it, RegionStore.installedKinds(dirs, it), recorded) }
        }

    // The add-on's pack of the region while the owner asks for it on this app (the request the user may override)
    private fun requestedPack(regionId: String): RegionPack? =
        (uiState.value.items.firstOrNull { it.region.id == regionId }
            ?.allPacks?.firstOrNull { it.source == RegionSource.HOME_ASSISTANT && it.install && !it.remove })
            // The screen state may not be loaded yet (a cancel right after the start): the stored catalogue knows too
            ?: haRepository.status.value.packs.firstOrNull { it.id == regionId && it.install && !it.remove }

    private fun installedUnion(dirs: KindDirs, m: MergedRegion): Set<RegionFileKind> =
        RegionStore.installedKinds(dirs, m.pack) +
            (m.builtIn?.let { RegionStore.installedKinds(dirs, it) } ?: emptySet()) +
            (m.ha?.let { RegionStore.installedKinds(dirs, it) } ?: emptySet())

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val text = context.assets.open(RegionCatalogue.ASSET_NAME).bufferedReader().use { it.readText() }
                catalogue.value = Loaded(RegionCatalogue.parsePacks(text), failed = false)
            } catch (_: Exception) {
                catalogue.value = Loaded(emptyList(), failed = true)
            }
        }
        // The Regions tab is open: ask the add-on once (cheap, off the main thread, never blocks the screen)
        checkHa(force = false)
        registerNetworkCallback()
        // The number of the badge is kept for the screens that open later
        viewModelScope.launch(Dispatchers.IO) {
            uiState.collect { state -> if (state.ha.reachable) haRepository.setUpdateCount(state.updateCount) }
        }
    }

    private fun ignoringBatteryOptimisation(): Boolean = try {
        context.getSystemService(android.os.PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) ?: true
    } catch (_: Exception) {
        true
    }

    // The notice is shown once: the answer (button or "Not now") is remembered
    fun answerBatteryNotice() {
        viewModelScope.launch { userPreferencesRepository.setRegionsBatteryNoticeDone(true) }
    }

    // Probes the add-on again (button "Check now")
    fun checkNow() = haSync.checkNow()

    // Newer charger databases that wait for the button (null = none), and the state of their download
    val chargerUpdate: StateFlow<ResourcePending?> = userPreferencesRepository.resourcesPendingFlow
        .map { ResourcePending.decode(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val chargerDownload: StateFlow<ResourceDownloadState> = haSync.resourceDownload

    fun downloadChargers() = haSync.downloadResources()

    private fun checkHa(force: Boolean) {
        viewModelScope.launch { haSync.run(force) }
    }

    // A change of the default network (Wi-Fi joined or lost) probes again. The first call, made when the callback is
    // registered, is skipped: the screen has just probed
    private fun registerNetworkCallback() {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        val first = AtomicBoolean(true)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!first.getAndSet(false)) checkHa(force = true)
            }

            override fun onLost(network: Network) {
                first.set(false)
            }
        }
        runCatching { manager.registerDefaultNetworkCallback(callback) }.onSuccess { networkCallback = callback }
    }

    override fun onCleared() {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        networkCallback?.let { runCatching { manager?.unregisterNetworkCallback(it) } }
        networkCallback = null
    }

    // Saves the address when it is empty or an http:// / https:// address. False: the text is not saved
    fun saveServerUrl(text: String): Boolean {
        val normalized = MapServerUrl.normalize(text) ?: return false
        viewModelScope.launch { userPreferencesRepository.setMapServerUrl(normalized) }
        return true
    }

    // Also used for an update: the worker decides the source and which installed files are outdated
    fun download(region: RegionPack) {
        // One region installs at a time: another request is queued behind the running one (the lane starts it)
        holder.clear(region.id)
        // A manual retry ends the backoff of an owner-requested install and the user's earlier delete or cancel
        haRepository.clearFailure(region.id)
        haRepository.clearDeclined(region.id)
        haRepository.resetAttempts(region.id)
        // The button approves this version: an interrupted or failed download goes on by itself
        haRepository.status.value.packs.firstOrNull { it.id == region.id }
            ?.let { haRepository.approve(region.id, RequestRevision.updateKey(it)) }
        viewModelScope.launch {
            val mobile = userPreferencesRepository.mapsMobileDataFlow.first()
            RegionDownloadScheduler.enqueue(context, region.id, mobile)
        }
    }

    // From the screen; the partial files stay for the next try. Cancelling a download the owner requested wins until
    // the request changes
    fun cancel(region: RegionPack) {
        requestedPack(region.id)?.let { haRepository.setDeclined(region.id, RequestRevision.key(it)) }
        haRepository.clearDownloadIntent(region.id)
        RegionDownloadScheduler.cancel(context, region.id)
    }

    fun setHaMobile(enabled: Boolean) {
        viewModelScope.launch {
            userPreferencesRepository.setHaRegionsMobile(enabled)
            // Queued owner-requested downloads get the new network rule
            for (item in uiState.value.items) {
                if (item.requested && item.download is RegionDlState.Waiting) {
                    RegionDownloadScheduler.enqueue(context, item.region.id, enabled, replace = true, owner = true)
                }
            }
            haSync.requestReport()
        }
    }

    // Saved when the field loses focus (empty = the device model); the add-on learns it with the next report
    fun setDeviceName(name: String) {
        viewModelScope.launch {
            userPreferencesRepository.setHaDeviceName(name)
            haSync.requestReport()
        }
    }

    fun setMobileData(enabled: Boolean) {
        viewModelScope.launch {
            userPreferencesRepository.setMapsMobileData(enabled)
            // Downloads that wait for the network get the new rule
            for (item in uiState.value.items) {
                if (item.download is RegionDlState.Waiting && !item.requested) {
                    RegionDownloadScheduler.enqueue(context, item.region.id, enabled, replace = true)
                }
            }
        }
    }

    // Deletes the files of the region that no other installed region needs (a routing archive shared by a group stays
    // while another region of the group is installed or wanted). Runs off the main thread, under the file locks
    fun delete(region: RegionPack) {
        val item = uiState.value.items.firstOrNull { it.region.id == region.id }
        if (RegionDlRules.isActive(item?.download ?: RegionDlState.Idle)) return
        holder.clear(region.id)
        haRepository.clearDownloadIntent(region.id)
        // The user's delete wins over the owner's install flag until the request changes
        requestedPack(region.id)?.let { haRepository.setDeclined(region.id, RequestRevision.key(it)) }
        val packs = item?.allPacks ?: listOf(region)
        val others = uiState.value.items
        viewModelScope.launch(Dispatchers.IO) {
            val dirs = RegionStore.dirs(context)
            val holders = holdersOfItems(dirs, others)
            val keep = HaAutoInstallPolicy.keepFile(region.id, holders)
            val known = others.map { it.region.id }.toSet()
            val unknown = haRepository.installedIds().any { it != region.id && it !in known }
            val group = RegionRemoval.groupEntries(dirs, region.id, packs, holders, unknown)
            val files = packs.flatMap { p -> p.files.filter { !keep(it) }.map { java.io.File(dirs(it.kind), it.name) } } +
                group.map { java.io.File(dirs(RegionFileKind.ROUTING), it.first) }.distinct()
            FileLocks.withLocks(files) {
                for (file in files) RegionDownloader.awaitTransfersStopped(file.parentFile ?: file, file.name)
                for (pack in packs) RegionStore.deletePack(dirs, pack, keep)
                RegionRemoval.deleteGroupEntries(RegionRemoval.groupEntries(dirs, region.id, packs, holders, unknown))
            }
            haRepository.forgetInstalled(region.id)
            haRepository.resetAttempts(region.id)
            haSync.requestReport()
        }
    }

    private fun holdersOfItems(dirs: KindDirs, items: List<RegionItem>): List<FileReferences.Holder> =
        items.flatMap { item ->
            val recorded = haRepository.installed(item.region.id) != null
            val busy = RegionDlRules.isActive(item.download)
            item.allPacks.map { FileReferences.Holder(it, RegionStore.installedKinds(dirs, it), recorded, busy) }
        }
}
