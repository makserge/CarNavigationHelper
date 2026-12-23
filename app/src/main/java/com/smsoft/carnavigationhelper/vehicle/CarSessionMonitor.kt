package com.smsoft.carnavigationhelper.vehicle

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * "The car is closed" as far as this device can tell: the power from the car goes away, the device is shut down, the USB link to
 * the head unit (accessory or device) is detached, or the car display (Android Auto) is removed. Every one of them emits one item;
 * the polling guard drops all polling wishes on it. A false alarm only stops polling (a screen entered again asks anew).
 */
object CarSessionMonitor {
    fun events(context: Context): Flow<Unit> = callbackFlow {
        val app = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                runCatching { android.util.Log.i("CarSession", "car closed event: ${intent.action} extras=${HeadUnitLinkMonitor.extrasOf(intent.extras)}") }
                trySend(Unit)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_SHUTDOWN)
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        runCatching { androidx.core.content.ContextCompat.registerReceiver(app, receiver, filter, androidx.core.content.ContextCompat.RECEIVER_EXPORTED) }
        val displays = app.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {
                runCatching { android.util.Log.i("CarSession", "car closed event: display $displayId removed") }
                trySend(Unit)
            }
        }
        runCatching { displays?.registerDisplayListener(listener, Handler(Looper.getMainLooper())) }
        awaitClose {
            runCatching { app.unregisterReceiver(receiver) }
            runCatching { displays?.unregisterDisplayListener(listener) }
        }
    }
}

/** The device screen turns off: nobody looks at the data, polling is suspended unless a trip is navigating. */
object ScreenOffMonitor {
    fun events(context: Context): Flow<Unit> = callbackFlow {
        val app = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                runCatching { android.util.Log.i("CarSession", "screen off event") }
                trySend(Unit)
            }
        }
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                app, receiver, IntentFilter(Intent.ACTION_SCREEN_OFF), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        awaitClose { runCatching { app.unregisterReceiver(receiver) } }
    }
}
