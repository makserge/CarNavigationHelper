package com.smsoft.carnavigationhelper.module

import android.content.Context
import com.smsoft.carnavigationhelper.nav.NavLanguage
import com.smsoft.carnavigationhelper.nav.NavigationController
import com.smsoft.carnavigationhelper.nav.Speaker
import com.smsoft.carnavigationhelper.nav.RoutingEngine
import com.smsoft.carnavigationhelper.nav.ev.EvTripController
import com.smsoft.carnavigationhelper.nav.ev.data.EvPreferencesRepository
import com.smsoft.carnavigationhelper.nav.ev.data.NavigationControllerEvAdapter
import com.smsoft.carnavigationhelper.nav.ev.data.SqliteChargerSource
import com.smsoft.carnavigationhelper.nav.ev.data.VehicleLinkLiveSource
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import com.smsoft.carnavigationhelper.vehicle.VehicleClock
import com.smsoft.carnavigationhelper.vehicle.VehicleLink
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import javax.inject.Singleton

/** Wiring of the EV trip planner (milestone M8). */
@Module
@InstallIn(SingletonComponent::class)
object EvModule {
    @Provides
    @Singleton
    fun provideChargerSource(@ApplicationContext context: Context): SqliteChargerSource = SqliteChargerSource(context)

    @Provides
    @Singleton
    fun provideEvTripController(
        @ApplicationContext context: Context,
        speaker: Speaker,
        navigation: NavigationController,
        engine: RoutingEngine,
        chargers: SqliteChargerSource,
        link: VehicleLink,
        clock: VehicleClock,
        preferences: UserPreferencesRepository,
        evPreferences: EvPreferencesRepository,
        activeTrip: com.smsoft.carnavigationhelper.nav.ActiveTripStore,
    ): EvTripController = EvTripController(
        // The same engine as the navigation: one native instance, calls are serialised in the engine
        engine = engine,
        chargers = chargers,
        navigation = NavigationControllerEvAdapter(navigation),
        speaker = speaker,
        language = { NavLanguage.fromTag(preferences.navLanguageFlow.first()) },
        live = VehicleLinkLiveSource(link, clock, com.smsoft.carnavigationhelper.nav.ev.data.PrefsLastSocStore(context)),
        operatorPrefs = { evPreferences.operatorPrefs.first() },
        vehicle = { evPreferences.battery.first().profile() },
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e -> android.util.Log.e("CarNav", "Unhandled error in a navigation coroutine", e) }),
        chargerDataAvailable = { chargers.hasData() },
        maxChargeFrac = { evPreferences.maxChargeFrac.first() },
        homePriceEurPerKwh = { evPreferences.homePriceEurPerKwh.first() },
        diag = { line -> com.smsoft.carnavigationhelper.diag.AnnounceDiagLog.get(context).event(line) },
        activeTrip = activeTrip,
    )
}
