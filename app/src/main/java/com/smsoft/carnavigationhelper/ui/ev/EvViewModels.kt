package com.smsoft.carnavigationhelper.ui.ev

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.smsoft.carnavigationhelper.nav.RoutePoint
import com.smsoft.carnavigationhelper.nav.ev.EvTripController
import com.smsoft.carnavigationhelper.nav.ev.EvVehicleChoice
import com.smsoft.carnavigationhelper.nav.ev.OperatorPreferences
import com.smsoft.carnavigationhelper.nav.ev.PlanMode
import com.smsoft.carnavigationhelper.nav.ev.data.EvPreferencesRepository
import com.smsoft.carnavigationhelper.nav.ev.data.OperatorListing
import com.smsoft.carnavigationhelper.nav.ev.data.SqliteChargerSource
import com.smsoft.carnavigationhelper.nav.ev.data.listing
import com.smsoft.carnavigationhelper.vehicle.LinkState
import com.smsoft.carnavigationhelper.vehicle.VehicleLink
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** The EV trip over the map: availability of the option, the plan preview and the controls. */
@HiltViewModel
class EvTripViewModel @Inject constructor(
    private val controller: EvTripController,
    link: VehicleLink,
    evPreferences: EvPreferencesRepository,
) : ViewModel() {
    val state = controller.state

    /** The EV trip option is offered when the vehicle is connected (live or mock data) or the user turned it on. */
    val available: StateFlow<Boolean> = combine(link.connectionState, evPreferences.enabled) { conn, on ->
        evOffered(conn == LinkState.CONNECTED, on)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun prepare(destination: RoutePoint, name: String?) = controller.prepare(destination, name)
    fun setMode(mode: PlanMode) = controller.setMode(mode)
    fun setSoc(percent: Double) = controller.setManualSoc(percent)
    fun useLastKnownSoc() = controller.useLastKnownSoc()
    fun start() = controller.start()
    fun continueTrip() = controller.continueTrip()
    fun cancel() = controller.cancel()
}

/** The EV rows of the settings: enable switch and car battery. */
@HiltViewModel
class EvSettingsViewModel @Inject constructor(
    private val repo: EvPreferencesRepository,
) : ViewModel() {
    val enabled = repo.enabled
    val vehicle = repo.vehicle
    val battery = repo.battery
    val maxChargePercent = repo.maxChargeFrac.map { Math.round(it * 100).toInt() }

    fun setMaxChargePercent(percent: Int) {
        viewModelScope.launch { repo.setMaxChargePercent(percent) }
    }

    val homePrice = repo.homePriceEurPerKwh

    /** Saves the typed home price (blank removes it). False for an invalid text (nothing is saved). */
    fun setHomePrice(text: String): Boolean {
        val r = com.smsoft.carnavigationhelper.nav.ev.HomePrice.parse(text)
        if (r !is com.smsoft.carnavigationhelper.nav.ev.OperatorPrefsEdit.Parsed.Value) return false
        viewModelScope.launch { repo.setHomePriceEurPerKwh(r.v) }
        return true
    }

    fun setEnabled(on: Boolean) {
        viewModelScope.launch { repo.setEnabled(on) }
    }

    /** Saves the typed net capacity when it is a whole number of 1..999 kWh. An empty text removes it. False for an invalid text. */
    fun setCustomKwh(text: String): Boolean {
        if (text.isBlank()) {
            viewModelScope.launch { repo.setCustomKwh(null) }
            return true
        }
        val kwh = com.smsoft.carnavigationhelper.nav.ev.BatteryCapacity.parse(text) ?: return false
        viewModelScope.launch { repo.setCustomKwh(kwh) }
        return true
    }

    /** A preset replaces any custom capacity (which would otherwise still win). */
    fun setVehicle(v: EvVehicleChoice) {
        viewModelScope.launch {
            repo.setVehicle(v)
            repo.setCustomKwh(null)
        }
    }
}

/** The Preferred operators screen. Edits apply to the in-memory copy at once and are written in order. */
@HiltViewModel
class OperatorsViewModel @Inject constructor(
    private val repo: EvPreferencesRepository,
    private val chargers: SqliteChargerSource,
) : ViewModel() {
    /** null until the stored preferences are loaded. */
    val prefs = MutableStateFlow<OperatorPreferences?>(null)
    val listing = MutableStateFlow<OperatorListing?>(null)

    init {
        viewModelScope.launch { prefs.value = repo.operatorPrefs.first() }
        viewModelScope.launch { listing.value = withContext(Dispatchers.IO) { chargers.listing() } }
    }

    fun edit(change: (OperatorPreferences) -> OperatorPreferences) {
        val current = prefs.value ?: return
        val next = change(current)
        if (next == current) return
        prefs.value = next
        viewModelScope.launch { repo.saveOperatorPrefs(next) }
    }
}

/** The EV trip choice is shown when the setting is on (the default) or a vehicle link is connected (mock counts). */
fun evOffered(linkConnected: Boolean, settingOn: Boolean): Boolean = settingOn || linkConnected
