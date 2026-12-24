package com.smsoft.carnavigationhelper.module

import android.content.Context
import android.os.SystemClock
import com.smsoft.carnavigationhelper.data.sync.ContentSyncRepository
import com.smsoft.carnavigationhelper.vehicle.AdapterChoice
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
import com.smsoft.carnavigationhelper.vehicle.uart.BridgeSocket
import com.smsoft.carnavigationhelper.vehicle.uart.LineChannelFactory
import com.smsoft.carnavigationhelper.vehicle.uart.SyncPowerHold
import com.smsoft.carnavigationhelper.vehicle.uart.UartEnvironment
import com.smsoft.carnavigationhelper.vehicle.uart.UartGattTransport
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import javax.inject.Named
import javax.inject.Singleton

// The VehicleLink: the real BLE adapter (SwitchingVehicleLink keeps the pause logic of the link)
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
    fun provideBleEnvironment(@ApplicationContext context: Context, settings: VehicleSettings): BleEnvironment =
        AndroidBleEnvironment(context)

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
        diag = { com.smsoft.carnavigationhelper.diag.AnnounceDiagLog.get(context).event(it) },
    )

    @Provides
    @Singleton
    fun provideLineChannelFactory(): LineChannelFactory = BridgeSocket()

    // The same adapter protocol over the UART of the CM4 box
    @Provides
    @Singleton
    @Named("uart")
    fun provideUartVehicleLink(lines: LineChannelFactory, scheduler: Scheduler, clock: VehicleClock): BleVehicleLink =
        BleVehicleLink(
            transport = UartGattTransport(lines, scheduler),
            env = UartEnvironment,
            scheduler = scheduler,
            clock = clock,
            targetAddress = { UartEnvironment.ADDRESS },
            choice = AdapterChoice.UART,
        )

    /** Keeps the CM4 box powered while a content sync runs (started with the process). */
    @Provides
    @Singleton
    fun provideSyncPowerHold(lines: LineChannelFactory, sync: ContentSyncRepository, scheduler: Scheduler): SyncPowerHold =
        SyncPowerHold(
            factory = lines,
            syncRunning = sync.state.map { it.running },
            stopSync = sync::stopSync,
            scheduler = scheduler,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )

    @Provides
    @Singleton
    fun provideSwitchingVehicleLink(
        ble: BleVehicleLink,
        @Named("uart") uart: BleVehicleLink,
        settings: VehicleSettings,
    ): SwitchingVehicleLink =
        SwitchingVehicleLink(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            // There is no simulated adapter any more: the real adapter is the only source
            choice = settings.config.map { it?.choice },
            mockLink = ble,
            realLink = ble,
            uartLink = uart,
            // Focus only: the first value (false) silences at once, nothing polls before the app has focus
            pollingAllowed = com.smsoft.carnavigationhelper.vehicle.AppFocus.state,
        )

    @Provides
    @Singleton
    fun provideVehicleLink(switching: SwitchingVehicleLink): VehicleLink = switching

    /** Polling wishes of an EV trip and the "car closed" events (started with the map's view model). */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Provides
    @Singleton
    fun provideVehiclePollingGuard(
        @ApplicationContext context: Context,
        link: SwitchingVehicleLink,
        evTrip: com.smsoft.carnavigationhelper.nav.ev.EvTripController,
        navigation: com.smsoft.carnavigationhelper.nav.NavigationController,
        clock: VehicleClock,
        decisionLog: com.smsoft.carnavigationhelper.vehicle.VehicleDecisionLog,
    ): com.smsoft.carnavigationhelper.vehicle.VehiclePollingGuard = com.smsoft.carnavigationhelper.vehicle.VehiclePollingGuard(
        link = link,
        // 12 V rule (2026-12-14): the adapter's millivolts, fresh charging evidence from the data store (HV power into the pack >= 1 kW within 10 s), its own lock gate bit
        v12mV = link.status.map { it?.v12mV },
        chargingEvidence = { com.smsoft.carnavigationhelper.vehicle.ChargingEvidence.fresh(link.signals.value, clock.nowMs()) },
        lockGate = link.status.map { it?.lockGate == true },
        // The head unit drops the box session when the owner leaves (USB gadget detached / vendor status 0): silence at once, resume only with the picture back and a touch
        headUnitShown = com.smsoft.carnavigationhelper.vehicle.HeadUnitLinkMonitor.shown(context),
        evPhase = evTrip.state.map { it.phase },
        carClosed = com.smsoft.carnavigationhelper.vehicle.CarSessionMonitor.events(context),
        focus = com.smsoft.carnavigationhelper.vehicle.AppFocus.state,
        // The FRESHEST fix of the navigation and the idle fix (the old "navigation first" pick could hold a stale one while the other was live): unknown or older than 5 s counts as null
        speedMps = kotlinx.coroutines.flow.combine(navigation.lastFix, navigation.idleFix) { a, b -> listOfNotNull(a, b).maxByOrNull { it.timeMs } }
            .map { f -> f?.takeIf { System.currentTimeMillis() - it.timeMs < 5_000L }?.speedMps }
            .transformLatest { v -> emit(v); if (v != null) { kotlinx.coroutines.delay(5_000L); emit(null) } },
        // The vehicle's own speed (SPEED signal, fresh): the car says it moves, also in a tunnel or before the first GPS fix
        vehicleKmh = link.signals.map { com.smsoft.carnavigationhelper.vehicle.DrivingEvidence.kmh(it, clock.nowMs()) }
            .transformLatest { v -> emit(v); if (v != null) { kotlinx.coroutines.delay(com.smsoft.carnavigationhelper.vehicle.DrivingEvidence.FRESH_MS); emit(null) } },
        screenOff = com.smsoft.carnavigationhelper.vehicle.ScreenOffMonitor.events(context),
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        // Every pause / lift with its reason goes to files/diag/announce.log (veh-guard: lines)
        diag = decisionLog,
    )

    /** Holds the link up while the app is in use and a real adapter is selected (started with the map's view model). */
    @Provides
    @Singleton
    fun provideVehicleLinkKeeper(
        link: SwitchingVehicleLink,
        settings: VehicleSettings,
    ): VehicleLinkKeeper = VehicleLinkKeeper(
        link = link,
        choice = settings.config.map { it?.choice },
        focus = com.smsoft.carnavigationhelper.vehicle.AppFocus.state,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )
}
