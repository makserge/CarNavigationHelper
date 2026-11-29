package com.smsoft.carnavigationhelper.nav.events

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId

/** A time span in which roadworks are really present, milliseconds since the epoch. */
data class TimeWindow(val startMs: Long, val endMs: Long)

/** Whether an event is on a ramp (it does not belong to the carriageway of the route) or on the mainline. */
enum class EventKind { MAINLINE, RAMP }

/**
 * Pure helpers that read what the Autobahn API only publishes as German free text in `description`: the time windows
 * of short-term roadworks, "Max. 80 km/h", the length. Also the ramp and moving-works tests. No Android classes.
 */
object EventSchedule {
    val ZONE: ZoneId = ZoneId.of("Europe/Berlin")

    /** An event counts as active this long before its window starts (crews set up, signs are out). */
    const val LEAD_MS = 15 * 60_000L

    /** Short-term works longer than this are taken for a moving crew. */
    const val MOVING_MIN_METERS = 3_000.0

    /** A short event under this length whose subtitle has no direction arrow is taken for a ramp. */
    const val RAMP_MAX_METERS = 700.0

    /** The age limit of a warning: older than this it is no longer true. */
    const val WARNING_MAX_AGE_MS = 12 * 3_600_000L

    private const val DATE = """(\d{1,2})\.(\d{1,2})\.(\d{2,4})"""
    private const val TIME = """(\d{1,2}):(\d{2})"""
    private val weekly = Regex("""zwischen dem\s+$DATE\s+und dem\s+$DATE.*?von\s+$TIME\s+bis\s+$TIME""", RegexOption.IGNORE_CASE)
    private val fromToDate = Regex("""$DATE\s+$TIME\s+bis(?:\s+zum)?\s+$DATE\s+$TIME""", RegexOption.IGNORE_CASE)
    private val daily = Regex("""$DATE\s+von\s+$TIME\s+bis\s+$TIME""", RegexOption.IGNORE_CASE)
    private val begin = Regex("""Beginn:\s*$DATE\s+um\s+$TIME""", RegexOption.IGNORE_CASE)
    private val end = Regex("""Ende:\s*$DATE\s+um\s+$TIME""", RegexOption.IGNORE_CASE)
    private val maxSpeed = Regex("""Max\.?\s*(\d{2,3})\s*km/h""", RegexOption.IGNORE_CASE)
    private val length = Regex("""L(?:ä|ae)nge:\s*([\d.,]+)\s*km""", RegexOption.IGNORE_CASE)
    private val rampSubtitle = Regex("""^(AS|AK|AD|AR)\s""", RegexOption.IGNORE_CASE)
    private val movingWords = listOf(
        "wanderbaustelle", "grünpflege", "gruenpflege", "reinigung", "mäharbeit", "maeharbeit", "kontrolle", "inspektion",
    )
    private val weekdays = listOf(
        "montag" to DayOfWeek.MONDAY, "dienstag" to DayOfWeek.TUESDAY, "mittwoch" to DayOfWeek.WEDNESDAY,
        "donnerstag" to DayOfWeek.THURSDAY, "freitag" to DayOfWeek.FRIDAY, "samstag" to DayOfWeek.SATURDAY,
        "sonntag" to DayOfWeek.SUNDAY,
    )

    private fun year(s: String): Int = s.toInt().let { if (it < 100) 2000 + it else it }

    private fun date(d: String, m: String, y: String): LocalDate? = try {
        LocalDate.of(year(y), m.toInt(), d.toInt())
    } catch (e: Exception) {
        null
    }

    /** A clock time; "24:00" is midnight at the end of the day. */
    private fun at(day: LocalDate, h: String, min: String): Long? = try {
        val hour = h.toInt()
        val dt = if (hour == 24) day.plusDays(1).atTime(0, min.toInt()) else day.atTime(hour, min.toInt())
        dt.atZone(ZONE).toInstant().toEpochMilli()
    } catch (e: Exception) {
        null
    }

