package com.smsoft.carnavigationhelper.data.maps

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.util.Log
import android.os.SystemClock
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.transfer.AndroidTransferSignals
import com.smsoft.carnavigationhelper.data.transfer.TransferHub
import com.smsoft.carnavigationhelper.data.transfer.TransferLocks
import com.smsoft.carnavigationhelper.data.transfer.TransferLog
import com.smsoft.carnavigationhelper.data.transfer.TransferPhase
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

// Hilt entry point, so the worker can use the singletons without a Hilt worker factory
@EntryPoint
@InstallIn(SingletonComponent::class)
interface RegionDownloadEntryPoint {
    fun regionDownloadHolder(): RegionDownloadHolder
    fun userPreferencesRepository(): UserPreferencesRepository
    fun haRegionsRepository(): HaRegionsRepository
    fun haRegionsSync(): HaRegionsSync
}

// One unique work per region. Network rule: Wi-Fi (unmetered) unless the user allowed mobile data. A lost connection
// or a server error is retried with exponential backoff; the partial files are kept and resumed
object RegionDownloadScheduler {
    private const val TAG_ALL = "region_download"
    private const val TAG_PREFIX = "region_download:"
    private const val TAG_OWNER = "region_download_owner"
    private const val BACKOFF_SECONDS = 30L

    internal const val KEY_REGION_ID = "region_id"
    internal const val KEY_OWNER = "owner_requested"

    fun workName(regionId: String) = "region_download_$regionId"

    // Regions whose queued work was replaced by the app itself (a new network rule, a resume): the old run that is
    // stopped by that is not a cancel by the user and must not set the "declined" override
    internal val replacing: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private val lane = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // One install lane: the request goes into the persistent queue (a region that is queued keeps its place) and the
    // lane starts the first region when nothing else downloads. replace = true gives a download that is already there
    // the current network rule (the setting changed)
    fun enqueue(
        context: Context,
        regionId: String,
        mobileDataAllowed: Boolean,
        replace: Boolean = false,
        owner: Boolean = false,
        // The owner's installOrder (0 = none): the queue follows it
        order: Int = 0,
    ) {
        val app = context.applicationContext
        val entry = QueueEntry(regionId, mobileDataAllowed, owner, order)
        RegionQueueStore.update(app) { RegionQueue.request(it, entry) }
        scope.launch {
            lane.withLock {
                if (replace && hasWork(app, regionId)) startWork(app, entry, replace = true)
                pumpLocked(app, exclude = null)
            }
        }
    }

    // A cancel is final for this region only: it leaves the queue (running, waiting or in a retry backoff), its work
    // is cancelled, and the next region of the queue starts. Complete files and partial files stay
    fun cancel(context: Context, regionId: String) {
        val app = context.applicationContext
        RegionQueueStore.update(app) { RegionQueue.remove(it, regionId) }
        WorkManager.getInstance(app).cancelUniqueWork(workName(regionId))
        scope.launch { lane.withLock { pumpLocked(app, exclude = regionId) } }
    }

    // After a start of the app or the network came back: the queue goes on (the first region has no work yet, or its
    // work was lost)
    fun restore(context: Context) {
        val app = context.applicationContext
        if (RegionQueueStore.load(app).isEmpty()) return
        scope.launch { lane.withLock { pumpLocked(app, exclude = null) } }
    }

    // The running region is done, failed for good or was cancelled by the user: it leaves the queue, the next starts
    internal suspend fun finished(context: Context, regionId: String) {
        val app = context.applicationContext
        RegionQueueStore.update(app) { RegionQueue.remove(it, regionId) }
        lane.withLock { pumpLocked(app, exclude = regionId) }
    }

    // The running region failed for a reason that may pass and others wait: it goes to the end, the next starts.
    // False: nobody else waits, the caller retries itself
    internal suspend fun handOver(context: Context, regionId: String): Boolean {
        val app = context.applicationContext
        return lane.withLock {
            if (RegionQueueStore.load(app).none { it.id != regionId }) return@withLock false
            RegionQueueStore.update(app) { RegionQueue.rotate(it, regionId) }
            pumpLocked(app, exclude = regionId)
            true
        }
    }

