package com.smsoft.carnavigationhelper.vehicle.ble

// Runtime permissions of the BLE client per Android version (manifest: BLUETOOTH_SCAN with neverForLocation and
// BLUETOOTH_CONNECT from API 31; legacy BLUETOOTH / BLUETOOTH_ADMIN with maxSdkVersion 30; location for scanning on
// API 30 and older). sdk is passed in so this is unit-tested on the JVM.
object BlePermissions {
    const val SCAN = "android.permission.BLUETOOTH_SCAN"
    const val CONNECT = "android.permission.BLUETOOTH_CONNECT"
    const val FINE_LOCATION = "android.permission.ACCESS_FINE_LOCATION"

    // Needed to scan (pairing): API 31+ scan and connect (reading the name, bonding); older: location
    fun forScan(sdk: Int): List<String> = if (sdk >= 31) listOf(SCAN, CONNECT) else listOf(FINE_LOCATION)

    // Needed to connect to a bonded adapter: API 31+ connect; older: nothing at run time (BLUETOOTH is install time)
    fun forConnect(sdk: Int): List<String> = if (sdk >= 31) listOf(CONNECT) else emptyList()
}
