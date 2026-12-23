package com.smsoft.carnavigationhelper.ui.map

import android.app.PendingIntent
import android.content.Context
import android.location.Location
import android.os.Looper
import org.maplibre.android.location.engine.LocationEngine
import org.maplibre.android.location.engine.LocationEngineCallback
import org.maplibre.android.location.engine.LocationEngineDefault
import org.maplibre.android.location.engine.LocationEngineRequest
import org.maplibre.android.location.engine.LocationEngineResult

/**
 * The location engine of the car arrow: the default engine of the map library, with every position passed through [adjust]
 * first (the arrow is put on the road while driving without a trip). [adjust] runs on the thread of the callback (the main
 * thread) and returns the position itself when nothing is to change.
 */
class SnappingLocationEngine(
    context: Context,
    private val adjust: (Location) -> Location,
) : LocationEngine {
    private val inner: LocationEngine = LocationEngineDefault.getDefaultLocationEngine(context.applicationContext)
    private val wrapped = HashMap<LocationEngineCallback<LocationEngineResult>, LocationEngineCallback<LocationEngineResult>>()

    private fun wrap(callback: LocationEngineCallback<LocationEngineResult>): LocationEngineCallback<LocationEngineResult> =
        object : LocationEngineCallback<LocationEngineResult> {
            override fun onSuccess(result: LocationEngineResult?) {
                val locations = result?.locations.orEmpty()
                if (locations.isEmpty()) return callback.onSuccess(result)
                callback.onSuccess(LocationEngineResult.create(locations.map { runCatching { adjust(it) }.getOrDefault(it) }))
            }

            override fun onFailure(exception: Exception) = callback.onFailure(exception)
        }

    override fun getLastLocation(callback: LocationEngineCallback<LocationEngineResult>) {
        inner.getLastLocation(wrap(callback))
    }

    override fun requestLocationUpdates(
        request: LocationEngineRequest,
        callback: LocationEngineCallback<LocationEngineResult>,
        looper: Looper?,
    ) {
        val w = synchronized(wrapped) { wrapped.getOrPut(callback) { wrap(callback) } }
        inner.requestLocationUpdates(request, w, looper)
    }

    override fun requestLocationUpdates(request: LocationEngineRequest, pendingIntent: PendingIntent?) {
        inner.requestLocationUpdates(request, pendingIntent)
    }

    override fun removeLocationUpdates(callback: LocationEngineCallback<LocationEngineResult>) {
        val w = synchronized(wrapped) { wrapped.remove(callback) }
        inner.removeLocationUpdates(w ?: callback)
    }

    override fun removeLocationUpdates(pendingIntent: PendingIntent?) {
        inner.removeLocationUpdates(pendingIntent)
    }
}
