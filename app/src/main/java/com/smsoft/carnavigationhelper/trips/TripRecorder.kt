package com.smsoft.carnavigationhelper.trips

import com.smsoft.carnavigationhelper.nav.LocationFix
import com.smsoft.carnavigationhelper.nav.Polyline
import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Where the open trip is written regularly, so a crash or kill does not lose it. The journal of a finished trip stays
 * until the trip is safely in the queue ([clearIfTrip]): clearing it earlier would lose the trip on a failed write.
 */
interface TripJournal {
    fun write(text: String)
    fun read(): String?
    fun clear()

    /** Clears the journal when it holds the trip [id] (a newer open trip's journal stays). */
    fun clearIfTrip(id: String) {
        if (read()?.let { journalHasId(it, id) } == true) clear()
    }
}

internal fun journalHasId(text: String, id: String): Boolean = text.contains("\"id\":\"$id\"")

/**
 * The journal in a file. Writes and clears run on a single background thread in order (the caller is the main
 * thread: a write every 30 s must not touch the disk there); the file itself is replaced atomically.
 */
class FileTripJournal(
    private val file: File,
    private val executor: Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "trip-journal").apply { isDaemon = true } },
) : TripJournal {
    private val lock = Any()

    override fun write(text: String) {
        executor.execute { synchronized(lock) { AtomicFiles.write(file, text) } }
    }

    override fun read(): String? = synchronized(lock) {
        runCatching { if (file.exists()) file.readText(Charsets.UTF_8) else null }.getOrNull()
    }

    override fun clear() {
        executor.execute { synchronized(lock) { runCatching { file.delete() } } }
    }

    // Runs after the writes queued before it, so a late write can not bring the journal back
    override fun clearIfTrip(id: String) {
        executor.execute {
            synchronized(lock) {
                val text = runCatching { if (file.exists()) file.readText(Charsets.UTF_8) else null }.getOrNull()
                if (text != null && journalHasId(text, id)) runCatching { file.delete() }
            }
        }
    }
}

@Serializable
internal data class OpenTrip(
    val id: String,
    val startMs: Long,
    val lastMs: Long,
    val startLat: Double,
    val startLon: Double,
    val endLat: Double,
    val endLon: Double,
    val distanceM: Double,
    val shape: String?,
    val socStart: Double? = null,
    val odometerStart: Double? = null,
    val counterStart: Double? = null,
    val tempStart: Double? = null,
    /** The car was charged during the trip: the energy of the trip can not be told. */
    val charged: Boolean = false,
)

/**
 * Records the trip while own navigation is Navigating. [begin] when navigation starts, [onFix] for every location
 * update, [finish] on arrival or stop. Short trips (under 300 m or 60 s) are dropped; a finished trip goes to [onTrip].
 * Not thread safe: call from one thread (the navigation scope).
 */
