package com.smsoft.carnavigationhelper.service

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import com.smsoft.carnavigationhelper.ui.sync.SyncProgressNotification
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.sync.ContentSyncRepository
import com.smsoft.carnavigationhelper.data.sync.SyncEntryPoint
import com.smsoft.carnavigationhelper.data.sync.SyncWorker
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

// Runs "Sync now" as a dataSync foreground service, so the copy goes on when the user presses Home. The sync itself
// is ContentSyncRepository.runManualSync; this service only keeps the process alive and stops when the sync ends.
// Stop works as before (ContentSyncRepository.stopSync), the sync then ends and so does the service.
class ContentSyncService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var repository: ContentSyncRepository? = null
    // Tells this instance's request from one a newer tap made, when onDestroy comes late
    private val instanceId = java.util.UUID.randomUUID().toString()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // First thing: the system gives a service started with startForegroundService only a few seconds for this
        // From Android 12 this can be refused, and on Android 15 the daily dataSync time (shared with the automatic
        // sync) can be used up. Then the copy runs without the foreground status rather than crashing the app
        try {
            startInForeground()
        } catch (e: Exception) {
            Log.w("ContentSyncService", "Could not start in the foreground", e)
        }
        val repository = repository ?: EntryPointAccessors
            .fromApplication(applicationContext, SyncEntryPoint::class.java)
            .contentSyncRepository()
            .also { repository = it }
        if (job?.isActive == true) return START_NOT_STICKY
        repository.claimManualRequest(instanceId)
        job = scope.launch {
            // The notification follows the copy: a bar and one line with sizes, speed and time left (at most every 2 s)
            val updater = launch {
                SyncProgressNotification.follow(applicationContext, SyncWorker.CHANNEL_ID, repository.transferProgress) {
                    // Not allowed to post (Android 13+ without the permission): the copy goes on without the text
                    runCatching { NotificationManagerCompat.from(applicationContext).notify(NOTIFICATION_ID, it) }
                }
            }
            try {
                repository.runManualSync(applicationContext)
            } finally {
                updater.cancel()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        // Not sticky: a restart would have no request, because the address and token are only handed over in memory
        return START_NOT_STICKY
    }

    private fun startInForeground() {
        SyncWorker.ensureChannel(this)
        val notification: Notification = SyncProgressNotification.build(this, SyncWorker.CHANNEL_ID, null, null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    // Android 15: the dataSync time is used up. The service must stop within a few seconds or the app crashes, so the
    // sync is stopped here (files already copied stay)
    override fun onTimeout(startId: Int, fgsType: Int) {
        repository?.stopSync()
        job?.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        // Also reached when the system ends the service: the sync is cancelled and a new tap can start another
        scope.cancel()
        repository?.manualServiceEnded(instanceId)
        super.onDestroy()
    }

    companion object {
        // Not the id of the automatic sync's notification (SyncWorker), so the two never replace each other
        private const val NOTIFICATION_ID = 4734

        fun intent(context: Context): Intent = Intent(context, ContentSyncService::class.java)
    }
}