    /** All time windows named in the description [lines], in Europe/Berlin. Empty when the text names none. */
    fun windows(lines: List<String>): List<TimeWindow> {
        val out = ArrayList<TimeWindow>()
        val begins = ArrayList<Long>()
        val ends = ArrayList<Long>()
        for (line in lines) {
            val w = weekly.find(line)
            if (w != null) {
                val g = w.groupValues
                val from = date(g[1], g[2], g[3])
                val to = date(g[4], g[5], g[6])
                val days = weekdays.filter { line.contains(it.first, ignoreCase = true) }.map { it.second }.toSet()
                if (from != null && to != null && !to.isBefore(from)) {
                    var d: LocalDate = from
                    var n = 0
                    while (!d.isAfter(to) && n++ < 400) {
                        if (days.isEmpty() || d.dayOfWeek in days) addDaily(out, d, g[7], g[8], g[9], g[10])
                        d = d.plusDays(1)
                    }
                }
                continue
            }
            val ft = fromToDate.find(line)
            if (ft != null) {
                val g = ft.groupValues
                val a = date(g[1], g[2], g[3])
                val b = date(g[6], g[7], g[8])
                if (a != null && b != null) {
                    val s = at(a, g[4], g[5])
                    val e = at(b, g[9], g[10])
                    if (s != null && e != null && e >= s) out += TimeWindow(s, e)
                }
                continue
            }
            val dl = daily.find(line)
            if (dl != null) {
                val g = dl.groupValues
                val d = date(g[1], g[2], g[3])
                if (d != null) addDaily(out, d, g[4], g[5], g[6], g[7])
                continue
            }
            begin.find(line)?.let { m ->
                val g = m.groupValues
                date(g[1], g[2], g[3])?.let { d -> at(d, g[4], g[5])?.let { begins += it } }
            }
            end.find(line)?.let { m ->
                val g = m.groupValues
                date(g[1], g[2], g[3])?.let { d -> at(d, g[4], g[5])?.let { ends += it } }
            }
        }
        // "Ende" without "Beginn": present from the start of time until the end. Otherwise pair by time order, not by line order
        if (begins.isEmpty()) {
            for (e in ends) out += TimeWindow(0L, e)
        } else {
            val sb = begins.sorted()
            val se = ends.sorted()
            for (i in sb.indices) {
                val e = se.getOrNull(i) ?: continue
                if (e >= sb[i]) out += TimeWindow(sb[i], e)
            }
        }
        return out
    }

    private fun addDaily(out: MutableList<TimeWindow>, day: LocalDate, h1: String, m1: String, h2: String, m2: String) {
        val s = at(day, h1, m1) ?: return
        var e = at(day, h2, m2) ?: return
        if (e <= s) e = at(day.plusDays(1), h2, m2) ?: return // over midnight
        out += TimeWindow(s, e)
    }

    /** The limit "Max. 80 km/h" of the roadworks, null when the text names none. */
    fun maxSpeedKmh(lines: List<String>): Int? =
        lines.firstNotNullOfOrNull { l -> maxSpeed.find(l)?.groupValues?.get(1)?.toIntOrNull() }?.takeIf { it in 10..130 }

    /** The length in meters from "Länge: 3.4 km", null when the text names none. */
    fun lengthMeters(lines: List<String>): Double? =
        lines.firstNotNullOfOrNull { l -> length.find(l)?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull() }?.times(1000.0)

    /**
     * A ramp (entry or exit) is not part of the carriageway of the route even though it merges into it: by display
     * type, a subtitle like "AS X (aus Richtung Y) nach A3", or a short event whose subtitle has no direction arrow.
     */
    fun isRamp(displayType: String, subtitle: String, lengthMeters: Double): Boolean {
        if (displayType.equals("CLOSURE_ENTRY_EXIT", ignoreCase = true)) return true
        val s = subtitle.trim()
        if (s.isEmpty()) return false
        if (rampSubtitle.containsMatchIn(s) && (s.contains("nach A") || s.contains("aus Richtung"))) return true
        return lengthMeters > 0.0 && lengthMeters < RAMP_MAX_METERS && !s.contains("->")
    }

    /** Short-term works over [MOVING_MIN_METERS], or text of a crew that moves along the road (green care, cleaning, mowing, inspection). */
    fun isMoving(displayType: String, lengthMeters: Double, lines: List<String>): Boolean {
        if (displayType.equals("SHORT_TERM_ROADWORKS", ignoreCase = true) && lengthMeters > MOVING_MIN_METERS) return true
        val text = lines.joinToString(" ").lowercase()
        return movingWords.any { text.contains(it) }
    }

    /**
     * Whether the event is present at [tMs]: not future, and inside one of its windows (15 minutes early) when the text
     * names any. Without windows only `future` counts.
     */
    fun activeAt(event: RoadEvent, tMs: Long): Boolean {
        if (event.future) return false
        if (event.windows.isEmpty()) return true
        return event.windows.any { tMs >= it.startMs - LEAD_MS && tMs <= it.endMs }
    }

    /** A warning that began more than [WARNING_MAX_AGE_MS] before [nowMs]. */
    fun isStale(event: RoadEvent, nowMs: Long): Boolean =
        event.type == RoadEventType.WARNING && event.startedAtMs?.let { nowMs - it > WARNING_MAX_AGE_MS } == true
}
