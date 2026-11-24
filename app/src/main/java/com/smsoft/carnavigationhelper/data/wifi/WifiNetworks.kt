package com.smsoft.carnavigationhelper.data.wifi

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat

// Wi-Fi names (SSIDs). Android only shows names when precise location permission is granted and location is on.
// In the background (the automatic sync) Android 10+ also needs location "Allow all the time"
object WifiNetworks {

    fun hasLocationPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    // Before Android 10 the foreground grant also covers the background
    fun hasBackgroundLocationPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    // The Wi-Fi the phone is on. Unknown when it is on Wi-Fi (or a VPN that may run over Wi-Fi) but Android hides
    // the name, so the caller can tell "another network" from "can not tell"
    @Suppress("DEPRECATION")
    fun currentWifi(context: Context): CurrentWifi {
        val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        val capabilities = runCatching { connectivity?.getNetworkCapabilities(connectivity.activeNetwork) }.getOrNull()
            ?: return CurrentWifi.NotWifi
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        ) {
            return CurrentWifi.NotWifi
        }
        if (!hasLocationPermission(context)) return CurrentWifi.Unknown
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return CurrentWifi.Unknown
        val ssid = WifiRules.normalizeSsid(runCatching { wifi.connectionInfo?.ssid }.getOrNull())
        return if (ssid != null) CurrentWifi.Named(ssid) else CurrentWifi.Unknown
    }

    // Names of the Wi-Fi networks in range (from the last scan), sorted and without duplicates
    @Suppress("DEPRECATION")
    fun visibleNetworks(context: Context): List<String> {
        if (!hasLocationPermission(context)) return emptyList()
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return emptyList()
        val results = runCatching { wifi.scanResults }.getOrNull() ?: return emptyList()
        return results.mapNotNull { WifiRules.normalizeSsid(it.SSID) }.distinct().sorted()
    }

    // Asks for a fresh scan; WifiManager.SCAN_RESULTS_AVAILABLE_ACTION follows when it is done. Android limits this
    // (4 scans in 2 minutes for an app in the foreground) and may refuse, the cached results are shown meanwhile.
    // startScan needs CHANGE_WIFI_STATE (declared in the manifest; a normal permission granted at install)
    @Suppress("DEPRECATION")
    fun requestScan(context: Context): Boolean {
        if (!hasLocationPermission(context)) return false
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return false
        return runCatching { wifi.startScan() }.getOrDefault(false)
    }
}
