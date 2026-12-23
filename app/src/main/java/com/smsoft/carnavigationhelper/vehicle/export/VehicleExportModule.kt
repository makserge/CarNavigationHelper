package com.smsoft.carnavigationhelper.vehicle.export

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.smsoft.carnavigationhelper.diag.AnnounceDiagLog
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import com.smsoft.carnavigationhelper.vehicle.SignalHistory
import com.smsoft.carnavigationhelper.vehicle.SignalHistoryRecorder
import com.smsoft.carnavigationhelper.vehicle.VehicleClock
import com.smsoft.carnavigationhelper.vehicle.VehicleDecisionLog
import com.smsoft.carnavigationhelper.vehicle.VehicleDiagTicker
import com.smsoft.carnavigationhelper.vehicle.VehicleLink
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object VehicleExportModule {
    @Provides
    @Singleton
    fun provideSignalHistory(): SignalHistory = SignalHistory()

    @Provides
    @Singleton
    fun provideVehicleExportSettings(@ApplicationContext context: Context): VehicleExportSettings = VehicleExportSettings(context)

    // No disk access here (injection runs on the main thread): the folder is read at the first use on the sampler's thread
    @Provides
    @Singleton
    fun provideVehicleSampleQueue(@ApplicationContext context: Context): VehicleSampleQueue =
        VehicleSampleQueue(File(context.filesDir, "vehicle_samples"), minWallMs = BuildDate.epochMs(context), log = { line ->
            Log.w("VehicleExport", line)
            AnnounceDiagLog.get(context).event(line)
        })

    @Provides
    @Singleton
    fun provideVehicleExportService(
        queue: VehicleSampleQueue,
        settings: VehicleExportSettings,
        preferences: UserPreferencesRepository,
    ): VehicleExportService = VehicleExportService(queue, settings, preferences.syncUrlFlow, preferences.syncTokenFlow)

    /** The decision log of the polling guard and the `veh:` lines: they go to files/diag/announce.log. */
    @Provides
    @Singleton
    fun provideVehicleDecisionLog(@ApplicationContext context: Context): VehicleDecisionLog =
        VehicleDecisionLog({ SystemClock.elapsedRealtime() }, { line -> AnnounceDiagLog.get(context).event(line) })
}

/** Starts the background parts of the vehicle layer that live as long as the process: stats history, `veh:` log line, export sampler, home Wi-Fi trigger. */
@Singleton
class VehicleServices @Inject constructor(
    @ApplicationContext private val context: Context,
    private val link: VehicleLink,
    private val clock: VehicleClock,
    private val history: SignalHistory,
    private val queue: VehicleSampleQueue,
    private val settings: VehicleExportSettings,
    private val preferences: UserPreferencesRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun start() {
        SignalHistoryRecorder(link, history, scope).start()
        VehicleDiagTicker(link, clock, { line -> AnnounceDiagLog.get(context).event(line) }, scope).start()
        VehicleSamplerRunner(link, clock, queue, settings.enabled, scope).start()
        HomeWifiTrigger(context, preferences, settings).start()
        VehicleExportScheduler.ensurePeriodic(context)
    }
}
