package com.smsoft.carnavigationhelper.nav

import java.util.Locale

/** Distance for the banner: whole meters below 1 km (rounded to 10 m above 100 m), else kilometers with one decimal. */
object NavFormat {
    /** Returns a pair: true for kilometers, and the value (km, or meters). */
    fun distance(meters: Double): Pair<Boolean, Double> = when {
        meters >= 1000.0 -> true to meters / 1000.0
        // 995..999 m round to 1000: that is "1.0 km", not "1000 m"
        meters >= 995.0 -> true to 1.0
        meters >= 100.0 -> false to Math.round(meters / 10.0) * 10.0
        else -> false to Math.round(meters).toDouble()
    }

    fun distanceText(meters: Double, locale: Locale = Locale.getDefault()): String {
        val (km, v) = distance(meters)
        return if (km) String.format(locale, "%.1f km", v) else String.format(locale, "%d m", v.toLong())
    }
}
