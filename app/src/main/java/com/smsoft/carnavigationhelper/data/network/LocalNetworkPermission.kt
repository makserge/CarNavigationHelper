package com.smsoft.carnavigationhelper.data.network

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

// Android 17 (API 37) blocks the local network (the add-on at 192.168.x.x, cyp in the car) for an app that targets
// API 37 until the user allows it. It covers both directions: the app's own connections out (content sync) and the
// connections it accepts (second sync server). A blocked connection only times out, nothing says why. The runtime
// permission is in the "Nearby devices" group. Earlier Android has no such permission and asks for nothing: INTERNET
// is enough there. Tied to targetSdk 37 (gradle/libs.versions.toml): an app that targets 36 would not need it
object LocalNetworkPermission {
    // Manifest.permission.ACCESS_LOCAL_NETWORK, as text so that it needs no API 37 constant at the call sites
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

    // The first Android version that has the permission and enforces it
    private const val FIRST_SDK = 37

    fun isRequired(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt >= FIRST_SDK

    // True where Android asks for nothing, or the user allowed it. Safe to call from any thread
    fun isGranted(context: Context): Boolean =
        !isRequired() ||
            ContextCompat.checkSelfPermission(context, PERMISSION) == PackageManager.PERMISSION_GRANTED
}