    // Regions with a work that is running or queued (a retry backoff included)
    private suspend fun activeWork(context: Context, exclude: String?): Pair<Set<String>, Set<String>> {
        val infos = WorkManager.getInstance(context).getWorkInfosByTagFlow(TAG_ALL).first().filter {
            it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.BLOCKED
        }
        fun idOf(info: WorkInfo) = info.tags.firstOrNull { it.startsWith(TAG_PREFIX) }?.removePrefix(TAG_PREFIX)
        val active = infos.mapNotNull { idOf(it) }.filter { it != exclude }.toSet()
        val now = System.currentTimeMillis()
        val backoff = infos.filter {
            it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount > 0 && it.nextScheduleTimeMillis > now + 5_000L
        }.mapNotNull { idOf(it) }.filter { it != exclude }.toSet()
        return active to backoff
    }

    private suspend fun hasWork(context: Context, regionId: String): Boolean = activeWork(context, null).first.contains(regionId)

    // Must run under the lane lock
    private suspend fun pumpLocked(context: Context, exclude: String?) {
        val queue = RegionQueueStore.load(context)
        if (queue.isEmpty()) return
        val (active, backoff) = activeWork(context, exclude)
        val plan = RegionQueue.plan(queue, active, backoff)
        for (id in plan.demote) {
            // Waits for a retry delay while others wait: it goes to the end of the queue and its work is dropped
            replacing.add(id)
            WorkManager.getInstance(context).cancelUniqueWork(workName(id))
            RegionQueueStore.update(context) { RegionQueue.rotate(it, id) }
        }
        plan.start?.let { startWork(context, it, replace = false) }
    }

