package com.smsoft.carnavigationhelper.vehicle.ota

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.nav.NavigationController
import com.smsoft.carnavigationhelper.nav.ev.EvTripController
import com.smsoft.carnavigationhelper.service.NavigationServiceRules
import com.smsoft.carnavigationhelper.vehicle.SwitchingVehicleLink
import com.smsoft.carnavigationhelper.vehicle.VehicleSettings
import com.smsoft.carnavigationhelper.vehicle.ble.BleEnvironment
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

// The run of the firmware update as the screen sees it
enum class OtaRunPhase { IDLE, QUEUED, RUNNING, FINISHED }

data class OtaRunUi(
    val phase: OtaRunPhase = OtaRunPhase.IDLE,
    val packageName: String = "",
    val targetVersion: String = "",
    val progress: OtaProgress = OtaProgress(),
    val outcome: OtaOutcome? = null,
)

// Application-wide live state of the update (the worker writes it, the screen observes it)
@Singleton
class OtaHolder @Inject constructor() {
    private val _state = MutableStateFlow(OtaRunUi())
    val state: StateFlow<OtaRunUi> = _state.asStateFlow()

    fun set(state: OtaRunUi) {
        _state.value = state
    }

    fun update(change: (OtaRunUi) -> OtaRunUi) {
        _state.value = change(_state.value)
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface OtaEntryPoint {
    fun otaHolder(): OtaHolder
    fun vehicleSettings(): VehicleSettings
    fun bleEnvironment(): BleEnvironment
    fun switchingVehicleLink(): SwitchingVehicleLink
    fun navigationController(): NavigationController
    fun evTripController(): EvTripController
}

object OtaScheduler {
    const val WORK_NAME = "carnav_adapter_ota"
    private const val KEY_PATH = "path"
    private const val KEY_TOKEN = "token"

    // The user's Start. False when an update is queued or running already: then nothing changes (the screen keeps
    // showing that run; KEEP alone would drop the new request silently after the screen state had been overwritten)
    suspend fun start(context: Context, holder: OtaHolder, file: File, versionText: String): Boolean {
        val app = context.applicationContext
        val held = holder.state.value.phase
        if (held == OtaRunPhase.QUEUED || held == OtaRunPhase.RUNNING) return false
        val active = withContext(Dispatchers.IO) {
            runCatching { OtaWorkState.isActive(WorkManager.getInstance(app).getWorkInfosForUniqueWork(WORK_NAME).get()) }
                .getOrDefault(false)
        }
        if (active) return false
        val token = UUID.randomUUID().toString()
        withContext(Dispatchers.IO) { OtaRunTokens(app).arm(token) }
        holder.set(OtaRunUi(OtaRunPhase.QUEUED, file.name, versionText))
        val request = OneTimeWorkRequestBuilder<OtaWorker>()
            .setInputData(Data.Builder().putString(KEY_PATH, file.absolutePath).putString(KEY_TOKEN, token).build())
            .build()
        // KEEP: a second tap never starts a second transfer
        WorkManager.getInstance(app).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        return true
    }

    // The user's Abort: the worker is cancelled, the client aborts the session on the adapter (or, after FINISH, finds
    // out whether the new image was activated)
    fun cancel(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
    }

    internal fun path(data: Data): String? = data.getString(KEY_PATH)
    internal fun token(data: Data): String? = data.getString(KEY_TOKEN)
}

// The one live run token (OtaRunGate), in the app's preferences so that it survives the process: a work that WorkManager
// starts again after the app was killed finds its token already taken. commit(), not apply(): taken before anything runs
class OtaRunTokens(context: Context) : OtaRunGate.TokenStore {
    private val prefs = context.applicationContext.getSharedPreferences("adapter_ota_run", Context.MODE_PRIVATE)

    override fun arm(token: String) {
        synchronized(LOCK) { prefs.edit().putString(KEY, token).commit() }
    }

    override fun take(token: String): Boolean = synchronized(LOCK) {
        if (prefs.getString(KEY, null) != token) return@synchronized false
        prefs.edit().remove(KEY).commit()
    }

    private companion object {
        const val KEY = "live_token"
        val LOCK = Any()
    }
}

// Runs the update as a dataSync foreground service (like the USB import and the region downloads) with a wake lock, so
// it goes on with the screen off. Cancel (screen or notification, offered only until FINISH is sent) aborts the session
// on the adapter. A stop by the system cancels the run the same way (CancellationException: ABORT before FINISH, else
// the adapter is asked what happened). It is never run again: WorkManager re-runs work that was stopped or died with
// the process, so the worker admits only the first attempt with the unused one-shot token of the user's Start
// (OtaRunGate); anything else ends at once with "interrupted", without connecting.
class OtaWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val entry = EntryPointAccessors.fromApplication(applicationContext, OtaEntryPoint::class.java)
    private val holder = entry.otaHolder()
    private var percent = 0

    @Volatile
    private var cancelAllowed = true
    private var lastWakeRefresh = 0L

    override suspend fun doWork(): ListenableWorker.Result {
        runCatching { NotificationManagerCompat.from(applicationContext).cancel(RESULT_ID) }
        // Only the user's Start runs an update, once: never a re-run of interrupted work
        val admitted = withContext(Dispatchers.IO) {
            OtaRunGate.admit(runAttemptCount, OtaScheduler.token(inputData), OtaRunTokens(applicationContext))
        }
        if (!admitted) {
            Log.w(LOG_TAG, "adapter update not started again (attempt $runAttemptCount)")
            // Where the stopped run got to is unknown (it may have sent FINISH): never "the old firmware stays"
            return finish(OtaInterrupted.outcome)
        }
        val path = OtaScheduler.path(inputData) ?: return finish(OtaOutcome.Failed(OtaProblem.PACKAGE_UNREADABLE))
        val pkg = when (val parsed = OtaPackageScanner.load(File(path))) {
            is OtaParse.Ok -> parsed.pkg
            is OtaParse.Bad -> return finish(OtaOutcome.Failed(OtaProblem.PACKAGE_UNREADABLE))
        }
        val config = entry.vehicleSettings().config.first { it != null }
        val address = config?.adapterAddress
        val link = entry.switchingVehicleLink()
        // The rules of the screen again, at the moment of the start: real adapter paired, no navigation or EV trip, the
        // vehicle signals (read before the vehicle link is paused) do not say the car drives or charges. The adapter's
        // own Info is read fresh by the client and checked before BEGIN
        val navigating = NavigationServiceRules.serviceWanted(entry.navigationController().state.value, entry.evTripController().state.value.phase)
        OtaWorkerRules.refusal(config?.choice, address, navigating, link.status.value?.carState)?.let {
            return finish(OtaOutcome.Failed(it))
        }

        val transport = AndroidOtaTransport(applicationContext, entry.bleEnvironment(), { address })
        val client = OtaClient(transport)
        holder.update { it.copy(phase = OtaRunPhase.RUNNING, progress = OtaProgress(), outcome = null) }
        runInForeground()
        val wakeLock = acquireWakeLock()
        val observer = CoroutineScope(Dispatchers.Default).launch {
            var lastNotification = 0L
            client.progress.collect { p ->
                holder.update { it.copy(progress = p) }
                percent = p.percent
                val allowed = p.cancelAllowed
                val changed = allowed != cancelAllowed
                cancelAllowed = allowed
                val now = SystemClock.elapsedRealtime()
                if (changed || now - lastNotification >= 1_000L) {
                    lastNotification = now
                    refreshWakeLock(wakeLock)
                    postNotification(RUNNING_ID, buildNotification().build())
                }
            }
        }
        try {
            // The adapter takes one BLE connection: the vehicle link must be gone before the OTA connection is made
            link.pauseAndWait(PAUSE_OWNER)
            val outcome = client.run(pkg)
            return finish(outcome, client.progress.value)
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                // What the client found out (after FINISH a cancel may have left the new image activated)
                val outcome = client.progress.value.outcome ?: OtaOutcome.Aborted
                holder.update { it.copy(phase = OtaRunPhase.FINISHED, outcome = outcome, progress = client.progress.value) }
                notifyResult(outcome)
            }
            throw e
        } finally {
            withContext(NonCancellable) {
                observer.cancel()
                link.setPaused(PAUSE_OWNER, false)
                runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                Log.i(LOG_TAG, "adapter update ended")
            }
        }
    }

