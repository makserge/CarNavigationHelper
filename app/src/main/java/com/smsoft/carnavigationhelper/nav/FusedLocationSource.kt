package com.smsoft.carnavigationhelper.nav

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * [LocationSource] on the fused location provider, one update per second. While it is silent the plain GPS provider
 * (which needs no Play services) fills in, and the fused request is made again. Needs the location permission.
 */
class FusedLocationSource(context: Context) : LocationSource {
    private val manager = context.applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private val client = LocationServices.getFusedLocationProviderClient(context.applicationContext)

    @SuppressLint("MissingPermission")
    override suspend fun lastLocation(): LocationFix? = suspendCancellableCoroutine { cont ->
        try {
            client.lastLocation
                .addOnSuccessListener { l -> cont.resume(l?.let { fix(it) }) }
                .addOnFailureListener { cont.resume(null) }
        } catch (_: SecurityException) {
            cont.resume(null)
        }
    }

    @SuppressLint("MissingPermission")
    override fun updates(): Flow<LocationFix> = callbackFlow {
        val arbiter = FixArbiter(SystemClock.elapsedRealtime())
        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                arbiter.onFused(SystemClock.elapsedRealtime())
                result.locations.forEach { trySend(fix(it)) }
            }
        }
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1_000L)
            .setMinUpdateIntervalMillis(500L)
            .build()
        try {
            client.requestLocationUpdates(request, callback, Looper.getMainLooper())
        } catch (e: SecurityException) {
            close(e)
        }
        // All methods are overridden: before Android 11 the system calls them without a default implementation
        val gps = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (arbiter.useGps(SystemClock.elapsedRealtime())) trySend(fix(location))
            }
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        }
        try {
            manager?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, gps, Looper.getMainLooper())
        } catch (_: Exception) {
            // No GPS provider or only the coarse permission: the fused provider alone
        }
        // A request that failed later inside Play services, or a provider that died, shows as silence: ask again
        launch {
            while (true) {
                delay(CHECK_MS)
                val now = SystemClock.elapsedRealtime()
                if (!arbiter.requestAgain(now)) continue
                arbiter.onRequested(now)
                try {
                    // The same callback replaces its old request
                    client.requestLocationUpdates(request, callback, Looper.getMainLooper())
                } catch (_: Exception) {
                    // Tried again after the next pause
                }
            }
        }
        awaitClose {
            client.removeLocationUpdates(callback)
            try {
                manager?.removeUpdates(gps)
            } catch (_: Exception) {
            }
        }
    }

    private fun fix(l: Location) = LocationFix(RoutePoint(l.latitude, l.longitude), speed(l), l.time, accuracy(l), bearing(l))

    private fun speed(l: android.location.Location): Float? = if (l.hasSpeed()) l.speed else null

    private fun accuracy(l: android.location.Location): Float? = if (l.hasAccuracy()) l.accuracy else null

    private fun bearing(l: android.location.Location): Float? = if (l.hasBearing()) l.bearing else null

    private companion object {
        const val CHECK_MS = 5_000L
    }
}