    private fun startWork(context: Context, entry: QueueEntry, replace: Boolean) {
        val regionId = entry.id
        // The "Update from USB" import takes the install slot like a region (no network needed)
        if (regionId == com.smsoft.carnavigationhelper.data.usb.UsbImport.QUEUE_ID) {
            com.smsoft.carnavigationhelper.data.usb.UsbImportScheduler.startWork(context, replace)
            return
        }
        val owner = entry.owner
        val requirement = if (owner) RegionDlRules.ownerRequirement(entry.mobile) else RegionDlRules.requirement(entry.mobile)
        val networkType = when (requirement) {
            NetworkRequirement.UNMETERED -> NetworkType.UNMETERED
            NetworkRequirement.ANY -> NetworkType.CONNECTED
            // validated and not roaming (a metered hotspot is fine)
            NetworkRequirement.NOT_ROAMING -> NetworkType.NOT_ROAMING
        }
        val builder = OneTimeWorkRequestBuilder<RegionDownloadWorker>()
            .setInputData(Data.Builder().putString(KEY_REGION_ID, regionId).putBoolean(KEY_OWNER, owner).build())
            .setConstraints(Constraints.Builder().setRequiredNetworkType(networkType).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag(TAG_ALL)
            .addTag(TAG_PREFIX + regionId)
        if (owner) builder.addTag(TAG_OWNER)
        // A request that starts in the background (the periodic check) gets foreground rights from the expedited slot;
        // without quota it runs as a normal job and the foreground service type of the worker still applies
        if (owner) builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        if (replace) replacing.add(regionId)
        WorkManager.getInstance(context).enqueueUniqueWork(
            workName(regionId),
            if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            builder.build(),
        )
    }

    // Regions whose work is queued and waits for a WorkManager backoff (a retry far in the future): the caller queues
    // them again at once when the network is back or the app starts. A work that waits for its constraint is not listed
    suspend fun inBackoff(context: Context): Set<String> {
        val now = System.currentTimeMillis()
        return WorkManager.getInstance(context).getWorkInfosByTagFlow(TAG_ALL).first().filter { info ->
            info.state == WorkInfo.State.ENQUEUED && info.runAttemptCount > 0 && info.nextScheduleTimeMillis > now + 5_000L
        }.mapNotNull { info -> info.tags.firstOrNull { it.startsWith(TAG_PREFIX) }?.removePrefix(TAG_PREFIX) }.toSet()
    }

    // Regions with queued or running work that was started for an owner-requested install
    suspend fun ownerWork(context: Context): Set<String> =
        WorkManager.getInstance(context).getWorkInfosByTagFlow(TAG_OWNER).first().filter { info ->
            info.state == WorkInfo.State.ENQUEUED || info.state == WorkInfo.State.RUNNING || info.state == WorkInfo.State.BLOCKED
        }.mapNotNull { info -> info.tags.firstOrNull { it.startsWith(TAG_PREFIX) }?.removePrefix(TAG_PREFIX) }.toSet() +
            RegionQueueStore.load(context).filter { it.owner }.map { it.id }

    // Region id -> phase of its work, for the regions that have unfinished work
    fun phases(context: Context): Flow<Map<String, WorkPhase>> =
        WorkManager.getInstance(context).getWorkInfosByTagFlow(TAG_ALL).map { infos ->
            val result = HashMap<String, WorkPhase>()
            for (info in infos) {
                val id = info.tags.firstOrNull { it.startsWith(TAG_PREFIX) }?.removePrefix(TAG_PREFIX) ?: continue
                val phase = when (info.state) {
                    WorkInfo.State.RUNNING -> WorkPhase.RUNNING
                    WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> WorkPhase.QUEUED
                    else -> WorkPhase.NONE
                }
                if (phase.ordinal > (result[id] ?: WorkPhase.NONE).ordinal) result[id] = phase
            }
            result
        }
}

// Plain-text message of an error (notifications and the screen)
fun regionErrorMessage(context: Context, error: RegionDownloadError): String = when (error) {
    RegionDownloadError.InvalidServerUrl -> context.getString(R.string.maps_error_server)
    is RegionDownloadError.NotEnoughSpace ->
        context.getString(R.string.maps_error_space, (error.neededBytes + 1024 * 1024 - 1) / (1024 * 1024))
    is RegionDownloadError.Http -> context.getString(R.string.maps_error_http, error.code)
    RegionDownloadError.Network -> context.getString(R.string.maps_error_network)
    RegionDownloadError.SizeMismatch -> context.getString(R.string.maps_error_size)
    RegionDownloadError.HashMismatch -> context.getString(R.string.maps_error_hash)
    RegionDownloadError.Storage -> context.getString(R.string.maps_error_storage)
}

// Downloads the missing files of one pack as a dataSync foreground service, so it goes on with the screen off or
// the app in the background. Android 15 limits dataSync to about 6 hours a day; WorkManager then stops the worker
// and queues it again, and the partial files are resumed
class RegionDownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val entry = EntryPointAccessors.fromApplication(applicationContext, RegionDownloadEntryPoint::class.java)
    private val holder = entry.regionDownloadHolder()
    private val regionId = inputData.getString(RegionDownloadScheduler.KEY_REGION_ID).orEmpty()
    private var regionName = ""
    private var percent = 0
    private var verifying = false
    private val owner = inputData.getBoolean(RegionDownloadScheduler.KEY_OWNER, false)
    // Catalogue version of the add-on this run is for (the failure backoff of owner-requested installs counts per version)
    private var packVersion = ""
    // The key of the install request this run is for (for the "user cancelled" override)
    private var requestKey: String? = null

