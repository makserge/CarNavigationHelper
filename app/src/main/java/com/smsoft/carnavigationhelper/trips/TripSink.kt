package com.smsoft.carnavigationhelper.trips

/**
 * Takes a finished trip from the [TripRecorder], puts it in the queue and only then lets go of the journal copy.
 * Disk access: call [handle] off the main thread ([TripModule] runs it on a single IO thread, in order).
 */
class TripSink(
    private val store: TripStore,
    private val journal: TripJournal?,
    /** Called with a log line (no coordinates) when a trip can never be stored. */
    private val onRejected: (String) -> Unit = {},
    /** Called after a trip was stored (the module schedules the upload); last, so a trailing lambda is this one. */
    private val onStored: () -> Unit = {},
) {
    companion object {
        /** The log line for a rejected trip: its id and the reason only, never positions. */
        fun rejectionMessage(tripId: String, reason: String): String {
            val hint = if (reason == "time out of range") " (the GPS clock is outside 2000-2100, bad GPS time?)" else ""
            return "Trip $tripId rejected, not stored: $reason$hint"
        }
    }

    /** True when the trip is in the queue. On false a valid trip stays in the journal for the next start. */
    fun handle(trip: Trip): Boolean {
        val problem = TripSerializer.validate(trip)
        if (problem != null) {
            onRejected(rejectionMessage(trip.id, problem))
            // Can never be stored: it must not come back from the journal at every start
            journal?.clearIfTrip(trip.id)
            return false
        }
        val stored = store.add(trip)
        if (stored) {
            journal?.clearIfTrip(trip.id)
            onStored()
        }
        return stored
    }

    /** At app start: a trip left open by a kill is finished at its last journaled fix and queued. */
    fun recoverOpenTrip(vehicle: String? = null): Boolean {
        val j = journal ?: return false
        val trip = TripRecorder.recover(j, vehicle) ?: return false
        return handle(trip)
    }
}
