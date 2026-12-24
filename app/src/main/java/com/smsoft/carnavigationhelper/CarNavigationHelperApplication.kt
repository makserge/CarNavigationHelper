package com.smsoft.carnavigationhelper

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.smsoft.carnavigationhelper.data.server.ServerState
import com.smsoft.carnavigationhelper.data.server.ServerStateRules
import com.smsoft.carnavigationhelper.data.sync.SyncScheduler
import com.smsoft.carnavigationhelper.service.ContentServerService
import com.smsoft.carnavigationhelper.module.dataStore
import com.smsoft.carnavigationhelper.repository.InitialSettings
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import com.smsoft.carnavigationhelper.repository.privateDataStore
import com.smsoft.carnavigationhelper.trips.TripUploadEntryPoint
import com.smsoft.carnavigationhelper.vehicle.AppForeground
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.IOException

@HiltAndroidApp
class CarNavigationHelperApplication : Application() {
    @javax.inject.Inject
    lateinit var evSettingsSync: com.smsoft.carnavigationhelper.evsync.EvSettingsSyncService

    @javax.inject.Inject
    lateinit var haRegionsSync: com.smsoft.carnavigationhelper.data.maps.HaRegionsSync

    @javax.inject.Inject
    lateinit var usbWatcher: com.smsoft.carnavigationhelper.data.usb.UsbWatcher

    // Lazy: the vehicle link is only built on the background thread below, not during injection on the main thread
    @javax.inject.Inject
    lateinit var vehicleServices: dagger.Lazy<com.smsoft.carnavigationhelper.vehicle.export.VehicleServices>
    @javax.inject.Inject
    lateinit var syncPowerHold: com.smsoft.carnavigationhelper.vehicle.uart.SyncPowerHold

    @javax.inject.Inject
    lateinit var gpsSourceControl: com.smsoft.carnavigationhelper.nav.GpsSourceControl

