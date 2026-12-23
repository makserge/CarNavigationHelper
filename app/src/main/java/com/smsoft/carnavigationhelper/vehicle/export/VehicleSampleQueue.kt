package com.smsoft.carnavigationhelper.vehicle.export

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** A closed segment file: its rows are complete and are only ever sent or deleted as a whole. */
class Segment(val file: File, val rows: Int)

/**
 * The offline buffer of the export: append-only segment files `yyyyMMdd-NNNN.jsonl` (one JSON row per line) in [dir]. Rows are collected in memory
 * and written by [flush] (every 30 s, so a kill loses at most that). A segment is closed at a change of day or after [maxRowsPerSegment] rows;
 * [seal] closes the active one so the uploader sees every row. A segment is deleted only by [delete] after the add-on acknowledged it.
 * Caps: [maxBytes] in all and [maxAgeDays] per segment (by its name), oldest dropped first and reported to [log]. Thread-safe.
 */
class VehicleSampleQueue(
    private val dir: File,
    private val maxBytes: Long = MAX_BYTES,
    private val maxAgeDays: Int = MAX_AGE_DAYS,
    private val maxRowsPerSegment: Int = MAX_ROWS_PER_SEGMENT,
    private val wall: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
    /** Build date (epoch ms, UTC midnight) of the app; 0 = no guard. A wall clock before it is wrong: rows are held, see [holding]. */
    private val minWallMs: Long = 0L,
) {
    private val lock = Any()
    private val buffer = ArrayList<String>()
    private var active: File? = null
    private var activeRows = 0
    private var activeDay: String? = null
    private val sealedRows = HashMap<String, Int>()
    private val mutableQueued = MutableStateFlow(0)

    /** Rows waiting to be sent (written or still in memory). */
    val queuedRows: StateFlow<Int> = mutableQueued.asStateFlow()

    /** Reads the folder (row counts of the segments found). Call off the main thread. */
    fun refresh() = synchronized(lock) {
        dir.mkdirs()
        sealedRows.clear()
        for (f in segmentFiles()) if (f != active) sealedRows[f.name] = countLines(f)
        publish()
    }

    /** Takes a row. No disk access. */
    fun append(jsonLine: String) = synchronized(lock) {
        buffer += jsonLine
        publish()
    }

    /** Writes the buffered rows to the active segment (rotating as needed) and applies the caps. */
    fun flush() = synchronized(lock) {
        flushLocked()
        enforceCaps()
        publish()
    }

    /** Flushes and closes the active segment: everything queued is in a closed segment afterwards. */
    fun seal() = synchronized(lock) {
        flushLocked()
        closeActive()
        enforceCaps()
        publish()
    }

    /** The closed segments, oldest first. */
    fun sealed(): List<Segment> = synchronized(lock) {
        segmentFiles().filter { it != active }.map { Segment(it, sealedRows.getOrPut(it.name) { countLines(it) }) }
    }

    fun readRows(segment: Segment): List<String> = synchronized(lock) {
        runCatching { segment.file.readLines(Charsets.UTF_8).filter { it.isNotBlank() } }.getOrDefault(emptyList())
    }

    /** The add-on stored the segment: it is deleted. */
    fun delete(segment: Segment) = synchronized(lock) {
        segment.file.delete()
        sealedRows.remove(segment.file.name)
        publish()
    }

    /**
     * True while the wall clock is before the build date: the rows stay in the queue (not sent, not dropped, not re-stamped) and the first call of such
     * a stretch is announced to [log] once. Released (and announced again later, if it recurs) when the clock is plausible.
     */
    fun holding(): Boolean = synchronized(lock) {
        val bad = clockBad()
        if (bad && !heldLogged) log("vehicle export: wall clock is before the build date, holding the queued rows until it is plausible")
        if (!bad && heldLogged) log("vehicle export: wall clock plausible again, releasing the held rows")
        heldLogged = bad
        bad
    }

    private var heldLogged = false

    private fun clockBad(): Boolean = minWallMs > 0 && wall() < minWallMs

    /** Total size of all segment files. */
    fun bytes(): Long = synchronized(lock) { segmentFiles().sumOf { it.length() } }

    private fun flushLocked() {
        if (buffer.isEmpty()) return
        dir.mkdirs()
        // A change of day closes the segment of the day before
        val today = DAY.format(Instant.ofEpochMilli(wall()))
        if (active != null && activeDay != today) closeActive()
        var i = 0
        while (i < buffer.size) {
            val file = active ?: newSegment(today).also { active = it; activeRows = 0; activeDay = today }
            val room = maxRowsPerSegment - activeRows
            val n = minOf(room, buffer.size - i)
            try {
                FileOutputStream(file, true).use { out ->
                    out.write((buffer.subList(i, i + n).joinToString("\n") + "\n").toByteArray(Charsets.UTF_8))
                }
            } catch (e: java.io.IOException) {
                log("vehicle export: cannot write ${file.name}: ${e.message}")
                break // the rest stays in memory and is tried again at the next flush
            }
            activeRows += n
            i += n
            if (activeRows >= maxRowsPerSegment) closeActive()
        }
        if (i >= buffer.size) buffer.clear() else buffer.subList(0, i).clear()
    }

    private fun closeActive() {
        val f = active ?: return
        sealedRows[f.name] = activeRows
        active = null
        activeRows = 0
        activeDay = null
    }

    private fun newSegment(day: String): File {
        val next = segmentFiles().filter { it.name.startsWith("$day-") }.maxOfOrNull { indexOf(it) + 1 } ?: 1
        return File(dir, "%s-%04d.jsonl".format(day, next))
    }

    private fun indexOf(f: File): Int = f.name.substringAfter('-').substringBefore('.').toIntOrNull() ?: 0

    private fun segmentFiles(): List<File> =
        dir.listFiles { f -> f.isFile && NAME.matches(f.name) }.orEmpty().sortedBy { it.name }

    private fun countLines(f: File): Int = runCatching { f.useLines { s -> s.count { it.isNotBlank() } } }.getOrDefault(0)

    private fun enforceCaps() {
        val now = wall()
        val buildDay = if (minWallMs > 0) DAY.format(Instant.ofEpochMilli(minWallMs)) else ""
        val oldestDay = DAY.format(Instant.ofEpochMilli(now - maxAgeDays * 86_400_000L))
        for (f in segmentFiles()) {
            if (f == active) continue
            val day = f.name.substringBefore('-')
            // No age drop on a wrong clock, and never for segments named by one (a day before the build date): the age is meaningless
            if (clockBad() || day < buildDay) continue
            if (day < oldestDay) drop(f, "older than $maxAgeDays days")
        }
        var total = segmentFiles().sumOf { it.length() }
        for (f in segmentFiles()) {
            if (total <= maxBytes) break
            if (f == active) continue
            total -= f.length()
            drop(f, "size cap of $maxBytes bytes")
        }
    }

    private fun drop(f: File, why: String) {
        val rows = sealedRows.remove(f.name) ?: countLines(f)
        if (f.delete()) log("vehicle export: dropped segment ${f.name} ($rows rows, $why)")
    }

    private fun publish() {
        mutableQueued.value = sealedRows.values.sum() + activeRows + buffer.size
    }

    companion object {
        const val MAX_BYTES = 10_000_000L
        const val MAX_AGE_DAYS = 21
        const val MAX_ROWS_PER_SEGMENT = 2000
        private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC)
        private val NAME = Regex("^\\d{8}-\\d{4}\\.jsonl$")
    }
}
