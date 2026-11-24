package com.smsoft.carnavigationhelper.debug

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.smsoft.carnavigationhelper.data.maps.RegionDlState
import com.smsoft.carnavigationhelper.data.maps.RegionDownloadHolder
import com.smsoft.carnavigationhelper.data.sync.SyncWorker
import com.smsoft.carnavigationhelper.data.transfer.TransferHub
import com.smsoft.carnavigationhelper.data.transfer.TransferPhase
import com.smsoft.carnavigationhelper.data.transfer.TransferTracker
import com.smsoft.carnavigationhelper.ui.sync.SyncKind
import com.smsoft.carnavigationhelper.ui.sync.SyncProgressNotification
import com.smsoft.carnavigationhelper.ui.sync.SyncProgressPreviewState
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@EntryPoint
@InstallIn(SingletonComponent::class)
interface SyncProgressDebugEntryPoint {
    fun regionDownloadHolder(): RegionDownloadHolder
}

/**
 * DEBUG BUILDS ONLY (src/debug). Plays a made-up transfer into the progress trackers, so the sync progress UI (the
 * block in the settings, the pill on the map, the notification) can be looked at without a server:
 *
 *   adb shell am broadcast -n com.smsoft.carnavigationhelper/.debug.SyncProgressDebugReceiver -e scenario copying
 *
 * Extras: scenario = listing | probing | copying | unknown | stalled | verifying | finishing | done | incomplete |
 * stopped | failed | clear; target = music (default) | regions; region = id of the region row that shows the made-up
 * download (target regions, default mittelfranken); reason = text shown with "failed" / "stopped"; notify = true also
 * posts the sync notification. It copies nothing and touches no file. "clear" ends everything it started.
 */
class SyncProgressDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        val scenario = intent.getStringExtra("scenario") ?: "copying"
        val regions = intent.getStringExtra("target") == "regions"
        Log.i("SyncProgressDebug", "scenario=$scenario target=${if (regions) "regions" else "music"}")
        Feeder.play(
            context.applicationContext,
            scenario,
            regions,
            intent.getStringExtra("region") ?: "mittelfranken",
            intent.getStringExtra("reason"),
            intent.getStringExtra("notify") == "true",
        )
    }

    /** Does nothing until it is cancelled: while it runs, the region row counts as downloading. */
    class IdleWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result {
            // A timer keeps the coroutine reachable: a bare awaitCancellation() is collected and the work fails
            while (true) delay(1_000)
        }
    }

    private object Feeder {
        private const val GB = 1024L * 1024 * 1024
        private const val MB = 1024L * 1024
        private const val NOTIFICATION_ID = 4799
        private const val WORK_NAME = "debug_sync_progress_region"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private var pump: Thread? = null
        private var notifier: Job? = null
        private var regionId: String? = null

        @Synchronized
        fun play(context: Context, scenario: String, regions: Boolean, region: String, reason: String?, notify: Boolean) {
            val tracker = if (regions) TransferHub.regions else TransferHub.music
            val kind = if (regions) SyncKind.REGIONS else SyncKind.MUSIC
            // Music: 300 files, 3.42 GB. Regions: the three files of one pack
            val total = if (regions) 358_631_981L else (3.42 * GB).toLong()
            val files = if (regions) 3 else 300
            val base = if (regions) 150 * MB else (1.44 * GB).toLong()
            val filesAtStart = if (regions) 1 else 118
            val rate = if (regions) 6.2 * MB else 8.6 * MB
            pump?.interrupt()
            pump = null
            notifier?.cancel()
            notifier = null
            val notifications = context.getSystemService(NotificationManager::class.java)
            notifications.cancel(NOTIFICATION_ID)
            SyncProgressPreviewState.reason.value = reason
            val holder = EntryPointAccessors.fromApplication(context, SyncProgressDebugEntryPoint::class.java).regionDownloadHolder()
            val work = WorkManager.getInstance(context)
            regionId?.let { holder.clear(it) }
            regionId = null
            work.cancelUniqueWork(WORK_NAME)
            if (notify) {
                SyncWorker.ensureChannel(context)
                notifier = scope.launch {
                    SyncProgressNotification.follow(context, SyncWorker.CHANNEL_ID, tracker.progress, kind) {
                        runCatching { notifications.notify(NOTIFICATION_ID, it) }
                    }
                }
            }
            val names = if (regions) {
                listOf("oberpfalz-mittelfranken-tiles.tar", "mittelfranken-places.sqlite")
            } else {
                listOf(
                    "Nils Frahm/All Melody/07 Human Range.flac",
                    "Nils Frahm/All Melody/08 Forever Changeless.flac",
                    "Podcasts/2026-11-20 Evening news.mp3",
                    "Bonobo/Fragments/03 Rosewood.mp3",
                )
            }
            when (scenario) {
                "clear" -> tracker.clear()
                "listing" -> tracker.begin(TransferPhase.LISTING)
                "probing" -> {
                    tracker.begin(TransferPhase.LISTING)
                    tracker.plan(files, total, true)
                    tracker.setPhase(TransferPhase.PROBING)
                }
                "copying", "unknown", "stalled", "verifying", "finishing" -> {
                    val known = scenario != "unknown"
                    // The files are checked and put in place when every byte is here
                    val late = scenario == "verifying" || scenario == "finishing"
                    tracker.begin(TransferPhase.COPYING, files, if (known) total else 0L, known, baseBytes = if (late) total else base)
                    tracker.setFilesDone(if (late) files else filesAtStart)
                    tracker.setStreams(if (regions) 3 else 4)
                    tracker.setCeiling(if (regions) 6.6 * MB else 10.2 * MB)
                    tracker.setCurrentFiles(names)
                    if (regions) {
                        // The row of the regions screen follows a running work with the tags of a region download
                        regionId = region
                        work.enqueueUniqueWork(
                            WORK_NAME,
                            ExistingWorkPolicy.REPLACE,
                            OneTimeWorkRequestBuilder<IdleWorker>().addTag("region_download").addTag("region_download:$region").build(),
                        )
                        holder.set(region, RegionDlState.Downloading(if (late) total else base, total, verifying = scenario == "verifying"))
                    }
                    when (scenario) {
                        "verifying" -> tracker.setPhase(TransferPhase.VERIFYING)
                        "finishing" -> tracker.setPhase(TransferPhase.FINISHING)
                        // No byte arrives: after the first 1.5 s the engine reports a speed of 0
                        "stalled" -> {}
                        else -> pump = pump(tracker, rate, total, files, filesAtStart) { done ->
                            if (regions) holder.set(region, RegionDlState.Downloading(done, total))
                        }
                    }
                }
                "done", "incomplete", "stopped", "failed" -> {
                    tracker.begin(TransferPhase.COPYING, files, total, true, baseBytes = if (scenario == "done") total else base)
                    tracker.setFilesDone(if (scenario == "done") files else filesAtStart)
                    tracker.end(
                        when (scenario) {
                            "failed" -> TransferPhase.FAILED
                            "stopped" -> TransferPhase.STOPPED
                            else -> TransferPhase.DONE
                        },
                    )
                }
                else -> Log.w("SyncProgressDebug", "Unknown scenario $scenario")
            }
        }

        // Adds bytes at a steady rate with a little ripple, as a real link does
        private fun pump(tracker: TransferTracker, bytesPerSecond: Double, total: Long, files: Int, filesAtStart: Int, onBytes: (Long) -> Unit): Thread {
            val t = Thread({
                try {
                    var i = 0
                    var done = filesAtStart
                    while (tracker.bytesDone < total) {
                        Thread.sleep(100)
                        val ripple = 1.0 + 0.15 * Math.sin(i++ / 7.0)
                        tracker.addBytes((bytesPerSecond * ripple / 10).toLong().coerceAtMost(total - tracker.bytesDone))
                        if (i % 12 == 0 && done < files - 1) tracker.setFilesDone(++done)
                        if (i % 3 == 0) onBytes(tracker.bytesDone)
                    }
                    tracker.setFilesDone(files)
                    tracker.end(TransferPhase.DONE)
                } catch (_: InterruptedException) {
                }
            }, "sync-progress-debug")
            t.isDaemon = true
            t.start()
            return t
        }
    }
}
