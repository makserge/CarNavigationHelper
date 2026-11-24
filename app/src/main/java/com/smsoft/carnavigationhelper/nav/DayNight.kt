package com.smsoft.carnavigationhelper.nav

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Setting "Map and interface colours". */
enum class ColourMode(val tag: String) {
    AUTO("auto"),
    DAY("day"),
    NIGHT("night");

    companion object {
        fun fromTag(tag: String?): ColourMode = entries.firstOrNull { it.tag == tag } ?: AUTO
    }
}

/**
 * Day or night colours of the map, the navigation cards and the app theme (pure, unit-tested). The car box never
 * changes its system theme, so "Automatic" goes by the sun at the car's position: night from about 20 minutes after
 * sunset to about 20 minutes before sunrise.
 */
object DayNight {
    /**
     * The sun is this many degrees below the horizon when the colours change: about 20 minutes after sunset in
     * Central Europe (the middle between sunset at -0.8 and the end of civil twilight at -6).
     */
    const val NIGHT_ELEVATION_DEG = -3.5

    /** The mode only changes back when the sun has moved this far past the threshold (about 3 minutes): no flicker. */
    const val HYSTERESIS_DEG = 0.5

    /** How often "Automatic" is evaluated again. */
    const val RECHECK_MS = 60_000L

    /**
     * Elevation of the sun above the horizon in degrees at [epochMs] (UTC) and the position (low precision formulas
     * of the Astronomical Almanac, good to a few hundredths of a degree; no refraction).
     */
    fun sunElevationDeg(epochMs: Long, latDeg: Double, lonDeg: Double): Double {
        // Days since 2000-01-01 12:00 UTC
        val d = epochMs / 86_400_000.0 - 10_957.5
        val g = Math.toRadians((357.529 + 0.98560028 * d).mod(360.0))
        val q = (280.459 + 0.98564736 * d).mod(360.0)
        val lambda = Math.toRadians((q + 1.915 * sin(g) + 0.020 * sin(2 * g)).mod(360.0))
        val epsilon = Math.toRadians(23.439 - 0.00000036 * d)
        val rightAscension = atan2(cos(epsilon) * sin(lambda), cos(lambda))
        val declination = asin(sin(epsilon) * sin(lambda))
        val gmstHours = (18.697374558 + 24.06570982441908 * d).mod(24.0)
        val hourAngle = Math.toRadians(gmstHours * 15.0 + lonDeg) - rightAscension
        val lat = Math.toRadians(latDeg)
        return Math.toDegrees(asin(sin(lat) * sin(declination) + cos(lat) * cos(declination) * cos(hourAngle)))
    }

    /**
     * True for night by the sun at the position. [previous] is the last result (null for none): around the threshold
     * it is kept until the sun is [HYSTERESIS_DEG] past it, so the colours do not flip back and forth.
     */
    fun sunNight(epochMs: Long, latDeg: Double, lonDeg: Double, previous: Boolean? = null): Boolean {
        val elevation = sunElevationDeg(epochMs, latDeg, lonDeg)
        return when (previous) {
            true -> elevation < NIGHT_ELEVATION_DEG + HYSTERESIS_DEG
            false -> elevation < NIGHT_ELEVATION_DEG - HYSTERESIS_DEG
            null -> elevation < NIGHT_ELEVATION_DEG
        }
    }

    /**
     * Night colours or not. Day and Night are fixed. Automatic goes by the sun at [position] (the last known one);
     * null means there is no position at all and the caller uses the system theme.
     */
    fun night(mode: ColourMode, position: RoutePoint?, epochMs: Long, previous: Boolean? = null): Boolean? = when (mode) {
        ColourMode.DAY -> false
        ColourMode.NIGHT -> true
        ColourMode.AUTO -> position?.let { sunNight(epochMs, it.lat, it.lon, previous) }
    }
}
