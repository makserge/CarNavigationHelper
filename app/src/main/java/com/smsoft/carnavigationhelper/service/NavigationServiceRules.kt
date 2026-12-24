package com.smsoft.carnavigationhelper.service

import com.smsoft.carnavigationhelper.nav.NavigationState
import com.smsoft.carnavigationhelper.nav.ev.EvPhase

/** The pure decisions around the navigation foreground service and the screen (unit-tested). */
object NavigationServiceRules {
    const val TYPE_LOCATION = 8 // ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
    const val TYPE_CONNECTED_DEVICE = 16 // ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE

    /** How long the service stays after the arrival, so the last prompt can be spoken. */
    const val ARRIVAL_LINGER_MS = 10_000L

    /** The service runs while a route is being computed or followed, or while an EV leg drives. */
    fun serviceWanted(nav: NavigationState, ev: EvPhase): Boolean =
        nav is NavigationState.Routing || nav is NavigationState.Navigating || ev == EvPhase.NAVIGATING

    /** Like [serviceWanted], only for a trip of the owner: an automatic or restored one is no request to read from the car. */
    fun ownerTrip(nav: NavigationState, navByOwner: Boolean, ev: EvPhase, evByOwner: Boolean): Boolean =
        (navByOwner && serviceWanted(nav, EvPhase.IDLE)) || (evByOwner && ev == EvPhase.NAVIGATING)

    /** True while a route or an EV leg is running: replacing it by a long press needs a confirmation. */
    fun routeNeedsConfirmToReplace(nav: NavigationState, ev: EvPhase): Boolean =
        nav is NavigationState.Routing || nav is NavigationState.Navigating ||
            ev == EvPhase.NAVIGATING || ev == EvPhase.AT_STOP

    /** The screen stays on while the own navigation is active and the setting allows it. */
    fun keepScreenOn(nav: NavigationState, setting: Boolean): Boolean =
        setting && (nav is NavigationState.Routing || nav is NavigationState.Navigating)

    /**
     * The foreground service types to pass to startForeground, or null when the service must not be started as a
     * foreground service (Android 14+ throws without a granted prerequisite permission). Before Android 10 the type
     * is not used (0).
     */
    fun foregroundType(sdk: Int, hasLocationPermission: Boolean, hasBluetoothConnect: Boolean): Int? {
        if (sdk < 29) return 0
        var type = 0
        if (hasLocationPermission) type = type or TYPE_LOCATION
        if (hasBluetoothConnect) type = type or TYPE_CONNECTED_DEVICE
        // Navigation without the location permission has nothing to keep alive, and Android 14+ would throw
        if (!hasLocationPermission && sdk >= 34) return null
        return type
    }
}
