package com.smsoft.carnavigationhelper.data.sync

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.wifi.WifiGate
import com.smsoft.carnavigationhelper.data.wifi.WifiNetworks
import com.smsoft.carnavigationhelper.data.wifi.WifiRules
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import com.smsoft.carnavigationhelper.data.transfer.TransferHub
import com.smsoft.carnavigationhelper.ui.sync.SyncProgressNotification
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.io.IOException

// Hilt entry point, so the worker can use the singleton repository without a Hilt worker factory
@EntryPoint
@InstallIn(SingletonComponent::class)
interface SyncEntryPoint {
    fun contentSyncRepository(): ContentSyncRepository
}

// Automatic sync, scheduled by SyncScheduler
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): ListenableWorker.Result {
        val repository = EntryPointAccessors
            .fromApplication(applicationContext, SyncEntryPoint::class.java)
            .contentSyncRepository()
        // Switched off after the job was queued
        if (!repository.autoSyncEnabled()) return ListenableWorker.Result.success()
        // Never queued behind a manual run, and not right after the user pressed Stop: the next period catches up
        if (repository.automaticBlocked()) return ListenableWorker.Result.success()
        // Only on the chosen Wi-Fi network (empty = any unmetered network). In the background Android 10+ shows the
        // name only with location "Allow all the time" and location on; without it the network can not be checked,
        // so the sync does not run (the token must not go to an unknown network), says why and tries again soon
        val wanted = repository.selectedWifi()
        if (wanted.isNotEmpty()) {
            when (WifiRules.gate(wanted, WifiNetworks.currentWifi(applicationContext))) {
                WifiGate.SYNC -> {}
                WifiGate.SKIP -> {
                    // Said in the status, so a name that never matches is not a silent no-op
                    repository.reportAutomaticSkipped(SyncFailure.WIFI_MISMATCH)
                    return ListenableWorker.Result.success()
                }
                WifiGate.UNKNOWN -> {
                    repository.reportAutomaticSkipped(SyncFailure.WIFI_UNKNOWN)
                    return retryOrWait()
                }
            }
        }
        runInForeground()
        return try {
            val result = coroutineScope {
                // The notification follows the copy: a bar and one line with sizes, speed and time left
                val updater = launch { watchProgress() }
                try {
                    repository.syncNow(applicationContext, automatic = true)
                } finally {
                    updater.cancel()
                }
            }
            // Stopped early by a server error or a lost connection: the rest follows soon
            if (result.interruptedBy != null) retryOrWait() else ListenableWorker.Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncException) {
            if (e.retryable) retryOrWait() else ListenableWorker.Result.failure()
        } catch (_: IOException) {
            retryOrWait()
        } catch (_: Exception) {
            // syncNow wraps unexpected errors in SyncException; this only keeps anything else from failing the job
            // with an exception. The periodic work runs again at the next interval
            ListenableWorker.Result.failure()
        }
    }

    // A few quick retries (WorkManager's linear backoff: 15, 30 and 45 minutes apart), then the normal hourly run.
    // Retrying longer would only stretch the backoff further (up to 5 hours) and delay the next sync at home
    private fun retryOrWait(): ListenableWorker.Result =
        if (runAttemptCount < SyncScheduler.QUICK_RETRIES) ListenableWorker.Result.retry()
        else ListenableWorker.Result.success()

    // A large sync runs as a dataSync foreground service, so the system does not stop the job after about 10 minutes.
    // Android 12+ may refuse that from the background (ForegroundServiceStartNotAllowedException): the sync then runs
    // as a normal job, and a stopped run only slows it down, because every copied file is kept and tracked
    private suspend fun runInForeground(notification: android.app.Notification? = null) {
        try {
            setForeground(foregroundInfo(notification))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    // At most once every 2 s, and only when the text changed (SyncProgressNotification)
    private suspend fun watchProgress() {
        SyncProgressNotification.follow(applicationContext, CHANNEL_ID, TransferHub.music.progress) { runInForeground(it) }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(null)

    private fun foregroundInfo(update: android.app.Notification?): ForegroundInfo {
        ensureChannel(applicationContext)
        val notification = update ?: SyncProgressNotification.build(applicationContext, CHANNEL_ID, null, null)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        internal const val CHANNEL_ID = "content_sync"
        private const val NOTIFICATION_ID = 4732
        private const val HELD_NOTIFICATION_ID = 4733

        internal fun ensureChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        context.getString(R.string.sync_channel_name),
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }

        // A held mass removal is carried out by the next sync if the server still does not list those files. The
        // settings show it, but an automatic sync runs unseen, so it also posts a quiet notification (post = true)
        // while there is time to check the server. Any sync that holds nothing clears the notification
        fun updateHeldRemovalsNotification(context: Context, count: Int, post: Boolean) {
            val notifications = NotificationManagerCompat.from(context)
            if (count <= 0) {
                notifications.cancel(HELD_NOTIFICATION_ID)
                return
            }
            if (!post) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            ensureChannel(context)
            val text = context.getString(R.string.sync_removals_held, count)
            val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE)
            }
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setContentTitle(context.getString(R.string.sync_held_notification_title))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentIntent(open)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
            // Notifications switched off for the app: the settings still show the warning
            runCatching { notifications.notify(HELD_NOTIFICATION_ID, notification) }
        }
    }
}