    private fun finish(outcome: OtaOutcome, progress: OtaProgress? = null): ListenableWorker.Result {
        holder.update { it.copy(phase = OtaRunPhase.FINISHED, outcome = outcome, progress = progress ?: it.progress) }
        notifyResult(outcome)
        return when (outcome) {
            is OtaOutcome.Updated -> ListenableWorker.Result.success()
            else -> ListenableWorker.Result.failure()
        }
    }

    private fun acquireWakeLock(): PowerManager.WakeLock? = try {
        applicationContext.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "carnavigationhelper:adapter_ota")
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
        return NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setContentTitle(ctx.getString(R.string.ota_notif_title))
            .setContentText(ctx.getString(R.string.ota_notif_progress, percent))
            .setProgress(100, percent, false)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .also {
                // No Cancel once FINISH is sent: the adapter may activate the new image, a cancel could not undo it
                if (cancelAllowed) {
                    it.addAction(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        ctx.getString(R.string.ota_cancel),
                        WorkManager.getInstance(ctx).createCancelPendingIntent(id),
                    )
                }
            }
    }

    // Without the notification permission (Android 13+) the progress and the result show on the screen only
    private fun postNotification(id: Int, notification: Notification) {
        val ctx = applicationContext
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            NotificationManagerCompat.from(ctx).notify(id, notification)
        } catch (_: RuntimeException) {
            // SecurityException and a notification service that is gone: nothing to show
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = buildNotification().build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(RUNNING_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(RUNNING_ID, notification)
        }
    }

    private fun notifyResult(outcome: OtaOutcome) {
        val ctx = applicationContext
        ensureChannel(ctx)
        val text = ctx.getString(
            when (outcome) {
                is OtaOutcome.Updated -> R.string.ota_notif_done
                is OtaOutcome.RolledBack -> R.string.ota_notif_rolled_back
                is OtaOutcome.Unconfirmed -> R.string.ota_notif_unconfirmed
                is OtaOutcome.Activated -> R.string.ota_notif_activated
                OtaOutcome.Aborted -> R.string.ota_notif_aborted
                is OtaOutcome.Failed -> if (outcome.newImageMayRun) R.string.ota_notif_failed_may_run else R.string.ota_notif_failed
            },
        )
        val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(if (outcome is OtaOutcome.Updated) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_sys_warning)
            .setContentTitle(ctx.getString(R.string.ota_notif_title))
            .setContentText(text)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.let {
            builder.setContentIntent(PendingIntent.getActivity(ctx, 0, it, PendingIntent.FLAG_IMMUTABLE))
        }
        postNotification(RESULT_ID, builder.build())
    }

    companion object {
        private const val CHANNEL_ID = "adapter_ota"
        private const val RUNNING_ID = 4792
        private const val RESULT_ID = 4793
        private const val WAKE_LOCK_MS = 10 * 60 * 1000L
        private const val LOG_TAG = "AdapterOta"
        const val PAUSE_OWNER = "ota-update"

        private fun ensureChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, context.getString(R.string.ota_notif_channel), NotificationManager.IMPORTANCE_LOW),
                )
            }
        }
    }
}

// The work of the update as WorkManager reports it (queued / running), for a screen that opens while it runs
object OtaWorkState {
    fun isActive(info: List<WorkInfo>): Boolean =
        info.any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
}