    override fun onCreate() {
        // Before anything of this process opens an HttpURLConnection: the platform reads this setting only once
        com.smsoft.carnavigationhelper.data.transfer.TransferHttp.ensureConnectionPool()
        super.onCreate()
        // Syncs the EV settings with the add-on: at start, after a change and when the address or token is set
        evSettingsSync.start()
        // A USB import is only ever started by the user's confirmation. One left over from an earlier run (queued, or cut
        // short by a stop of the process) is not resumed silently: it is dropped here, the partial files stay, and the
        // "USB update found" card asks again
        com.smsoft.carnavigationhelper.data.usb.UsbImportScheduler.dropLeftover(this)
        // CM4 box: the power controller waits for a running content sync
        syncPowerHold.start()
        // CM4 box with a BN-220: AARE learns whether it may replace Android's position with the car's
        gpsSourceControl.start()
        // "Update from USB": looks for a pack on a plugged-in stick (never imports by itself)
        usbWatcher.start()
        // A process started in the background (for example by the hourly sync) is not allowed to start the server
        // (Android 12+). Whenever the app comes to the foreground it tries again, and there Android allows it
        var tripUploadKicked = false
        registerActivityLifecycleCallbacks(OnActivityStarted(onStopped = { AppForeground.onActivityStopped() }) {
            AppForeground.onActivityStarted()
            gpsSourceControl.refresh()
            // Trips still waiting go now, once per process. Here and not in onCreate: WorkManager starts the process for its
            // own retries, and a replace there would reset their backoff every time
            if (!tripUploadKicked) {
                tripUploadKicked = true
                CoroutineScope(Dispatchers.IO).launch {
                    com.smsoft.carnavigationhelper.trips.TripUploadScheduler.uploadSoon(this@CarNavigationHelperApplication)
                }
            }
            CoroutineScope(Dispatchers.IO).launch { haRegionsSync.run() }
            // A routing extract of 4 GiB or more is routed from a tile folder (a precaution, see RoutingTileDir): make it early
            CoroutineScope(Dispatchers.IO).launch {
                val routing = com.smsoft.carnavigationhelper.nav.RoutingFiles.routingDir(this@CarNavigationHelperApplication)
                val tileDir = com.smsoft.carnavigationhelper.nav.RoutingTileDir
                val pending = tileDir.choose(routing.listFiles()?.toList().orEmpty()).pending
                if (pending != null) {
                    tileDir.unpackInBackground(pending)
                } else if (!tileDir.isUnpacking()) {
                    tileDir.cleanup(routing) // the folder of a deleted or replaced extract
                }
            }
            usbWatcher.recheck()
            // A server that runs or is starting ends here at once; for a stopped one the switch is read, and only a
            // server that is switched on gets started
            if (ContentServerService.state.value == ServerState.STOPPED) {
                CoroutineScope(Dispatchers.IO).launch { startServerIfWanted() }
            }
        })
        // A new address, token or upload switch: the waiting trips go at once
        CoroutineScope(Dispatchers.IO).launch {
            try {
                EntryPointAccessors.fromApplication(this@CarNavigationHelperApplication, TripUploadEntryPoint::class.java)
                    .tripUploadService()
                    .uploadOnSettingsChange {
                        com.smsoft.carnavigationhelper.trips.TripUploadScheduler.uploadSoon(this@CarNavigationHelperApplication)
                    }
            } catch (e: IOException) {
                android.util.Log.w("CarNav", "trip upload trigger stopped", e)
            }
        }
        // Re-arms the automatic sync after an update (new network rule) or a restart
        CoroutineScope(Dispatchers.IO).launch {
            // First settings left by the box's installer; before the automatic sync below reads its switch
            InitialSettings.importPending(noBackupFilesDir, dataStore, privateDataStore)
            val enabled = dataStore.data.first()[UserPreferencesRepository.SYNC_AUTO] ?: false
            SyncScheduler.setAutomatic(this@CarNavigationHelperApplication, enabled)
            com.smsoft.carnavigationhelper.trips.TripUploadScheduler.ensurePeriodic(this@CarNavigationHelperApplication)
            // Stats history of the vehicle values, the veh: diag line, the export sampler, the upload on joining the home Wi-Fi
            try {
                vehicleServices.get().start()
            } catch (e: Exception) {
                android.util.Log.w("CarNav", "vehicle services not started", e)
            }
            com.smsoft.carnavigationhelper.data.maps.RegionUpdateScheduler.ensurePeriodic(this@CarNavigationHelperApplication)
            // Regions the owner installs or removes in the add-on: check at start, on a change to Wi-Fi, report back
            haRegionsSync.start()
            startServerIfWanted()
        }
    }

    // The second sync server runs again after an update or restart if it was on. The switch is in the private
    // file (not backed up), so a restored backup never starts the server on a new device
    private suspend fun startServerIfWanted() {
        // This runs at every app open now: a file that can not be read is no reason to crash, the next open tries again
        val serverOn = try {
            privateDataStore.data.first()[UserPreferencesRepository.SERVER_ENABLED] ?: false
        } catch (_: IOException) {
            false
        }
        if (!ServerStateRules.shouldStartOnForeground(serverOn, ContentServerService.state.value)) return
        try {
            ContentServerService.start(this, onlyIfStopped = true)
        } catch (_: Exception) {
            // Not allowed to start in the background on this Android version: tried again when the app comes to the
            // foreground. A start that was allowed but fails turns the switch off (ContentServerService.refuse)
        }
    }
}

// Calls onStarted each time an activity of the app becomes visible. ProcessLifecycleOwner would do the same, but
// needs the lifecycle-process library
private class OnActivityStarted(private val onStopped: () -> Unit = {}, private val onStarted: () -> Unit) : Application.ActivityLifecycleCallbacks {
    override fun onActivityStarted(activity: Activity) = onStarted()
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) = onStopped()
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