    override suspend fun doWork(): ListenableWorker.Result {
        RegionDownloadScheduler.replacing.remove(regionId)
        // The interrupted notice of an earlier run is outdated now
        runCatching { NotificationManagerCompat.from(applicationContext).cancel(RegionNotificationIds.result(regionId)) }
        // The lane lets one region download at a time (RegionDownloadScheduler), the others are queued without a work
        holder.set(regionId, RegionDlState.Waiting(needsUnmetered = !mobileFlag()))
        // The request this run is for, from the stored catalogue (no network needed): a cancel while the run still waits
        // for the network must be remembered too
        entry.haRegionsRepository().status.value.packs.firstOrNull { it.id == regionId }?.let { stored ->
            packVersion = RequestRevision.retryKey(stored)
            requestKey = stored.takeIf { it.install && !it.remove }?.let { RequestRevision.key(it) }
        }
        val result = try {
            downloadLocked()
        } catch (e: CancellationException) {
            // The user cancelled (screen button or the notification), in any state of the run: the cancel wins until the
            // request changes. A stop by the system, or a replace by the app itself, is not a cancel. Not only for
            // owner-requested downloads: a request of the owner exists for the region whoever started this run
            if (cancelledByApp() && regionId !in RegionDownloadScheduler.replacing) {
                val key = requestKey
                if (key != null) entry.haRegionsRepository().setDeclined(regionId, key)
                entry.haRegionsRepository().clearDownloadIntent(regionId)
                // The cancel button of the notification does not pass the scheduler: the region leaves the queue here
                withContext(NonCancellable) { RegionDownloadScheduler.finished(applicationContext, regionId) }
            }
            throw e
        }
        // Done, or failed for good: the region leaves the queue and the next one starts. A retry keeps its place (or
        // was handed over to the end of the queue)
        if (!staysQueued) RegionDownloadScheduler.finished(applicationContext, regionId)
        return result
    }

    // The run ends with a retry: the region stays in the queue
    private var staysQueued = false

