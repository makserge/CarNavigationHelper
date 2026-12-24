package com.smsoft.carnavigationhelper.ui.screen.main

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import com.smsoft.carnavigationhelper.nav.NavigationController
import com.smsoft.carnavigationhelper.nav.RoutePoint
import com.smsoft.carnavigationhelper.nav.ev.EvTripController
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import com.smsoft.carnavigationhelper.service.NavigationServiceLauncher
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/** Gives the map screen access to the own navigation. */
@HiltViewModel
class NavigationViewModel @Inject constructor(
    private val controller: NavigationController,
    private val evTrip: EvTripController,
    private val preferences: UserPreferencesRepository,
    serviceLauncher: NavigationServiceLauncher,
    tripResumer: com.smsoft.carnavigationhelper.service.TripResumer,
    vehicleLinkKeeper: com.smsoft.carnavigationhelper.vehicle.VehicleLinkKeeper,
    pollingGuard: com.smsoft.carnavigationhelper.vehicle.VehiclePollingGuard,
) : ViewModel() {
    val state = controller.state
    val picking = controller.picking
    val roadEvents = controller.events
    val speedMps = controller.speedMps
    val lastFix = controller.lastFix
    val idleFix = controller.idleFix
    fun setIdlePositionWanted(wanted: Boolean) = controller.setIdlePositionWanted(wanted)
    val showArrival: Flow<Boolean> = preferences.navShowArrivalFlow
    val voiceVolume: Flow<Int> = preferences.voiceVolumeFlow
    val buildings3d: Flow<Boolean> = preferences.buildings3dFlow
    val interfaceSize: Flow<Int> = preferences.interfaceSizeFlow
    val autoZoom: Flow<com.smsoft.carnavigationhelper.nav.AutoZoomConfig> = preferences.autoZoomFlow
    val limitKmh = controller.limitKmh
    val tollNotices = controller.tollNotices
    val gpsLost = controller.gpsLost
    val showSpeedLimit: Flow<Boolean> = preferences.showSpeedLimitFlow

    /** True while the screen should stay on: own navigation is active and "Keep screen on while navigating" is set. */
    val keepScreenOn: Flow<Boolean> = combine(controller.state, preferences.keepScreenOnFlow) { nav, setting ->
        com.smsoft.carnavigationhelper.service.NavigationServiceRules.keepScreenOn(nav, setting)
    }

    /** The EV phase, for the decision whether a long press needs a confirmation. */
    val evPhase: Flow<com.smsoft.carnavigationhelper.nav.ev.EvPhase> = evTrip.state.map { it.phase }

    init {
        // Keeps the foreground service in step with the navigation (starts and stops it)
        serviceLauncher.ensureWatching()
        // A route or EV trip that a power cut interrupted
        tripResumer.resumeOnce()
        // Keeps the vehicle link up while the app is in use and a real adapter is selected
        vehicleLinkKeeper.start()
        // An EV trip asks the adapter to poll (SOC, mileage, speed); a closed car drops every wish
        pollingGuard.start()
    }

    fun stop() = controller.stop()

    fun setShowArrival(arrival: Boolean) {
        viewModelScope.launch { preferences.setNavShowArrival(arrival) }
    }

    fun startTo(destination: RoutePoint) = controller.start(destination)
}
