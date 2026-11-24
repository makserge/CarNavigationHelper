package com.smsoft.carnavigationhelper.nav

/** Look of a German road reference sign. */
enum class ShieldKind {
    /** Autobahn: white on blue. */
    AUTOBAHN,

    /** Bundesstrasse: black on yellow. */
    BUNDESSTRASSE,

    /** Landes- or Staatsstrasse (L, St): white on dark with a border. */
    LANDESSTRASSE,

    /** Kreisstrasse (K): black on white with a border. */
    KREISSTRASSE,

    /** European route: white on green. */
    EUROPASTRASSE;

    companion object {
        private val token = Regex("^(A|B|St|L|K|E)\\s*(\\d{1,4})\\s*([a-z])?$", RegexOption.IGNORE_CASE)

        /**
         * The shields of a road reference such as "A 93", "B85", "St 2154" or "A 6/E 50" (two shields). Parts are split at
         * "/", ";" and ",". Parts that are no road reference give no shield, so a street name gives an empty list.
         */
        fun fromRef(ref: String): List<Shield> =
            ref.split('/', ';', ',').mapNotNull { part -> shieldOf(part.trim()) }

        private fun shieldOf(part: String): Shield? {
            val m = token.matchEntire(part) ?: return null
            val letters = m.groupValues[1]
            val number = m.groupValues[2].trimStart('0').ifEmpty { "0" }
            val suffix = m.groupValues[3]
            val (kind, label) = when (letters.lowercase()) {
                "a" -> AUTOBAHN to "A"
                "b" -> BUNDESSTRASSE to "B"
                "st" -> LANDESSTRASSE to "St"
                "l" -> LANDESSTRASSE to "L"
                "k" -> KREISSTRASSE to "K"
                else -> EUROPASTRASSE to "E"
            }
            return Shield(kind, "$label $number$suffix")
        }
    }
}

/** One sign: its [kind] and the [text] on it, for example "A 93". */
data class Shield(val kind: ShieldKind, val text: String)

/** Which signs and which plain street text the turn card shows for a maneuver (unit-tested). */
object RoadShields {
    const val MAX_SHIELDS = 3

    /** The distinct shields of the street names of [m], at most [MAX_SHIELDS]. */
    fun of(m: Maneuver?): List<Shield> =
        m?.streetNames.orEmpty().flatMap { ShieldKind.fromRef(it) }.distinct().take(MAX_SHIELDS)

    /** The first street name that is no road reference, else null. */
    fun plainStreet(m: Maneuver?): String? =
        m?.streetNames.orEmpty().firstOrNull { it.isNotBlank() && ShieldKind.fromRef(it).isEmpty() }
}

/** The green exit sign for an exit or ramp maneuver. */
data class ExitBadge(val number: String?, val toward: String?)

object ExitSigns {
    // Valhalla types: 17 ramp straight, 18 ramp right, 19 ramp left, 20 exit right, 21 exit left
    private val exitTypes = setOf(17, 18, 19, 20, 21)

    /** The badge for [m]: only for exit or ramp maneuvers with an exit number or toward text, else null (old text stays). */
    fun badgeOf(m: Maneuver?): ExitBadge? {
        if (m == null || m.type !in exitTypes) return null
        val number = m.exitNumber?.trim()?.takeIf { it.isNotEmpty() }
        val toward = m.towardNames.firstOrNull { it.isNotBlank() }?.trim()
            ?: m.exitName?.trim()?.takeIf { it.isNotEmpty() }
        if (number == null && toward == null) return null
        return ExitBadge(number, toward)
    }
}
