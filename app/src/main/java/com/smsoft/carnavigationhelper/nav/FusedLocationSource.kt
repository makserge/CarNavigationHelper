package com.smsoft.carnavigationhelper.nav

import android.annotation.SuppressLint
import android.content.Context
import android.os.Looper
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** [LocationSource] on the fused location provider, one update per second. Needs the location permission. */
class FusedLocationSource(context: Context) : LocationSource {
    private val client = LocationServices.getFusedLocationProviderClient(context.applicationContext)

    @SuppressLint("MissingPermission")
    override suspend fun lastLocation(): LocationFix? = suspendCancellableCoroutine { cont ->
        try {
            client.lastLocation
                .addOnSuccessListener { l -> cont.resume(l?.let { LocationFix(RoutePoint(it.latitude, it.longitude), speed(it), it.time, accuracy(it), bearing(it)) }) }
                .addOnFailureListener { cont.resume(null) }
        } catch (_: SecurityException) {
            cont.resume(null)
        }
    }

    @SuppressLint("MissingPermission")
    override fun updates(): Flow<LocationFix> = callbackFlow {
        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                result.locations.forEach {
                    trySend(LocationFix(RoutePoint(it.latitude, it.longitude), speed(it), it.time, accuracy(it), bearing(it)))
                }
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
        awaitClose { client.removeLocationUpdates(callback) }
    }

    private fun speed(l: android.location.Location): Float? = if (l.hasSpeed()) l.speed else null

    private fun accuracy(l: android.location.Location): Float? = if (l.hasAccuracy()) l.accuracy else null

    private fun bearing(l: android.location.Location): Float? = if (l.hasBearing()) l.bearing else null
}
