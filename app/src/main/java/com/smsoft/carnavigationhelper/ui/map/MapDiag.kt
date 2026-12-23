package com.smsoft.carnavigationhelper.ui.map

import android.content.Context
import android.util.Log
import com.smsoft.carnavigationhelper.diag.AnnounceDiagLog

/**
 * Cheap diagnostics for the map flashing hunt (10y). Counters are plain increments (no per-frame logging); every [windowMs] one summary line
 * "map: styles=N camera=X/s labelUpdates=N ..." is written, only when something is non-zero. Single events (a style input changed, an arrow jump,
 * a now-playing title change) are written at once, but at most [maxEventsPerMinute] per minute (the rest is counted in the next summary as "suppressed").
 * Pure: the clock and the sink are passed in. Output goes to the announce log ([AnnounceDiagLog]) and logcat tag MapDiag. No behaviour change.
 */
class MapDiag(
    private val clock: () -> Long,
    private val sink: (String) -> Unit,
    private val windowMs: Long = 10_000L,
    private val maxEventsPerMinute: Int = 30,
) {
    enum class Counter { STYLES, STYLE_LOADED, CAMERA, LABEL_UPDATES, READDS, GLYPH_FAIL, LOAD_FAIL, TILES_PARTIAL, FRAMES, ARROW_JUMPS, ZOOM_LEVELS }

    private val counts = IntArray(Counter.entries.size)
    private var windowStart = clock()
    private var suppressed = 0
    private var minuteStart = windowStart
    private var minuteEvents = 0

    @Synchronized
    fun count(c: Counter, n: Int = 1) { counts[c.ordinal] += n }

    /** A single event line, rate limited. */
    @Synchronized
    fun event(text: String) {
        val now = clock()
        if (now - minuteStart >= 60_000L) { minuteStart = now; minuteEvents = 0 }
        if (minuteEvents >= maxEventsPerMinute) { suppressed++; return }
        minuteEvents++
        sink("map: $text")
    }

    /** Names of the style inputs that differ; empty when none. */
    fun changedInputs(old: List<Any?>?, new: List<Any?>): List<String> {
        if (old == null) return emptyList()
        return INPUT_NAMES.indices.filter { old.getOrNull(it) != new.getOrNull(it) }.map { INPUT_NAMES[it] }
    }

    /** Call now and then (a timer of a second or two): writes the summary when the window is over and something is non-zero. */
    @Synchronized
    fun tick() {
        val now = clock()
        val span = now - windowStart
        if (span < windowMs) return
        val c = counts
        val interesting = c[Counter.STYLES.ordinal] + c[Counter.STYLE_LOADED.ordinal] + c[Counter.CAMERA.ordinal] + c[Counter.LABEL_UPDATES.ordinal] +
            c[Counter.READDS.ordinal] + c[Counter.GLYPH_FAIL.ordinal] + c[Counter.LOAD_FAIL.ordinal] + c[Counter.TILES_PARTIAL.ordinal] +
            c[Counter.ARROW_JUMPS.ordinal] + suppressed
        if (interesting > 0) sink(summary(span))
        counts.fill(0)
        suppressed = 0
        windowStart = now
    }

    private fun summary(spanMs: Long): String {
        val perSec = counts[Counter.CAMERA.ordinal] * 1000.0 / spanMs.coerceAtLeast(1)
        return "map: styles=${counts[Counter.STYLES.ordinal]} styleLoaded=${counts[Counter.STYLE_LOADED.ordinal]} camera=${"%.1f".format(java.util.Locale.ROOT, perSec)}/s " +
            "labelUpdates=${counts[Counter.LABEL_UPDATES.ordinal]} readds=${counts[Counter.READDS.ordinal]} glyphFail=${counts[Counter.GLYPH_FAIL.ordinal]} " +
            "loadFail=${counts[Counter.LOAD_FAIL.ordinal]} tilesLoading=${counts[Counter.TILES_PARTIAL.ordinal]}/${counts[Counter.FRAMES.ordinal]}frames " +
            "arrowJumps=${counts[Counter.ARROW_JUMPS.ordinal]} zoomLevels=${counts[Counter.ZOOM_LEVELS.ordinal]} suppressed=$suppressed window=${spanMs / 1000}s"
    }

    companion object {
        val INPUT_NAMES = listOf("files", "dark", "glyphs", "buildings3d", "labelScale")

        @Volatile private var shared: MapDiag? = null

        /** The instance if one was made (for the top-level helpers of the map layer); null before. */
        fun current(): MapDiag? = shared

        /** The one instance of the app: writes to the announce log and logcat (tag MapDiag). */
        fun get(context: Context): MapDiag = shared ?: synchronized(this) {
            shared ?: run {
                val log = AnnounceDiagLog.get(context)
                MapDiag({ System.currentTimeMillis() }, { line ->
                    Log.d("MapDiag", line)
                    log.event(line)
                }).also { shared = it }
            }
        }

        /** Distance in metres of two points (small distances; equirectangular). */
        fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1) * Math.cos(Math.toRadians((lat1 + lat2) / 2))
            return Math.sqrt(dLat * dLat + dLon * dLon) * 6_371_000.0
        }

        const val ARROW_JUMP_M = 30.0
    }
}
