package com.smsoft.carnavigationhelper.trips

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
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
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
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Small settings of the trip feature (own file, so the shared preferences stay untouched). */
class TripSettings(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("trips", Context.MODE_PRIVATE)
    private val mutableEnabled = MutableStateFlow(prefs.getBoolean(KEY_ENABLED, true))
    private val mutableLastUpload = MutableStateFlow(prefs.getLong(KEY_LAST_UPLOAD, 0L))
    private val mutableIncludeTrack = MutableStateFlow(prefs.getBoolean(KEY_INCLUDE_TRACK, false))

    /** The user's switch. Default on; it only has an effect while the sync address and token are set. */
    val uploadEnabled: StateFlow<Boolean> = mutableEnabled.asStateFlow()

    /** Time of the last upload that stored something, 0 when never. */
    val lastUploadMs: StateFlow<Long> = mutableLastUpload.asStateFlow()

    fun setUploadEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        mutableEnabled.value = enabled
    }

    /** Send the driven route (the track) with each trip. Default off: without it only start, end and totals are sent. */
    val includeTrack: StateFlow<Boolean> = mutableIncludeTrack.asStateFlow()

    fun setIncludeTrack(include: Boolean) {
        prefs.edit().putBoolean(KEY_INCLUDE_TRACK, include).apply()
        mutableIncludeTrack.value = include
    }

    fun setLastUpload(ms: Long) {
        prefs.edit().putLong(KEY_LAST_UPLOAD, ms).apply()
        mutableLastUpload.value = ms
    }

    private companion object {
        const val KEY_ENABLED = "upload_enabled"
        const val KEY_LAST_UPLOAD = "last_upload_ms"
        const val KEY_INCLUDE_TRACK = "include_track"
    }
}

/** Runs the upload with the address and token of the music sync. */
class TripUploadService(
    private val store: TripStore,
    private val settings: TripSettings,
    private val urlFlow: Flow<String>,
    private val tokenFlow: Flow<String>,
    private val apiFactory: (String, String) -> TripApi = { url, token -> HttpTripApi(url, token) },
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** True when the add-on address and token are set. */
    suspend fun configured(): Boolean = urlFlow.first().isNotBlank() && tokenFlow.first().isNotBlank()

    suspend fun upload(): UploadReport = withContext(Dispatchers.IO) {
        if (!settings.uploadEnabled.value || !configured()) return@withContext UploadReport(UploadOutcome.NOTHING_TO_DO)
        val api = apiFactory(urlFlow.first(), tokenFlow.first())
        val report = TripUploader(store, api, log = { Log.w(TAG, it) }, includeTrack = settings.includeTrack.value).run()
        if (report.uploaded > 0) settings.setLastUpload(now())
        report
    }

    private companion object {
        const val TAG = "TripUpload"
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface TripUploadEntryPoint {
    fun tripUploadService(): TripUploadService
}

/** Uploads the pending trips. Scheduled by [TripUploadScheduler]. */
class TripUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): ListenableWorker.Result {
        val service = EntryPointAccessors.fromApplication(applicationContext, TripUploadEntryPoint::class.java)
            .tripUploadService()
        val report = try {
            service.upload()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("TripUpload", "Upload crashed", e)
            return ListenableWorker.Result.failure()
        }
        return when (report.outcome) {
            UploadOutcome.NOTHING_TO_DO, UploadOutcome.DONE -> ListenableWorker.Result.success()
            // Wrong token: trying again does not help, the periodic run tries after the user fixed it
            UploadOutcome.UNAUTHORIZED -> ListenableWorker.Result.failure()
            UploadOutcome.RETRY ->
                if (runAttemptCount < MAX_ATTEMPTS) ListenableWorker.Result.retry() else ListenableWorker.Result.success()
        }
    }

    private companion object {
        const val MAX_ATTEMPTS = 6
    }
}

object TripUploadScheduler {
    private const val NOW_WORK = "trip_upload"
    private const val PERIODIC_WORK = "trip_upload_periodic"
    private const val PERIOD_HOURS = 6L
    private const val BACKOFF_MINUTES = 5L

    private fun constraints() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** Upload as soon as there is a network (after a trip finished). Retries with exponential backoff. */
    fun uploadSoon(context: Context) {
        val request = OneTimeWorkRequestBuilder<TripUploadWorker>()
            .setConstraints(constraints())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(NOW_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /** Every 6 hours. Safe to call at every app start. */
    fun ensurePeriodic(context: Context) {
        val request = PeriodicWorkRequestBuilder<TripUploadWorker>(PERIOD_HOURS, TimeUnit.HOURS)
            .setConstraints(constraints())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.KEEP, request)
    }
}
