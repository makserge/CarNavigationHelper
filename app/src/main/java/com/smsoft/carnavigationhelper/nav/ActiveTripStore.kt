package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.trips.TripJournal
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The running route or EV trip as it is kept on disk, enough to calculate it again after a power cut. */
@Serializable
data class SavedTrip(
    val lat: Double,
    val lon: Double,
    /** An EV trip with charging stops, else a plain route. */
    val ev: Boolean = false,
    /** EV: the car stood at a charging stop. */
    val atStop: Boolean = false,
    val name: String? = null,
    /** EV: the name of the PlanMode. */
    val mode: String? = null,
    /** EV: battery level (0..1) when it was saved, measured or as planned. */
    val socFrac: Double? = null,
    /** The last time the trip was known to be running. */
    val savedAtMs: Long = 0L,
    /** Restores since the last one that ran well: a trip that crashes the app must not do so for ever. */
    val attempts: Int = 0,
) {
    val destination: RoutePoint get() = RoutePoint(lat, lon)
}

/** Decides whether a saved trip is still the trip of the driver. */
object TripResume {
    const val ROUTE_MAX_AGE_MS = 60 * 60_000L
    const val EV_DRIVING_MAX_AGE_MS = 2 * 60 * 60_000L

    /** At a charging stop the car is off for as long as it charges. */
    const val EV_STOP_MAX_AGE_MS = 12 * 60 * 60_000L

    /** A save this far in the future: one of the clocks was wrong, the age is unknown. */
    const val CLOCK_TOLERANCE_MS = 10 * 60_000L
    const val MAX_ATTEMPTS = 3

    /** Parked this close to the destination the trip is over, also without the arrival. */
    const val NEAR_DESTINATION_METERS = 300.0

    private fun maxAge(t: SavedTrip) = when {
        !t.ev -> ROUTE_MAX_AGE_MS
        t.atStop -> EV_STOP_MAX_AGE_MS
        else -> EV_DRIVING_MAX_AGE_MS
    }

    /**
     * First look, before a position is known. A clock behind the save passes: a box without a battery clock starts
     * in the past, and the time of the first position decides ([valid]).
     */
    fun worthTrying(t: SavedTrip, nowMs: Long): Boolean = t.attempts < MAX_ATTEMPTS && nowMs - t.savedAtMs <= maxAge(t)

    /** The final check, with the position and a time that is at least the time of that position. */
    fun valid(t: SavedTrip, nowMs: Long, position: RoutePoint): Boolean =
        nowMs - t.savedAtMs in -CLOCK_TOLERANCE_MS..maxAge(t) && position.distanceTo(t.destination) > NEAR_DESTINATION_METERS
}

/**
 * Keeps the running trip in the [journal] (atomic writes on a background thread). Cleared when the trip ends or is
 * stopped by the user, so what is found at the next start was cut off. Call from the main thread, except [load].
 */
class ActiveTripStore(
    private val journal: TripJournal,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var current: SavedTrip? = null
    private var attempts = 0
    private var clockBehindMs = 0L

    /** The time, corrected by the positions when the clock of the device is behind. */
    fun nowMs(): Long = clock() + clockBehindMs

    fun noteFixTime(fixTimeMs: Long) {
        clockBehindMs = (fixTimeMs - clock()).coerceAtLeast(0L)
    }

    fun save(trip: SavedTrip) = write(trip.copy(savedAtMs = nowMs(), attempts = attempts))

    fun load(): SavedTrip? {
        val text = journal.read() ?: return null
        val trip = runCatching { JSON.decodeFromString(SavedTrip.serializer(), text) }.getOrNull()
        return trip?.takeIf { it.lat in -90.0..90.0 && it.lon in -180.0..180.0 }
    }

    /** [trip] is being restored: counted on disk before anything can go wrong. Its age stays. */
    fun beginResume(trip: SavedTrip) {
        attempts = trip.attempts + 1
        write(trip.copy(attempts = attempts))
    }

    /** The app has run well for a while after a restore. */
    fun confirmResume() {
        attempts = 0
        current?.let { write(it.copy(attempts = 0)) }
    }

    fun clear() {
        current = null
        attempts = 0
        journal.clear()
    }

    private fun write(trip: SavedTrip) {
        current = trip
        journal.write(JSON.encodeToString(SavedTrip.serializer(), trip))
    }

    companion object {
        /** While driving the trip is saved again this often, so its age counts from the power cut. */
        const val REFRESH_MS = 60_000L
        private val JSON = Json { ignoreUnknownKeys = true }
    }
}