    private suspend fun downloadLocked(): ListenableWorker.Result {
        val prefs = entry.userPreferencesRepository()
        val haRepo = entry.haRegionsRepository()
        val builtIn = withContext(Dispatchers.IO) { loadPack() }
        // The add-on is asked again now: its files win while it is reachable, else the built-in address is used
        val haUrl = prefs.syncUrlFlow.first()
        val haToken = prefs.syncTokenFlow.first()
        val haConfigured = HaConfig.isConfigured(haUrl, haToken)
        val haStatus = if (haConfigured) haRepo.check(force = true) else HaStatus()
        val haPack = haStatus.packs.firstOrNull { it.id == regionId }
        // The failure backoff counts per catalogue version and install request
        packVersion = haPack?.let { RequestRevision.retryKey(it) }.orEmpty()
        requestKey = haPack?.takeIf { it.install }?.let { RequestRevision.key(it) }
        val choice = RegionTargetRules.choose(
            builtIn = builtIn,
            ha = haStatus.packs.firstOrNull { it.id == regionId },
            haReachable = haStatus.reachable,
            haConfigured = haConfigured,
            haBase = HaConfig.base(haUrl),
            haToken = haToken,
            mapServerUrl = prefs.mapServerUrlFlow.first(),
        )
        val target = (choice as? TargetChoice.Use)?.target
        if (target == null) {
            val error = if (choice == TargetChoice.WaitForHomeAssistant) RegionDownloadError.Network else RegionDownloadError.Storage
            return finishFailed(error, progressed = false, bytesDone = 0L, totalBytes = 0L)
        }
        val pack = target.pack
        val serverUrl = target.baseUrl
        regionName = pack.name
        val dirs = RegionStore.dirs(applicationContext)
        runInForeground()
        val wakeLock = acquireWakeLock()
        val wifiLock = acquireWifiLock()
        try {
            var pass = 0
            while (true) {
                val installed = RegionStore.installedKinds(dirs, pack)
                val stale = RegionMerge.staleKinds(
                    pack, installed, haRepo.installed(regionId), builtIn, RegionStore.routingDisk(dirs, pack),
                )
                val startBytes = bytesHere(pack, dirs, stale)
                holder.set(regionId, RegionDlState.Downloading(startBytes, pack.totalBytes))
                TransferLog.install(applicationContext.getExternalFilesDir(null) ?: applicationContext.filesDir)
                TransferHub.regions.begin(
                    TransferPhase.COPYING,
                    filesTotal = pack.files.size - installed.size,
                    bytesTotal = pack.totalBytes,
                    baseBytes = startBytes,
                )
                val eta = EtaEstimator()
                var failure: RegionDownloadError? = null
                var done = false
                var finished = 0
                val uiThrottle = UpdateThrottle(250)
                val notificationThrottle = UpdateThrottle(1_000)
                try {
                    RegionPackDownloader(
                        dirs,
                        // The small files run beside the big one; the engine shares the stream budget between them
                        concurrentFiles = 3,
                        signals = AndroidTransferSignals(applicationContext),
                    ).download(
                        pack, serverUrl, target.headers, stale,
                        onInstalled = { file ->
                            finished++
                            haRepo.recordInstalled(regionId, pack.version, file.kind, file.sha256)
                        },
                    ).collect { event ->
                        when (event) {
                            is PackDownloadState.Progress -> {
                                val now = System.currentTimeMillis()
                                val seconds = eta.update(now, event.bytesDone, event.totalBytes)
                                if (uiThrottle.allow(now)) {
                                    holder.set(regionId, RegionDlState.Downloading(event.bytesDone, event.totalBytes, etaSeconds = seconds, bytesPerSecond = eta.bytesPerSecond))
                                }
                                percent = RegionDlRules.percent(RegionDlState.Downloading(event.bytesDone, event.totalBytes))
                                if (notificationThrottle.allow(now)) {
                                    runInForeground()
                                    refreshWakeLock(wakeLock)
                                }
                            }
                            is PackDownloadState.Verifying -> {
                                holder.onEvent(regionId, event)
                                verifying = true
                                runInForeground()
                                // Hashing and unpacking send no progress: start them with a full wake lock
                                lastWakeRefresh = 0L
                                refreshWakeLock(wakeLock)
                            }
                            PackDownloadState.Done -> done = true
                            is PackDownloadState.Failed -> failure = event.error
                        }
                    }
                } catch (e: CancellationException) {
                    // Cancel (screen, notification), a lost connection or the system: the partial files stay. A stop is
                    // never a failure; when the run moved the pack forward the counters start again
                    val end = bytesHere(pack, dirs, stale)
                    TransferHub.regions.end(TransferPhase.STOPPED)
                    if (RegionAttemptRules.progressed(startBytes, end, finished)) forgetFailures(haRepo)
                    holder.onCancelled(regionId)
                    // (the "declined" mark for a cancel by the user is set by doWork)
                    throw e
                }
                val error = failure
                TransferHub.regions.end(if (done) TransferPhase.DONE else TransferPhase.FAILED)
                if (done) {
                    // Files that were already in place are the catalogue's too (the stale ones were replaced above)
                    for (file in pack.files) haRepo.recordInstalled(regionId, pack.version, file.kind, file.sha256)
                    haRepo.clearFailure(regionId)
                    haRepo.resetAttempts(regionId)
                    haRepo.clearDownloadIntent(regionId)
                    holder.onEvent(regionId, PackDownloadState.Done)
                    notifyResult(failed = null)
                    return ListenableWorker.Result.success()
                }
                if (error == null) return ListenableWorker.Result.success()
                val end = bytesHere(pack, dirs, stale)
                val progressed = RegionAttemptRules.progressed(startBytes, end, finished)
                if (progressed && RegionDlRules.isRetryable(error)) forgetFailures(haRepo)
                if (RegionAttemptRules.continueInProcess(error, progressed, networkUp(), pass)) {
                    // The connection was lost but bytes came in: a fresh connection goes on from the partial file after
                    // a short pause, without the WorkManager backoff and without leaving the foreground service
                    pass++
                    holder.set(regionId, RegionDlState.Waiting(!mobileFlag(), interrupted = true, bytesDone = end, totalBytes = pack.totalBytes))
                    delay(RegionAttemptRules.PASS_DELAY_MS)
                    continue
                }
                return finishFailed(error, progressed, end, pack.totalBytes)
            }
        } finally {
            withContext(NonCancellable) {
                runCatching {
                    if (wakeLock?.isHeld == true) {
                        wakeLock.release()
                        Log.i(LOG_TAG, "wake lock released for $regionId")
                    }
                }
                runCatching {
                    if (wifiLock?.isHeld == true) {
                        wifiLock.release()
                        Log.i(LOG_TAG, "wifi lock released for $regionId")
                    }
                }
            }
        }
    }

    // The run moved the pack forward: the failed attempts and the owner failure record start again from zero
    private fun forgetFailures(haRepo: HaRegionsRepository) {
        haRepo.resetAttempts(regionId)
        haRepo.clearFailure(regionId)
    }

