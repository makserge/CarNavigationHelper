package com.smsoft.carnavigationhelper.data.usb

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.maps.HaRegionsRepository
import com.smsoft.carnavigationhelper.data.maps.HaRegionsSync
import com.smsoft.carnavigationhelper.data.maps.RegionDownloadScheduler
import com.smsoft.carnavigationhelper.data.maps.RegionFileKind
import com.smsoft.carnavigationhelper.data.maps.RegionStore
import com.smsoft.carnavigationhelper.data.maps.RegionUpdates
import com.smsoft.carnavigationhelper.nav.ev.data.ChargerStore
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

// Application-wide live state of the import (the worker writes it, the screen observes it)
@Singleton
class UsbImportHolder @Inject constructor() {
    private val _state = MutableStateFlow(UsbImportUi())
    val state: StateFlow<UsbImportUi> = _state.asStateFlow()

    fun set(state: UsbImportUi) {
        _state.value = state
    }

    fun update(change: (UsbImportUi) -> UsbImportUi) {
        _state.update(change)
    }
}

// The import the user asked for: the pack folder and the items (keys). Kept on the device so a restart of the app or a
// stop by the system continues it; the manifest is read and checked again by the worker, nothing else is stored
data class UsbImportRequest(val packPath: String, val keys: List<String>)

object UsbRequestStore {
    private const val PREFS = "usb_import"
    private const val KEY_PATH = "pack_path"
    private const val KEY_ITEMS = "items"

    fun save(context: Context, request: UsbImportRequest) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PATH, request.packPath).putString(KEY_ITEMS, request.keys.joinToString(",")).apply()
    }

    fun load(context: Context): UsbImportRequest? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val path = prefs.getString(KEY_PATH, null)?.takeIf { it.isNotBlank() } ?: return null
        val keys = prefs.getString(KEY_ITEMS, "").orEmpty().split(',').filter { it.isNotBlank() }
        return if (keys.isEmpty()) null else UsbImportRequest(path, keys)
    }

    fun clear(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }
}

// The folder of each kind: the folders of the normal installs
object UsbDirs {
    fun of(context: Context): (UsbKind) -> File = { kind ->
        kind.regionKind?.let { RegionStore.dirFor(context, it) } ?: ChargerStore.dir(context)
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface UsbImportEntryPoint {
    fun usbImportHolder(): UsbImportHolder
    fun haRegionsRepository(): HaRegionsRepository
    fun haRegionsSync(): HaRegionsSync
    fun usbWatcher(): UsbWatcher
}

// The import takes the single install slot: it is an entry of the install queue (RegionQueue) like a region, so it never
// runs together with a region download, and a region that is requested meanwhile waits for it
object UsbImportScheduler {
    private const val TAG_ALL = "region_download"
    private const val TAG_PREFIX = "region_download:"
    private const val BACKOFF_SECONDS = 30L

    // Called by the install lane (RegionDownloadScheduler) when the import is the first of the queue
    fun startWork(context: Context, replace: Boolean) {
        val request = OneTimeWorkRequestBuilder<UsbImportWorker>()
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag(TAG_ALL)
            .addTag(TAG_PREFIX + UsbImport.QUEUE_ID)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            RegionDownloadScheduler.workName(UsbImport.QUEUE_ID),
            if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            request,
        )
    }

    fun start(context: Context, holder: UsbImportHolder, request: UsbImportRequest) {
        val app = context.applicationContext
        UsbRequestStore.save(app, request)
        holder.set(UsbImportUi(UsbPhase.QUEUED, keys = request.keys.toSet()))
        RegionDownloadScheduler.enqueue(app, UsbImport.QUEUE_ID, mobileDataAllowed = false)
    }

    // At the start of the process: an import of an earlier run is not continued without a new confirmation
    fun dropLeftover(context: Context) {
        val app = context.applicationContext
        UsbRequestStore.clear(app)
        RegionDownloadScheduler.cancel(app, UsbImport.QUEUE_ID)
    }

    // The user cancels: running, or waiting behind a region download. The partial files stay for the next import
    fun cancel(context: Context, holder: UsbImportHolder) {
        val app = context.applicationContext
        UsbRequestStore.clear(app)
        RegionDownloadScheduler.cancel(app, UsbImport.QUEUE_ID)
        holder.update { if (it.active) it.copy(phase = UsbPhase.CANCELLED, progress = null, queuePosition = 0) else it }
    }
}

// Copies the chosen items of the pack from the stick as a dataSync foreground service (like the region downloads), with a
// wake lock, so it goes on with the screen off. Cancel and a stop by the system keep the partial files: the next run
// resumes them
class UsbImportWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val entry = EntryPointAccessors.fromApplication(applicationContext, UsbImportEntryPoint::class.java)
    private val holder = entry.usbImportHolder()
    private var percent = 0
    private var currentName = ""
    private var verifying = false
    private var lastWakeRefresh = 0L

