package com.smsoft.carnavigationhelper.nav

import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext

/**
 * AARE's provider content://net.prototux.aare.gps: call("setSource", "car" | "bn220") saves the source in AARE and
 * returns {"source": <the saved one>}. AARE checks that the caller is this app.
 */
class AareCarPositionGate(private val context: Context) : CarPositionGate {
    override suspend fun apply(source: GpsSource): GpsSourceStatus = withContext(Dispatchers.IO) {
        if (!installed()) return@withContext GpsSourceStatus.NO_AARE
        val reply: Bundle? = try {
            context.contentResolver.call(URI, METHOD, source.tag, null)
        } catch (e: Exception) {
            // An AARE without the provider (IllegalArgumentException), or one that refuses this app
            Log.w("CarNav", "AARE did not take the GPS source", e)
            null
        }
        if (reply?.getString(KEY_SOURCE) == source.tag) GpsSourceStatus.APPLIED else GpsSourceStatus.REFUSED
    }

    private fun installed(): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private companion object {
        const val PACKAGE = "net.prototux.aare"
        val URI: Uri = Uri.parse("content://net.prototux.aare.gps")
        const val METHOD = "setSource"
        const val KEY_SOURCE = "source"
    }
}

/** Whether the boot script found the BN-220 ([GpsSourceRules.DETECTED_KEY]), followed as it changes. */
fun bn220Detected(context: Context): Flow<Boolean> = callbackFlow {
    val resolver = context.applicationContext.contentResolver
    fun send() {
        trySend(GpsSourceRules.detected(runCatching { Settings.Global.getString(resolver, GpsSourceRules.DETECTED_KEY) }.getOrNull()))
    }
    val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = send()
    }
    resolver.registerContentObserver(Settings.Global.getUriFor(GpsSourceRules.DETECTED_KEY), false, observer)
    send()
    awaitClose { resolver.unregisterContentObserver(observer) }
}.conflate().distinctUntilChanged()