class TripRecorder(
    private val energy: TripEnergySource = NoEnergySource,
    private val journal: TripJournal? = null,
    private val vehicle: String? = null,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val onTrip: (Trip) -> Unit = {},
) {
    private var active = false
    private var id = ""
    private var startMs = 0L
    private var lastMs = 0L
    private var lastPoint: RoutePoint? = null
    private var startPoint: RoutePoint? = null
    private var distanceM = 0.0
    private var jumps = 0
    private var lastJournalMs = 0L
    private val kept = ArrayList<RoutePoint>()
    private var startEnergy: EnergySnapshot? = null
    private var charged = false
    private var lastSampleMs: Long? = null

    // The SOC a later rise is measured from, with the odometer and GPS distance at that moment
    private class SocMark(val soc: Double, val odometerKm: Double?, val distanceM: Double)
    private var socMark: SocMark? = null

    val isRecording: Boolean get() = active

    fun begin() {
        if (active) finish()
        active = true
        id = newId()
        startMs = 0L
        lastMs = 0L
        lastPoint = null
        startPoint = null
        distanceM = 0.0
        jumps = 0
        lastJournalMs = 0L
        kept.clear()
        charged = false
        lastSampleMs = null
        socMark = null
        startEnergy = startValues()
        startEnergy?.let { checkCharging(it) }
    }

    fun onFix(fix: LocationFix) {
        if (!active) return
        // Before the filters below: the car stands still while it charges
        sampleCharging(fix.timeMs)
        val acc = fix.accuracyM
        if (acc != null && acc > MAX_ACCURACY_M) return
        val p = fix.point
        val last = lastPoint
        if (last == null) {
            startMs = fix.timeMs
            startPoint = p
            lastPoint = p
            lastMs = fix.timeMs
            lastJournalMs = fix.timeMs
            kept += p
            // The car link may have come up after begin(): take the start values at the first fix (null keeps earlier ones)
            startValues()?.let { startEnergy = it }
            return
        }
        if (startEnergy == null && fix.timeMs - startMs <= START_SNAPSHOT_RETRY_MS) startEnergy = startValues()
        val dt = (fix.timeMs - lastMs) / 1000.0
        if (dt <= 0.0) return
        val d = last.distanceTo(p)
        if (d / dt > MAX_SPEED_MPS) {
            // A position jump. Several in a row mean the car really is there (or the first fix was wrong)
            jumps++
            if (jumps >= MAX_JUMPS) {
                lastPoint = p
                lastMs = fix.timeMs
                kept += p
                jumps = 0
            }
            return
        }
        jumps = 0
        if (d < MIN_STEP_M) return
        distanceM += d
        lastPoint = p
        lastMs = fix.timeMs
        if (kept.last().distanceTo(p) >= SHAPE_STEP_M) kept += p
        if (fix.timeMs - lastJournalMs >= JOURNAL_INTERVAL_MS) {
            lastJournalMs = fix.timeMs
            writeJournal()
        }
    }

    /** Ends the recording. Returns the trip when it was long enough (and passes it to onTrip). */
    fun finish(): Trip? {
        if (!active) return null
        active = false
        val end = energy.endSnapshot()
        end?.let { checkCharging(it) }
        val open = snapshotOpen()
        val trip = open?.let { buildTrip(it, end, vehicle) }
        if (trip == null) {
            // Nothing to keep (too short or no fix): the journal is not needed
            journal?.clear()
            return null
        }
        // The journal stays until the host has stored the trip and calls journal.clearIfTrip(trip.id)
        onTrip(trip)
        return trip
    }

    // A snapshot that only says "charging" has nothing to start a trip with
    private fun startValues(): EnergySnapshot? = energy.snapshot()?.takeIf {
        it.socPercent != null || it.odometerKm != null || it.energyCounterKwh != null || it.outsideTempC != null
    }

    private fun sampleCharging(timeMs: Long) {
        val last = lastSampleMs
        if (charged || (last != null && timeMs - last < CHARGE_SAMPLE_MS)) return
        lastSampleMs = timeMs
        val s = energy.snapshot() ?: return
        checkCharging(s)
        // Journaled at once: a car that stands at the charger brings no fix that would write it
        if (charged) writeJournal()
    }

    // Latches [charged]: the car says it is charging, or the SOC rose while the car (almost) stood. The rise is counted
    // from the lowest SOC seen at this place, so a slow charge adds up over many samples. Regeneration on a descent
    // comes with distance, which moves the mark
    private fun checkCharging(s: EnergySnapshot) {
        if (s.charging) charged = true
        val soc = s.socPercent?.takeIf { it in 0.0..100.0 } ?: return
        val mark = socMark
        val odo = s.odometerKm
        val moved = mark != null &&
            if (mark.odometerKm != null && odo != null) odo - mark.odometerKm > CHARGE_MAX_MOVE_KM
            else distanceM - mark.distanceM > CHARGE_MAX_MOVE_KM * 1000
        if (mark == null || moved || soc < mark.soc) {
            socMark = SocMark(soc, odo, distanceM)
        } else if (soc - mark.soc >= CHARGE_SOC_RISE) {
            charged = true
        }
    }

    private fun snapshotOpen(): OpenTrip? {
        val start0 = startPoint ?: return null
        val end0 = lastPoint ?: return null
        val b = startEnergy
        return OpenTrip(
            id, startMs, lastMs, start0.lat, start0.lon, end0.lat, end0.lon, distanceM,
            encodeShape(kept, end0), b?.socPercent, b?.odometerKm, b?.energyCounterKwh, b?.outsideTempC, charged,
        )
    }

    private fun writeJournal() {
        val j = journal ?: return
        val open = snapshotOpen() ?: return
        j.write(JSON.encodeToString(OpenTrip.serializer(), open))
    }

    companion object {
        const val MAX_ACCURACY_M = 50f
        const val MAX_SPEED_MPS = 70.0
        const val MAX_JUMPS = 5
        const val MIN_STEP_M = 2.0
        const val SHAPE_STEP_M = 25.0
        const val MAX_SHAPE_POINTS = 2000
        const val JOURNAL_INTERVAL_MS = 30_000L
        const val MIN_DISTANCE_M = 300.0
        const val MIN_DURATION_S = 60L
        const val START_SNAPSHOT_RETRY_MS = 30_000L
        const val CHARGE_SAMPLE_MS = 10_000L
        const val CHARGE_SOC_RISE = 2.0
        const val CHARGE_MAX_MOVE_KM = 1.0

        private val JSON = Json { ignoreUnknownKeys = true }

        /**
         * A trip left in the journal by a crash or kill, finished at its last journaled fix.
         * The journal is NOT cleared for a trip that is returned: the caller clears it with [TripJournal.clearIfTrip]
         * after the trip is in the queue. A damaged or too short journal is cleared. Null when there is no trip.
         */
        fun recover(journal: TripJournal, vehicle: String? = null): Trip? {
            val text = journal.read() ?: return null
            val open = runCatching { JSON.decodeFromString(OpenTrip.serializer(), text) }.getOrNull()
            val trip = open?.let { buildTrip(it, null, vehicle) }
            if (trip == null) journal.clear()
            return trip
        }

        internal fun encodeShape(points: List<RoutePoint>, last: RoutePoint): String? {
            val all = ArrayList(points)
            if (all.isEmpty() || all.last() != last) all += last
            if (all.size < 2) return null
            val picked = if (all.size <= MAX_SHAPE_POINTS) all else {
                // Evenly spread over the track, first and last point kept
                List(MAX_SHAPE_POINTS) { i -> all[(i.toLong() * (all.size - 1) / (MAX_SHAPE_POINTS - 1)).toInt()] }
            }
            return Polyline.encode(picked, 6)
        }

        // Energy from the SOC drop times the battery capacity, only when both ends are known and in range
        private fun socEnergy(socStart: Double?, end: EnergySnapshot?): Double? {
            val socEnd = end?.socPercent
            val cap = end?.batteryKwh
            if (socStart == null || socEnd == null || cap == null) return null
            if (socStart !in 0.0..100.0 || socEnd !in 0.0..100.0) return null
            return ((socStart - socEnd) / 100.0 * cap).takeIf { it in -100.0..1000.0 }
        }

        internal fun buildTrip(open: OpenTrip, end: EnergySnapshot?, vehicle: String?): Trip? {
            val durationS = (open.lastMs - open.startMs) / 1000
            // The odometer of the car is more exact than GPS when both ends are known
            val endOdo = end?.odometerKm
            val odoDelta = if (open.odometerStart != null && endOdo != null) endOdo - open.odometerStart else null
            val distance = if (odoDelta != null && odoDelta > 0 && odoDelta * 1000 < 5_000_000) odoDelta * 1000 else open.distanceM
            if (distance < MIN_DISTANCE_M || durationS < MIN_DURATION_S) return null
            val endCounter = end?.energyCounterKwh
            val counterKwh = if (open.counterStart != null && endCounter != null) {
                (endCounter - open.counterStart).takeIf { it in -100.0..1000.0 }
            } else null
            // After charging neither the counter nor the SOC difference is what the drive used
            val energyKwh = if (open.charged) null else counterKwh ?: socEnergy(open.socStart, end)
            val consumption = energyKwh?.let { it / (distance / 1000.0) * 100.0 }?.takeIf { it in -200.0..1000.0 }
            val temps = listOfNotNull(open.tempStart, end?.outsideTempC).filter { it in -90.0..70.0 }
            return Trip(
                id = open.id,
                startedAtMs = open.startMs,
                endedAtMs = open.lastMs,
                startLat = open.startLat,
                startLon = open.startLon,
                endLat = open.endLat,
                endLon = open.endLon,
                distanceM = distance,
                durationS = durationS,
                energyKwh = energyKwh,
                socStart = open.socStart?.takeIf { it in 0.0..100.0 },
                socEnd = end?.socPercent?.takeIf { it in 0.0..100.0 },
                avgConsumptionKwhPer100Km = consumption,
                extTempC = if (temps.isEmpty()) null else temps.average(),
                shape = open.shape,
                vehicle = vehicle?.take(64),
                endEstimated = end?.estimatedAgeMs != null,
                endEstimateAgeS = end?.estimatedAgeMs?.let { it / 1000 },
            )
        }
    }
}
