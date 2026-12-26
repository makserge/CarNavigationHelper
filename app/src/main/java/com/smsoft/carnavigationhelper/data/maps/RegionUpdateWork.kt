package com.smsoft.carnavigationhelper.data.maps

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.hilt.android.EntryPointAccessors
import java.util.concurrent.TimeUnit

// Counts the installed regions that have a newer version on the add-on
object RegionUpdates {
    fun count(
        merged: List<MergedRegion>,
        installedKinds: (RegionPack) -> Set<RegionFileKind>,
        info: (String) -> InstalledInfo?,
        routing: (RegionPack) -> RoutingDisk = { RoutingDisk.NONE },
    ): Int = merged.count { m ->
        val ha = m.ha ?: return@count false
        val kinds = installedKinds(ha) + m.builtIn?.let(installedKinds).orEmpty()
        RegionMerge.pendingUpdate(ha, kinds, info(m.id), m.builtIn, routing(ha))
    }

    // The count as the app computes it from its stored catalogues
    fun countNow(context: Context, builtIn: List<RegionPack>, status: HaStatus, repo: HaRegionsRepository): Int {
        val dirs = RegionStore.dirs(context)
        val merged = RegionMerge.merge(builtIn, status.packs, status.reachable)
        return count(
            merged,
            { RegionStore.installedKinds(dirs, it) },
            { repo.installed(it) },
            { RegionStore.routingDisk(dirs, it) },
        )
    }

    fun loadBuiltIn(context: Context): List<RegionPack> = try {
        RegionCatalogue.parsePacks(context.assets.open(RegionCatalogue.ASSET_NAME).bufferedReader().use { it.readText() })
    } catch (_: Exception) {
        emptyList()
    }
}

// Every 30 minutes (the WorkManager minimum is 15), on any connected network (the check is a few KB; only the
// transfer of an install needs Wi-Fi, or with the mobile setting a non-roaming network): asks the add-on for its
// catalogue, installs or removes the regions the owner asked for in the add-on's web UI, reports to the add-on and
// stores how many installed regions have a newer version. No notification: the Regions screen shows the result. An
// add-on that does not answer (the car is somewhere else) is not an error
class RegionUpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): ListenableWorker.Result {
        val entry = EntryPointAccessors.fromApplication(applicationContext, RegionDownloadEntryPoint::class.java)
        val sync = entry.haRegionsSync()
        sync.run()
        sync.runChecks()
        return ListenableWorker.Result.success()
    }
}

object RegionUpdateScheduler {
    private const val WORK_NAME = "region_update_check"
    private const val LATER_NAME = "region_update_later"
    const val PERIOD_MINUTES = 30L

    // Safe to call at every app start. The daily job of older versions is replaced by the 30 minute one
    fun ensurePeriodic(context: Context) {
        val request = PeriodicWorkRequestBuilder<RegionUpdateWorker>(PERIOD_MINUTES, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    // One more check later (a removal waits for the navigation to end, a failed install waits for its backoff)
    fun runLater(context: Context, delayMs: Long) {
        val request = OneTimeWorkRequestBuilder<RegionUpdateWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(LATER_NAME, ExistingWorkPolicy.REPLACE, request)
    }
}
