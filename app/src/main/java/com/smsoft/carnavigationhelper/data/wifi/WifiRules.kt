package com.smsoft.carnavigationhelper.data.wifi

// The Wi-Fi the phone is on, as far as the app can tell
sealed interface CurrentWifi {
    data class Named(val ssid: String) : CurrentWifi
    // Not on Wi-Fi (for example Ethernet, or no network)
    data object NotWifi : CurrentWifi
    // On Wi-Fi, but Android hides the name: no location permission, no background location while the app is in the
    // background, or location turned off
    data object Unknown : CurrentWifi
}

// What the automatic sync does on the current network when a specific Wi-Fi is chosen
enum class WifiGate {
    // On the chosen network: sync
    SYNC,
    // On another network: nothing to do until the next run
    SKIP,
    // The name can not be read: never sync on a network that may not be the chosen one, try again soon and say why
    UNKNOWN,
}

// Pure decisions about Wi-Fi names, kept apart so they can be unit-tested without Android
object WifiRules {
    // What Android reports when it hides the name (WifiManager.UNKNOWN_SSID)
    private const val UNKNOWN_SSID = "<unknown ssid>"

    // WifiInfo.getSSID() puts a UTF-8 name in double quotes; a name it could not decode comes as hex without quotes
    fun normalizeSsid(raw: String?): String? {
        val ssid = raw?.removeSurrounding("\"") ?: return null
        return if (ssid.isBlank() || ssid == UNKNOWN_SSID) null else ssid
    }

    // wanted is the chosen network; blank = any Wi-Fi, which the worker does not check here
    fun gate(wanted: String, current: CurrentWifi): WifiGate = when {
        wanted.isBlank() -> WifiGate.SYNC
        current is CurrentWifi.Named -> if (current.ssid == wanted) WifiGate.SYNC else WifiGate.SKIP
        current is CurrentWifi.NotWifi -> WifiGate.SKIP
        else -> WifiGate.UNKNOWN
    }

    // With "Any Wi-Fi" the automatic sync sends the token to the add-on address on every Wi-Fi the phone joins;
    // over plain http anyone on such a network can read it
    fun tokenSentInClear(url: String, wifi: String): Boolean =
        wifi.isBlank() && url.trim().startsWith("http://", ignoreCase = true)
}
