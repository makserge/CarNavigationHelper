package com.smsoft.carnavigationhelper.vehicle.export

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Settings of the vehicle export (own preferences file). Default off: it needs the add-on with the vehicle API. */
class VehicleExportSettings(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("vehicle_export", Context.MODE_PRIVATE)
    private val mutableEnabled = MutableStateFlow(prefs.getBoolean(KEY_ENABLED, false))
    private val mutableLastUpload = MutableStateFlow(prefs.getLong(KEY_LAST_UPLOAD, 0L))
    private val mutableLastResult = MutableStateFlow(prefs.getString(KEY_LAST_RESULT, "") ?: "")

    val enabled: StateFlow<Boolean> = mutableEnabled.asStateFlow()

    /** Time of the last upload that stored rows, 0 when never. */
    val lastUploadMs: StateFlow<Long> = mutableLastUpload.asStateFlow()

    /** Result of the last attempt: [RESULT_OK], [RESULT_RETRY], [RESULT_UNAUTHORIZED], [RESULT_NOT_SUPPORTED] or "" (none yet). */
    val lastResult: StateFlow<String> = mutableLastResult.asStateFlow()

    fun setEnabled(value: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        mutableEnabled.value = value
    }

    fun setLastUpload(ms: Long) {
        prefs.edit().putLong(KEY_LAST_UPLOAD, ms).apply()
        mutableLastUpload.value = ms
    }

    fun setLastResult(result: String) {
        prefs.edit().putString(KEY_LAST_RESULT, result).apply()
        mutableLastResult.value = result
    }

    companion object {
        const val RESULT_OK = "ok"
        const val RESULT_RETRY = "retry"
        const val RESULT_UNAUTHORIZED = "unauthorized"
        const val RESULT_NOT_SUPPORTED = "not_supported"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_LAST_UPLOAD = "last_upload_ms"
        private const val KEY_LAST_RESULT = "last_result"
    }
}

/** Runs the upload with the address and token of the music sync / trips. One run at a time. */
class VehicleExportService(
    private val queue: VehicleSampleQueue,
    private val settings: VehicleExportSettings,
    private val urlFlow: Flow<String>,
    private val tokenFlow: Flow<String>,
    private val apiFactory: (String, String) -> VehicleApi = { url, token -> HttpVehicleApi(url, token) },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()

    suspend fun configured(): Boolean = urlFlow.first().isNotBlank() && tokenFlow.first().isNotBlank()

    suspend fun upload(): VehicleUploadReport = mutex.withLock {
        withContext(Dispatchers.IO) {
            if (!settings.enabled.value || !configured()) return@withContext VehicleUploadReport(VehicleUploadOutcome.NOTHING_TO_DO)
            val api = apiFactory(urlFlow.first(), tokenFlow.first())
            val report = VehicleSampleUploader(queue, api, log = { Log.w(TAG, it) }).run()
            if (report.rowsSent > 0) settings.setLastUpload(now())
            when (report.outcome) {
                VehicleUploadOutcome.DONE -> settings.setLastResult(VehicleExportSettings.RESULT_OK)
                VehicleUploadOutcome.RETRY -> settings.setLastResult(VehicleExportSettings.RESULT_RETRY)
                VehicleUploadOutcome.UNAUTHORIZED -> settings.setLastResult(VehicleExportSettings.RESULT_UNAUTHORIZED)
                VehicleUploadOutcome.NOT_SUPPORTED -> settings.setLastResult(VehicleExportSettings.RESULT_NOT_SUPPORTED)
                VehicleUploadOutcome.NOTHING_TO_DO -> Unit
            }
            report
        }
    }

    private companion object {
        const val TAG = "VehicleExport"
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface VehicleExportEntryPoint {
    fun vehicleExportService(): VehicleExportService
}

/** Uploads the queued vehicle rows. Scheduled by [VehicleExportScheduler]. */
class VehicleExportWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): ListenableWorker.Result {
        val service = EntryPointAccessors.fromApplication(applicationContext, VehicleExportEntryPoint::class.java).vehicleExportService()
        val report = try {
            service.upload()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("VehicleExport", "Upload crashed", e)
            return ListenableWorker.Result.failure()
        }
        return when (report.outcome) {
            VehicleUploadOutcome.NOTHING_TO_DO, VehicleUploadOutcome.DONE -> ListenableWorker.Result.success()
            // Wrong token or an add-on without the API: trying again at once does not help, the periodic run and a join of the home Wi-Fi try later
            VehicleUploadOutcome.UNAUTHORIZED, VehicleUploadOutcome.NOT_SUPPORTED -> ListenableWorker.Result.failure()
            VehicleUploadOutcome.RETRY ->
                if (runAttemptCount < MAX_ATTEMPTS) ListenableWorker.Result.retry() else ListenableWorker.Result.success()
        }
    }

    private companion object {
        // The exponential backoff of WorkManager stops growing at 5 hours: 20 attempts reach several days
        const val MAX_ATTEMPTS = 20
    }
}

object VehicleExportScheduler {
    private const val NOW_WORK = "vehicle_export"
    private const val WIFI_WORK = "vehicle_export_wifi"
    private const val PERIODIC_WORK = "vehicle_export_periodic"
    private const val PERIOD_HOURS = 6L
    private const val BACKOFF_MINUTES = 5L

    // The add-on is on the home LAN: unmetered (Wi-Fi) only
    private fun constraints() = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()

    /** As soon as an unmetered network is there (backoff on failures). Used after the queue grew and by the Settings switch. */
    fun uploadSoon(context: Context) {
        val request = OneTimeWorkRequestBuilder<VehicleExportWorker>()
            .setConstraints(constraints())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(NOW_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /** The phone joined the home Wi-Fi: a fresh attempt at once (replaces an earlier one of the same kind, so a long backoff does not delay it). */
    fun uploadOnWifi(context: Context) {
        val request = OneTimeWorkRequestBuilder<VehicleExportWorker>()
            .setConstraints(constraints())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WIFI_WORK, ExistingWorkPolicy.REPLACE, request)
    }

    /** Every 6 hours. Safe to call at every app start. */
    fun ensurePeriodic(context: Context) {
        val request = PeriodicWorkRequestBuilder<VehicleExportWorker>(PERIOD_HOURS, TimeUnit.HOURS)
            .setConstraints(constraints())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.KEEP, request)
    }
}
