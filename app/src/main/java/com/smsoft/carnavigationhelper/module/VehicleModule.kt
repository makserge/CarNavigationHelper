package com.smsoft.carnavigationhelper.module

import android.content.Context
import android.os.SystemClock
import com.smsoft.carnavigationhelper.vehicle.AppForeground
import com.smsoft.carnavigationhelper.vehicle.SwitchingVehicleLink
import com.smsoft.carnavigationhelper.vehicle.VehicleLinkKeeper
import com.smsoft.carnavigationhelper.vehicle.VehicleClock
import com.smsoft.carnavigationhelper.vehicle.VehicleLink
import com.smsoft.carnavigationhelper.vehicle.VehicleSettings
import com.smsoft.carnavigationhelper.vehicle.ble.AndroidBleEnvironment
import com.smsoft.carnavigationhelper.vehicle.ble.AndroidGattTransport
import com.smsoft.carnavigationhelper.vehicle.ble.BleEnvironment
import com.smsoft.carnavigationhelper.vehicle.ble.BleVehicleLink
import com.smsoft.carnavigationhelper.vehicle.ble.MainScheduler
import com.smsoft.carnavigationhelper.vehicle.ble.Scheduler
import com.smsoft.carnavigationhelper.vehicle.mock.AssetScenarioSource
import com.smsoft.carnavigationhelper.vehicle.mock.MockVehicleLink
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import javax.inject.Singleton

// Selects the VehicleLink implementation: SwitchingVehicleLink follows the "Vehicle adapter" setting (Mock by default)
@Module
@InstallIn(SingletonComponent::class)
object VehicleModule {
    @Provides
    @Singleton
    fun provideVehicleClock(): VehicleClock = VehicleClock { SystemClock.elapsedRealtime() }

    @Provides
    @Singleton
    fun provideBleScheduler(): Scheduler = MainScheduler()

    @Provides
    @Singleton
    fun provideBleEnvironment(@ApplicationContext context: Context): BleEnvironment = AndroidBleEnvironment(context)

    @Provides
    @Singleton
    fun provideMockVehicleLink(@ApplicationContext context: Context, clock: VehicleClock): MockVehicleLink =
        MockVehicleLink(clock, AssetScenarioSource(context.assets), CoroutineScope(SupervisorJob() + Dispatchers.Default))

    @Provides
    @Singleton
    fun provideBleVehicleLink(
        @ApplicationContext context: Context,
        scheduler: Scheduler,
        env: BleEnvironment,
        clock: VehicleClock,
        settings: VehicleSettings,
    ): BleVehicleLink = BleVehicleLink(
        transport = AndroidGattTransport(context, scheduler),
        env = env,
        scheduler = scheduler,
        clock = clock,
        targetAddress = { settings.config.value?.adapterAddress },
    )

    @Provides
    @Singleton
    fun provideSwitchingVehicleLink(mock: MockVehicleLink, ble: BleVehicleLink, settings: VehicleSettings): SwitchingVehicleLink =
        SwitchingVehicleLink(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            choice = settings.config.map { it?.choice },
            mockLink = mock,
            realLink = ble,
        )

    @Provides
    @Singleton
    fun provideVehicleLink(switching: SwitchingVehicleLink): VehicleLink = switching

    /** Holds the link up while the app is in use and a real adapter is selected (started with the map's view model). */
    @Provides
    @Singleton
    fun provideVehicleLinkKeeper(
        link: SwitchingVehicleLink,
        settings: VehicleSettings,
        navigation: com.smsoft.carnavigationhelper.nav.NavigationController,
        evTrip: com.smsoft.carnavigationhelper.nav.ev.EvTripController,
    ): VehicleLinkKeeper = VehicleLinkKeeper(
        link = link,
        choice = settings.config.map { it?.choice },
        foreground = AppForeground.state,
        navigating = kotlinx.coroutines.flow.combine(navigation.state, evTrip.state) { n, e ->
            com.smsoft.carnavigationhelper.service.NavigationServiceRules.serviceWanted(n, e.phase)
        },
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )
}
