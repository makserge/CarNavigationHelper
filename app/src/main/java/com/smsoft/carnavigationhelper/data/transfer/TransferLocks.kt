package com.smsoft.carnavigationhelper.data.transfer

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.io.Closeable

// The Wi-Fi lock and the CPU wake lock of a transfer that runs without the screen. Without them the Wi-Fi radio goes
// into power save (frames wait for the next beacon) and the CPU may sleep between packets.
// Wi-Fi mode: WIFI_MODE_FULL_HIGH_PERF keeps the radio awake whatever the app does (works up to Android 13);
// WIFI_MODE_FULL_LOW_LATENCY is only honoured with the screen on and the app in front, so it is the choice only where
// HIGH_PERF no longer does anything (Android 14+). Both locks are held only while the transfer runs; the wake lock
// has a timeout that progress renews.
class TransferLocks(context: Context, private val name: String) : Closeable {
    private val app = context.applicationContext
    private var wifi: WifiManager.WifiLock? = null
    private var wake: PowerManager.WakeLock? = null
    private var lastRefresh = 0L

    @Synchronized
    fun acquire() {
        if (wake == null) {
            wake = runCatching {
                app.getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "carnavigationhelper:$name")
                    ?.also {
                        it.setReferenceCounted(false)
                        it.acquire(WAKE_LOCK_MS)
                        lastRefresh = SystemClock.elapsedRealtime()
                    }
            }.getOrNull()
        }
        if (wifi == null) {
            wifi = runCatching {
                @Suppress("DEPRECATION")
                val mode = wifiMode(Build.VERSION.SDK_INT)
                app.getSystemService(WifiManager::class.java)
                    ?.createWifiLock(mode, "carnavigationhelper:$name")
                    ?.also {
                        it.setReferenceCounted(false)
                        it.acquire()
                    }
            }.getOrNull()
        }
        TransferLog.log("locks", "$name acquired wake=${wake != null} wifi=${wifi != null} mode=${wifiMode(Build.VERSION.SDK_INT)}")
    }

    // Renews the wake lock's timeout (cheap to call often)
    @Synchronized
    fun refresh() {
        val lock = wake ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRefresh < WAKE_LOCK_MS / 2) return
        lastRefresh = now
        runCatching { lock.acquire(WAKE_LOCK_MS) }
    }

    @Synchronized
    override fun close() {
        runCatching { if (wake?.isHeld == true) wake?.release() }
        runCatching { if (wifi?.isHeld == true) wifi?.release() }
        if (wake != null || wifi != null) TransferLog.log("locks", "$name released")
        wake = null
        wifi = null
    }

    companion object {
        const val WAKE_LOCK_MS = 10L * 60 * 1000

        @Suppress("DEPRECATION")
        fun wifiMode(sdk: Int): Int =
            if (sdk >= 34) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
    }
}