    private suspend fun mobileFlag(): Boolean {
        val prefs = entry.userPreferencesRepository()
        return if (owner) prefs.haRegionsMobileFlow.first() else prefs.mapsMobileDataFlow.first()
    }

    // Bytes of the pack on the disk: finished files and the partial files of the missing ones
    private fun bytesHere(pack: RegionPack, dirs: KindDirs, stale: Set<RegionFileKind>): Long =
        (pack.totalBytes - RegionPackDownloader.remainingBytes(pack, dirs, stale)).coerceAtLeast(0L)

    private fun networkUp(): Boolean = try {
        val manager = applicationContext.getSystemService(ConnectivityManager::class.java)
        val caps = manager?.getNetworkCapabilities(manager.activeNetwork)
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (_: Exception) {
        true
    }

    // The CPU stays on while the transfer runs (the foreground service alone does not hold it when the screen is off).
    // A timeout makes sure it is never held for ever; the progress renews it. Nothing keeps the car awake
    private fun acquireWakeLock(): PowerManager.WakeLock? = try {
        applicationContext.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "carnavigationhelper:region_download")
            ?.also {
                it.setReferenceCounted(false)
                it.acquire(WAKE_LOCK_MS)
                lastWakeRefresh = SystemClock.elapsedRealtime()
                Log.i(LOG_TAG, "wake lock acquired for $regionId (timeout ${WAKE_LOCK_MS / 1000} s)")
            }
    } catch (_: Exception) {
        null
    }

    private var lastWakeRefresh = 0L

    // The Wi-Fi radio stays at full speed while the transfer runs (it is released with the download); a missing
    // permission or a device without Wi-Fi only means no lock
    @Suppress("DEPRECATION")
    private fun acquireWifiLock(): WifiManager.WifiLock? = try {
        // LOW_LATENCY is honoured only with the screen on and the app in front; HIGH_PERF keeps the radio awake in the
        // background (and is the one that still works up to Android 13)
        val mode = TransferLocks.wifiMode(Build.VERSION.SDK_INT)
        applicationContext.getSystemService(WifiManager::class.java)
            ?.createWifiLock(mode, "carnavigationhelper:region_download")
            ?.also {
                it.setReferenceCounted(false)
                it.acquire()
                Log.i(LOG_TAG, "wifi lock acquired for $regionId")
            }
    } catch (_: Exception) {
        null
    }

