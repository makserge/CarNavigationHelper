package com.smsoft.carnavigationhelper.nav

import kotlin.math.roundToInt

/** Spoken distances in English and German. Pure functions, no Android classes. */
object DistancePhrases {

    /** A distance rounded the way a person says it: [meters] is used below 1 km, [halfKm] is in units of 0.5 km. */
    private data class Spoken(val meters: Int?, val kilometers: Double?)

    private fun round(distanceMeters: Double): Spoken {
        val d = if (distanceMeters.isNaN() || distanceMeters < 0) 0.0 else distanceMeters
        val m: Int = when {
            d < 100 -> (d / 10).roundToInt() * 10
            d < 500 -> (d / 50).roundToInt() * 50
            d < 1000 -> (d / 100).roundToInt() * 100
            else -> -1
        }
        if (m in 0 until 1000) return Spoken(m, null)
        // Rounded up to 1000 m, or a distance of a kilometer and more
        val km = if (d <= 5000) (d / 500).roundToInt() / 2.0 else (d / 1000).roundToInt().toDouble()
        return Spoken(null, maxOf(km, 1.0))
    }

    private fun number(value: Double, language: NavLanguage): String {
        val text = if (value % 1.0 == 0.0) value.toLong().toString() else "%.1f".format(java.util.Locale.ROOT, value)
        return if (language == NavLanguage.GERMAN) text.replace('.', ',') else text
    }

    /** The distance with its unit and without a preposition: "500 meters", "1.5 kilometers", "800 Meter". */
    fun amount(distanceMeters: Double, language: NavLanguage, dative: Boolean = false): String {
        val s = round(distanceMeters)
        val meters = s.meters
        if (meters != null) {
            return when (language) {
                NavLanguage.ENGLISH -> "$meters ${if (meters == 1) "meter" else "meters"}"
                NavLanguage.GERMAN -> "$meters ${if (dative && meters != 1) "Metern" else "Meter"}"
            }
        }
        val km = s.kilometers!!
        return when (language) {
            NavLanguage.ENGLISH -> "${number(km, language)} ${if (km == 1.0) "kilometer" else "kilometers"}"
            NavLanguage.GERMAN -> "${number(km, language)} ${if (dative && km != 1.0) "Kilometern" else "Kilometer"}"
        }
    }

    /** "Now" / "Jetzt". */
    fun now(language: NavLanguage): String = when (language) {
        NavLanguage.ENGLISH -> "Now"
        NavLanguage.GERMAN -> "Jetzt"
    }

    /** "In 500 meters", "In 1.5 kilometers", "Now" when the distance rounds to zero. German: "In 500 Metern". */
    fun inDistance(distanceMeters: Double, language: NavLanguage): String {
        val s = round(distanceMeters)
        if (s.meters == 0) return now(language)
        return "In " + amount(distanceMeters, language, dative = true)
    }

    /** "Continue for 12 kilometers." / "Folgen Sie der Straße 12 Kilometer." */
    fun continueFor(distanceMeters: Double, language: NavLanguage): String = when (language) {
        NavLanguage.ENGLISH -> "Continue for ${amount(distanceMeters, language)}."
        NavLanguage.GERMAN -> "Folgen Sie der Straße ${amount(distanceMeters, language)}."
    }
}