    override suspend fun doWork(): ListenableWorker.Result {
        runCatching { NotificationManagerCompat.from(applicationContext).cancel(RESULT_ID) }
        val result = try {
            importLocked()
        } catch (e: CancellationException) {
            // A cancel by the user (screen or notification) ends the import; a stop by the system keeps it queued
            if (cancelledByApp()) {
                withContext(NonCancellable) {
                    UsbRequestStore.clear(applicationContext)
                    holder.update { it.copy(phase = UsbPhase.CANCELLED, progress = null, queuePosition = 0) }
                    RegionDownloadScheduler.finished(applicationContext, UsbImport.QUEUE_ID)
                }
            } else {
                holder.update { it.copy(phase = UsbPhase.QUEUED) }
            }
            throw e
        }
        RegionDownloadScheduler.finished(applicationContext, UsbImport.QUEUE_ID)
        return result
    }

    private fun fail(problem: UsbRunProblem): ListenableWorker.Result {
        UsbRequestStore.clear(applicationContext)
        holder.update { it.copy(phase = UsbPhase.FAILED, problem = problem, progress = null, queuePosition = 0) }
        notifyResult(applicationContext.getString(R.string.usb_notif_failed))
        return ListenableWorker.Result.failure()
    }

    private suspend fun importLocked(): ListenableWorker.Result {
        val ctx = applicationContext
        val request = UsbRequestStore.load(ctx) ?: return fail(UsbRunProblem.NO_PACK)
        val packDir = File(request.packPath)
        val manifest = when (val read = UsbPackFiles.read(packDir)) {
            is UsbPackFiles.ReadResult.Found -> read.manifest
            UsbPackFiles.ReadResult.NoPack, UsbPackFiles.ReadResult.Unreadable -> return fail(UsbRunProblem.NO_PACK)
            is UsbPackFiles.ReadResult.Bad -> return fail(UsbRunProblem.BAD_MANIFEST)
        }
        val keys = request.keys.toSet()
        // Only items the manifest really has (and passed the checks), in import order
        val items = manifest.items.filter { it.key in keys }.sortedWith(compareBy({ it.kind.ordinal }, { it.id }))
        if (items.isEmpty()) return fail(UsbRunProblem.BAD_MANIFEST)

        holder.set(UsbImportUi(UsbPhase.RUNNING, keys = items.map { it.key }.toSet()))
        runInForeground()
        val wakeLock = acquireWakeLock()
        try {
            val repo = entry.haRegionsRepository()
            val slowMs = debugSlowMs(packDir)
            val importer = if (slowMs > 0) {
                UsbImporter(dirs = UsbDirs.of(ctx), bufferSize = 64 * 1024, progressIntervalMs = 0L)
            } else {
                UsbImporter(dirs = UsbDirs.of(ctx))
            }
            var lastNotification = 0L
            val run = importer.import(packDir, items, object : UsbImporter.Listener {
                override fun onItemStart(index: Int, item: UsbItem) {
                    currentName = item.id
                    verifying = false
                }

                override fun onProgress(progress: UsbProgress) {
                    verifying = progress.verifying
                    percent = if (progress.totalBytes <= 0) 0 else (progress.totalBytesDone * 100 / progress.totalBytes).toInt().coerceIn(0, 100)
                    holder.update { it.copy(phase = UsbPhase.RUNNING, progress = progress) }
                    if (slowMs > 0) runCatching { Thread.sleep(slowMs) }
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastNotification >= 1_000L) {
                        lastNotification = now
                        refreshWakeLock(wakeLock)
                        runCatching { NotificationManagerCompat.from(ctx).notify(RUNNING_ID, buildNotification().build()) }
                    }
                }

                override fun onItemInstalled(item: UsbItem) {
                    record(repo, item)
                    holder.update { it.copy(results = it.results + (item.key to UsbItemResult.Installed)) }
                }

                override fun onItemFailed(item: UsbItem, error: UsbImportError) {
                    holder.update { it.copy(results = it.results + (item.key to UsbItemResult.Failed(error))) }
                }
            })
            return when (run) {
                UsbImporter.Run.Busy -> fail(UsbRunProblem.BUSY)
                is UsbImporter.Run.Done -> {
                    UsbRequestStore.clear(ctx)
                    holder.update { it.copy(phase = UsbPhase.FINISHED, progress = null, queuePosition = 0) }
                    afterImport(repo)
                    notifyResult(null)
                    ListenableWorker.Result.success()
                }
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                Log.i(LOG_TAG, "usb import ended")
            }
        }
    }

    // Debuggable builds only: a file "debug-slow-ms" in the pack folder (a number of milliseconds) slows the copy down, so
    // the progress of a test pack with tiny files can be looked at. A release build never reads it
    private fun debugSlowMs(packDir: File): Long {
        if (applicationContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return 0L
        return runCatching { File(packDir, "debug-slow-ms").readText().trim().toLong() }.getOrDefault(0L).coerceIn(0L, 2_000L)
    }

    // Updates the install records exactly as RegionDownloadWorker does for a downloaded file
    private fun record(repo: HaRegionsRepository, item: UsbItem) {
        val ctx = applicationContext
        val dirs = RegionStore.dirs(ctx)
        val packs = repo.status.value.packs + RegionUpdates.loadBuiltIn(ctx)
        val actions = UsbRecords.actions(
            item = item,
            packs = packs,
            hasRecord = { repo.installed(it) != null },
            hasOtherFiles = { pack -> RegionStore.installedKinds(dirs, pack).any { it != RegionFileKind.ROUTING } },
            oldVersion = { repo.installed(it)?.version },
        )
        for (a in actions) repo.recordInstalled(a.regionId, a.version, a.kind, a.sha256)
        if (item.kind == UsbKind.MAP || item.kind == UsbKind.PLACES) {
            repo.clearFailure(item.id)
            repo.resetAttempts(item.id)
        }
    }

    // The update badge of the Regions screen, the report to the add-on and the screen of the pack are refreshed
    private fun afterImport(repo: HaRegionsRepository) {
        val ctx = applicationContext
        runCatching { repo.setUpdateCount(RegionUpdates.countNow(ctx, RegionUpdates.loadBuiltIn(ctx), repo.status.value, repo)) }
        runCatching { entry.haRegionsSync().requestReport() }
        runCatching { entry.usbWatcher().refresh() }
        RegionStore.notifyChanged()
    }

    private fun cancelledByApp(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && stopReason == WorkInfo.STOP_REASON_CANCELLED_BY_APP

    // The CPU stays on while the copy runs (the foreground service alone does not hold it with the screen off)
    private fun acquireWakeLock(): PowerManager.WakeLock? = try {
        applicationContext.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "carnavigationhelper:usb_import")
            ?.also {
                it.setReferenceCounted(false)
                it.acquire(WAKE_LOCK_MS)
                lastWakeRefresh = SystemClock.elapsedRealtime()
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

    private suspend fun runInForeground() {
        try {
            setForeground(getForegroundInfo())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Android may refuse a foreground start from the background: the work then runs as a normal job
        }
    }

    private fun buildNotification(): NotificationCompat.Builder {
        val ctx = applicationContext
        ensureChannel(ctx)
        val open = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.let {
            PendingIntent.getActivity(ctx, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setContentTitle(ctx.getString(R.string.usb_notif_title))
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                ctx.getString(R.string.usb_cancel),
                WorkManager.getInstance(ctx).createCancelPendingIntent(id),
            )
        if (verifying) {
            builder.setContentText(ctx.getString(R.string.maps_verifying)).setProgress(0, 0, true)
        } else {
            builder.setContentText(ctx.getString(R.string.usb_notif_progress, currentName, percent)).setProgress(100, percent, false)
        }
        return builder
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = buildNotification().build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(RUNNING_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(RUNNING_ID, notification)
        }
    }

    private fun notifyResult(failed: String?) {
        val ctx = applicationContext
        ensureChannel(ctx)
        val results = holder.state.value.results
        val text = failed ?: ctx.getString(R.string.usb_notif_done, UsbImportRules.installedCount(results), UsbImportRules.failedCount(results))
        val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(if (failed == null) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_sys_warning)
            .setContentTitle(ctx.getString(R.string.usb_notif_title))
            .setContentText(text)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.let {
            builder.setContentIntent(PendingIntent.getActivity(ctx, 0, it, PendingIntent.FLAG_IMMUTABLE))
        }
        runCatching { NotificationManagerCompat.from(ctx).notify(RESULT_ID, builder.build()) }
    }

    companion object {
        private const val CHANNEL_ID = "usb_import"
        private const val RUNNING_ID = 4790
        private const val RESULT_ID = 4791
        private const val WAKE_LOCK_MS = 10 * 60 * 1000L
        private const val LOG_TAG = "UsbImport"

        private fun ensureChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, context.getString(R.string.usb_notif_channel), NotificationManager.IMPORTANCE_LOW),
                )
            }
        }
    }
}