    private fun refreshWakeLock(lock: PowerManager.WakeLock?) {
        if (lock == null) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastWakeRefresh < WAKE_LOCK_MS / 2) return
        lastWakeRefresh = now
        runCatching { lock.acquire(WAKE_LOCK_MS) }
    }

    private fun cancelledByApp(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && stopReason == WorkInfo.STOP_REASON_CANCELLED_BY_APP

    // Only runs without progress count as attempts: a run that moved bytes never does, and neither do a stop by the
    // system or a missing network (WorkManager's runAttemptCount also grows with every stop by the system). A lost
    // connection is an "interruption" that waits for the next network or app start, not for a failure backoff
    private suspend fun finishFailed(
        error: RegionDownloadError,
        progressed: Boolean,
        bytesDone: Long,
        totalBytes: Long,
    ): ListenableWorker.Result {
        val haRepo = entry.haRegionsRepository()
        val networkUp = networkUp()
        val before = haRepo.attempts(regionId)
        return if (RegionAttemptRules.decide(error, before, progressed, networkUp) == RetryDecision.RETRY) {
            if (RegionAttemptRules.attemptsAfter(before, error, progressed, networkUp) > before) haRepo.bumpAttempts(regionId)
            val interrupted = RegionAttemptRules.isInterruption(error)
            holder.set(regionId, RegionDlState.Waiting(!mobileFlag(), interrupted = interrupted, bytesDone = bytesDone, totalBytes = totalBytes))
            if (interrupted) notifyInterrupted()
            staysQueued = true
            // A server error while other regions wait: they get the lane, this one goes to the end of the queue
            if (RegionQueue.handsOver(error) && RegionDownloadScheduler.handOver(applicationContext, regionId)) {
                ListenableWorker.Result.success()
            } else {
                ListenableWorker.Result.retry()
            }
        } else {
            haRepo.resetAttempts(regionId)
            holder.onEvent(regionId, PackDownloadState.Failed(null, error))
            // Owner-requested installs: a server error waits for the backoff (15 min, 1 h, 6 h), then for a new version
            // or a new request (a new installRevision unblocks it). A lost connection records nothing: the next network
            // or app start queues the install again at once
            if (owner && RegionAttemptRules.recordsOwnerBackoff(error)) haRepo.recordFailure(regionId, packVersion, ReportMessages.error(error))
            notifyResult(failed = regionErrorMessage(applicationContext, error))
            ListenableWorker.Result.failure()
        }
    }

    private fun loadPack(): RegionPack? = try {
        val text = applicationContext.assets.open(RegionCatalogue.ASSET_NAME).bufferedReader().use { it.readText() }
        RegionCatalogue.parsePacks(text).firstOrNull { it.id == regionId }
    } catch (_: Exception) {
        null
    }

    // Android 12+ may refuse a foreground start from the background (the work then runs as a normal job)
    private suspend fun runInForeground() {
        try {
            setForeground(getForegroundInfo())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        ensureChannel(applicationContext)
        val ctx = applicationContext
        val open = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.let {
            PendingIntent.getActivity(ctx, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setContentTitle(ctx.getString(R.string.maps_dl_notif_title, regionName.ifEmpty { regionId }))
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                ctx.getString(R.string.maps_dl_notif_cancel),
                WorkManager.getInstance(ctx).createCancelPendingIntent(id),
            )
        if (verifying) {
            builder.setContentText(ctx.getString(R.string.maps_verifying)).setProgress(0, 0, true)
        } else {
            builder.setContentText(ctx.getString(R.string.maps_downloading, percent)).setProgress(100, percent, false)
        }
        // The others that wait in the queue
        val more = (RegionQueueStore.load(ctx).size - 1).coerceAtLeast(0)
        if (more > 0) builder.setSubText(ctx.getString(R.string.maps_dl_notif_more, more))
        val notificationId = RegionNotificationIds.running(regionId)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notificationId, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notificationId, builder.build())
        }
    }

    // A quiet notice instead of an error: the connection was lost and the work is queued, it goes on by itself
    private fun notifyInterrupted() {
        val ctx = applicationContext
        ensureChannel(ctx)
        val name = regionName.ifEmpty { regionId }
        val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(ctx.getString(R.string.maps_dl_notif_interrupted, name))
            .setContentText(ctx.getString(R.string.maps_dl_interrupted))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.let {
            builder.setContentIntent(PendingIntent.getActivity(ctx, 0, it, PendingIntent.FLAG_IMMUTABLE))
        }
        runCatching { NotificationManagerCompat.from(ctx).notify(RegionNotificationIds.result(regionId), builder.build()) }
    }

    // A quiet result notification (the foreground one is removed when the work ends)
    private fun notifyResult(failed: String?) {
        val ctx = applicationContext
        ensureChannel(ctx)
        val name = regionName.ifEmpty { regionId }
        val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(
                if (failed == null) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_sys_warning
            )
            .setContentTitle(
                if (failed == null) ctx.getString(R.string.maps_dl_notif_done, name)
                else ctx.getString(R.string.maps_dl_notif_failed, name)
            )
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (failed != null) builder.setContentText(failed).setStyle(NotificationCompat.BigTextStyle().bigText(failed))
        ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.let {
            builder.setContentIntent(PendingIntent.getActivity(ctx, 0, it, PendingIntent.FLAG_IMMUTABLE))
        }
        // Notifications switched off for the app: the screen still shows the result
        runCatching {
            NotificationManagerCompat.from(ctx)
                .notify(RegionNotificationIds.result(regionId), builder.build())
        }
    }

    companion object {
        private const val CHANNEL_ID = "region_download"
        private const val WAKE_LOCK_MS = 10 * 60 * 1000L
        private const val LOG_TAG = "RegionInstall"

        private fun ensureChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        context.getString(R.string.maps_dl_notif_channel),
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
    }
}
