package com.smsoft.carnavigationhelper.ui.theme

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.smsoft.carnavigationhelper.nav.ColourMode
import com.smsoft.carnavigationhelper.nav.DayNight
import com.smsoft.carnavigationhelper.nav.NavigationController
import com.smsoft.carnavigationhelper.nav.RoutePoint
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn

/**
 * The one day / night state of the app: it drives the map style, the cards over the map and the Material theme
 * together. From the setting "Map and interface colours"; "Automatic" goes by the sun at the last known position
 * ([DayNight]), evaluated again every minute and with every new position of a running navigation.
 */
@HiltViewModel
class DayNightViewModel @Inject constructor(
    preferences: UserPreferencesRepository,
    controller: NavigationController,
    @param:ApplicationContext private val context: Context,
) : ViewModel() {
    private var lastPosition: RoutePoint? = null
    private var previous: Boolean? = null

    private val minutes = flow {
        while (true) {
            emit(Unit)
            delay(DayNight.RECHECK_MS)
        }
    }

    /** True for night colours, false for day, null while nothing is known: then the system theme decides. */
    val night: StateFlow<Boolean?> = combine(preferences.colourModeFlow, controller.lastFix, minutes) { tag, fix, _ ->
        val mode = ColourMode.fromTag(tag)
        // The position of the running navigation, else the last one the system knows, else the last one seen here
        val position = fix?.point ?: (if (mode == ColourMode.AUTO) systemPosition() else null) ?: lastPosition
        if (position != null) lastPosition = position
        // The hysteresis only belongs to the automatic mode
        if (mode != ColourMode.AUTO) previous = null
        val result = DayNight.night(mode, position, System.currentTimeMillis(), previous)
        if (mode == ColourMode.AUTO) previous = result
        result
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // The newest last known location of any provider; nothing is switched on for it
    private fun systemPosition(): RoutePoint? {
        val granted = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            .any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
        if (!granted) return null
        return try {
            val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
            manager.getProviders(true)
                .mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }
                .maxByOrNull { it.time }
                ?.let { RoutePoint(it.latitude, it.longitude) }
        } catch (_: SecurityException) {
            null
        }
    }
}
