package com.smsoft.carnavigationhelper.vehicle.export

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.smsoft.carnavigationhelper.data.wifi.WifiGate
import com.smsoft.carnavigationhelper.data.wifi.WifiNetworks
import com.smsoft.carnavigationhelper.data.wifi.WifiRules
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import com.smsoft.carnavigationhelper.trips.TripUploadScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Pure decisions of the "joined the home Wi-Fi" trigger. */
object HomeWifiRules {
    /** An unmetered Wi-Fi network that was not there before, and the Wi-Fi chosen for the sync (blank = any) says go. */
    fun shouldFire(wasUnmetered: Boolean, nowUnmetered: Boolean, gate: WifiGate, nowMs: Long, lastFireMs: Long, minGapMs: Long = MIN_GAP_MS): Boolean =
        !wasUnmetered && nowUnmetered && gate == WifiGate.SYNC && (lastFireMs == 0L || nowMs - lastFireMs >= minGapMs)

    const val MIN_GAP_MS = 60_000L
}

/**
 * Uploads the queued trips and vehicle rows when the phone joins the home Wi-Fi (an unmetered Wi-Fi; with a chosen sync Wi-Fi only that one).
 * The add-on lives on the LAN, so this is the moment the queue can be emptied. Started once from the application.
 */
class HomeWifiTrigger(
    private val context: Context,
    private val preferences: UserPreferencesRepository,
    private val settings: VehicleExportSettings,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var started = false

    @Volatile
    private var wasUnmetered = false

    @Volatile
    private var lastFireMs = 0L

    @Synchronized
    fun start() {
        if (started) return
        started = true
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) {
                    wasUnmetered = false
                    return
                }
                // Decided once per join; while the name of the Wi-Fi cannot be read yet, the next change of the capabilities asks again
                if (!wasUnmetered) scope.launch { evaluate() }
            }

            override fun onLost(network: Network) {
                wasUnmetered = false
            }
        }
        try {
            manager.registerNetworkCallback(request, callback)
        } catch (_: Exception) {
            // No permission or no service: the periodic work still uploads
        }
    }

    private suspend fun evaluate() {
        val wanted = preferences.syncWifiFlow.first()
        val gate = WifiRules.gate(wanted, WifiNetworks.currentWifi(context))
        if (gate == WifiGate.UNKNOWN) return
        val was = wasUnmetered
        wasUnmetered = true
        val now = System.currentTimeMillis()
        if (!HomeWifiRules.shouldFire(was, true, gate, now, lastFireMs)) return
        lastFireMs = now
        TripUploadScheduler.uploadOnWifi(context)
        if (settings.enabled.value) VehicleExportScheduler.uploadOnWifi(context)
    }
}
