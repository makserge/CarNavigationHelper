package com.smsoft.carnavigationhelper.trips

import android.content.Context
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import com.smsoft.carnavigationhelper.vehicle.VehicleClock
import com.smsoft.carnavigationhelper.vehicle.VehicleLink
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import java.util.concurrent.Executors
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object TripModule {
    /** Live vehicle data only; mock and stale data give null. NoEnergySource stays for tests. */
    @Provides
    @Singleton
    fun provideTripEnergySource(
        link: VehicleLink,
        clock: VehicleClock,
        evPreferences: com.smsoft.carnavigationhelper.nav.ev.data.EvPreferencesRepository,
    ): TripEnergySource =
        // The same battery setting as the EV planner
        VehicleTripEnergySource(
            link, clock,
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default),
        ) { evPreferences.batteryKwh.value }

    // No disk access here (this runs on the main thread during injection): the file is read at the first use
    @Provides
    @Singleton
    fun provideTripStore(@ApplicationContext context: Context): TripStore =
        TripStore(File(context.filesDir, "trips_queue.jsonl"))

    @Provides
    @Singleton
    fun provideTripSettings(@ApplicationContext context: Context): TripSettings = TripSettings(context)

    @Provides
    @Singleton
    fun provideTripUploadService(
        store: TripStore,
        settings: TripSettings,
        preferences: UserPreferencesRepository,
    ): TripUploadService = TripUploadService(store, settings, preferences.syncUrlFlow, preferences.syncTokenFlow)

    @Provides
    @Singleton
    fun provideTripRecorder(
        @ApplicationContext context: Context,
        energy: TripEnergySource,
        store: TripStore,
    ): TripRecorder {
        val journal = FileTripJournal(File(context.filesDir, "trip_open.json"))
        val sink = TripSink(
            store, journal,
            onStored = { TripUploadScheduler.uploadSoon(context) },
            onRejected = { android.util.Log.w("CarNavTrips", it) },
        )
        // One thread for all queue and journal disk access, in the order the trips finished
        val io = Executors.newSingleThreadExecutor { r -> Thread(r, "trip-store").apply { isDaemon = true } }
        // The pending count and a trip that was open when the app was killed (finished now): off the main thread
        io.execute {
            store.refresh()
            sink.recoverOpenTrip()
        }
        return TripRecorder(energy = energy, journal = journal) { trip -> io.execute { sink.handle(trip) } }
    }
}
