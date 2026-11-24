package com.smsoft.carnavigationhelper.data.transfer

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock

// Thermal status and the navigation service of this device (driving without the app's own navigation is not detected).
// Cheap to call: the navigation lookup is cached
class AndroidTransferSignals(context: Context) : SignalSource {
    private val app = context.applicationContext
    private var navAt = 0L
    private var navValue = false

    @Synchronized
    private fun navigationRunning(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (navAt != 0L && now - navAt < NAV_CACHE_MS) return navValue
        navAt = now
        navValue = runCatching {
            // Since Android 8 this lists only the services of this app, which is all that is needed here
            @Suppress("DEPRECATION")
            val services = app.getSystemService(ActivityManager::class.java)?.getRunningServices(100).orEmpty()
            services.any { it.service.className == NAV_SERVICE_CLASS }
        }.getOrDefault(false)
        return navValue
    }

    override fun current(): TransferSignals {
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { app.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: 0 }.getOrDefault(0)
        } else {
            0
        }
        return TransferSignals(thermalStatus = thermal, navigationActive = navigationRunning())
    }

    private companion object {
        const val NAV_CACHE_MS = 5_000L
        const val NAV_SERVICE_CLASS = "com.smsoft.carnavigationhelper.service.NavigationService"
    }
}
