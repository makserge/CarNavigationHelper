package com.smsoft.carnavigationhelper.vehicle

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.util.Log
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * "The head unit shows the box" (2026-12-14 car test, report android-auto-lock-signal section 4). The box talks to the head unit through its own
 * native Android Auto stack; when the owner leaves, the head unit drops the session about 4 s after the last touch: the USB gadget goes "not
 * attached" (USB_STATE connected=false), the vendor broadcast com.suding.main.ACTION_RPLAY_CONNECT_STATE carries 0, and the vendor properties
 * sys.suding.rplay.connected / sys.suding.reverse.connect go to 0. All three come back when the head unit is back.
 *
 * shown(): false = the head unit does NOT show the box (lost), true = it does, null = this device cannot tell (a phone, another box, nothing read
 * yet). null never has an effect: the signal can only take permission away, never give it.
 */
object HeadUnitLinkMonitor {
    const val TAG = "HeadUnit"
    const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"
    const val ACTION_RPLAY = "com.suding.main.ACTION_RPLAY_CONNECT_STATE"
    val PROPERTIES = listOf("sys.suding.rplay.connected", "sys.suding.reverse.connect")
    const val POLL_MS = 2_000L

    // ---- pure mapping (unit-tested) ----

    /** USB_STATE extra "connected": the gadget is attached to the head unit. null = no such extra. */
    fun usbState(connected: Boolean?): Boolean? = connected

    /** One value of a vendor status: "0" / 0 / false = lost, "1" / 1 / true = shown, anything else unknown (nothing is guessed). */
    fun zeroOne(v: Any?): Boolean? = when (v) {
        is Boolean -> v
        is Int -> if (v == 0) false else if (v == 1) true else null
        is Long -> if (v == 0L) false else if (v == 1L) true else null
        is String -> if (v.trim() == "0") false else if (v.trim() == "1") true else null
        else -> null
    }

    /** Is this extra key one that may carry the connection state: its name contains "connect" or "status". */
    fun stateKey(key: String): Boolean = key.lowercase().let { "connect" in it || "status" in it }

    /** The vendor broadcast's state from its extras (key -> value): the first matching key that holds 0 or 1; 0 wins over 1. null = none. */
    fun vendorState(extras: Map<String, Any?>): Boolean? {
        val found = extras.filter { stateKey(it.key) }.mapNotNull { zeroOne(it.value) }
        return if (found.isEmpty()) null else found.all { it }
    }

    /** The vendor properties (raw strings, "" or null = unreadable / unset): any "0" = lost, else "1" present = shown, else unknown. */
    fun propertyState(values: List<String?>): Boolean? {
        val s = values.map { zeroOne(it) }
        return if (s.any { it == false }) false else if (s.any { it == true }) true else null
    }

    /**
     * Combine: lost when USB connected=false OR the vendor broadcast OR the properties say 0; shown only when USB says connected=true and nothing
     * says 0; unknown otherwise (USB not known and nothing says 0).
     */
    fun combine(usb: Boolean?, vendor: Boolean?, props: Boolean?): Boolean? = when {
        usb == false || vendor == false || props == false -> false
        usb == true -> true
        else -> null
    }

    // ---- the Android side ----

    fun extrasOf(b: Bundle?): Map<String, Any?> {
        if (b == null) return emptyMap()
        val m = LinkedHashMap<String, Any?>()
        for (k in b.keySet()) {
            @Suppress("DEPRECATION")
            m[k] = b.get(k)
        }
        return m
    }

    private fun readProperty(name: String): String? = try {
        val c = Class.forName("android.os.SystemProperties")
        (c.getMethod("get", String::class.java, String::class.java).invoke(null, name, "") as? String)?.takeIf { it.isNotEmpty() }
    } catch (_: Throwable) {
        null
    }

    fun shown(context: Context): Flow<Boolean?> = callbackFlow {
        val app = context.applicationContext
        val lock = Any()
        var usb: Boolean? = null
        var vendor: Boolean? = null
        var props: Boolean? = null
        fun publish(source: String) {
            val v = synchronized(lock) { combine(usb, vendor, props) }
            trySend(v)
            log("shown=$v after $source (usb=$usb vendor=$vendor props=$props)")
        }

        val usbReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val extras = extrasOf(intent.extras)
                val connected = extras["connected"] as? Boolean
                log("USB_STATE extras=$extras")
                synchronized(lock) { usb = usbState(connected) }
                publish("USB_STATE")
            }
        }
        val vendorReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                // Every extra is logged; only a numeric / boolean extra named like connect / status that holds 0 or 1 counts (nothing else is guessed)
                val extras = extrasOf(intent.extras)
                log("RPLAY_CONNECT_STATE flags=0x${Integer.toHexString(intent.flags)} extras=$extras")
                synchronized(lock) { vendor = vendorState(extras) }
                publish("RPLAY_CONNECT_STATE")
            }
        }
        // USB_STATE is sticky: the first registration returns the current value
        val sticky = runCatching {
            androidx.core.content.ContextCompat.registerReceiver(app, usbReceiver, IntentFilter(ACTION_USB_STATE), androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        }.getOrNull()
        if (sticky != null) {
            val extras = extrasOf(sticky.extras)
            log("USB_STATE (sticky) extras=$extras")
            synchronized(lock) { usb = usbState(extras["connected"] as? Boolean) }
        }
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(app, vendorReceiver, IntentFilter(ACTION_RPLAY), androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        }
        val poller = launch {
            var last: List<String?>? = null
            while (true) {
                val raw = PROPERTIES.map { readProperty(it) }
                if (raw != last) {
                    last = raw
                    log("properties ${PROPERTIES.zip(raw)}")
                    synchronized(lock) { props = propertyState(raw) }
                    publish("properties")
                }
                delay(POLL_MS)
            }
        }
        publish("start")
        awaitClose {
            poller.cancel()
            runCatching { app.unregisterReceiver(usbReceiver) }
            runCatching { app.unregisterReceiver(vendorReceiver) }
        }
    }.distinctUntilChanged()

    private fun log(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }
}
