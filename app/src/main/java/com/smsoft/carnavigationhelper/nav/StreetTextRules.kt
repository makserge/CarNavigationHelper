package com.smsoft.carnavigationhelper.nav

/** Pure rules for the street name in the turn card (unit-tested). */
object StreetTextRules {
    const val SIZE_MAX_SP = 30
    const val SIZE_MIN_SP = 26

    /** Up to this many characters the name uses [SIZE_MAX_SP]. */
    const val SHORT_LENGTH = 18

    /** From this many characters on the name uses [SIZE_MIN_SP]. */
    const val LONG_LENGTH = 34

    /** Font size in sp: 30 for short names, down to 26 for long ones (they wrap to two lines), in between linear in whole sp. */
    fun fontSizeSp(street: String): Int {
        val n = street.length
        if (n <= SHORT_LENGTH) return SIZE_MAX_SP
        if (n >= LONG_LENGTH) return SIZE_MIN_SP
        val share = (n - SHORT_LENGTH).toDouble() / (LONG_LENGTH - SHORT_LENGTH)
        return (SIZE_MAX_SP - share * (SIZE_MAX_SP - SIZE_MIN_SP)).toInt().coerceIn(SIZE_MIN_SP, SIZE_MAX_SP)
    }

    private const val ZWSP = '​'

    /**
     * The name with a break opportunity (zero width space) after each hyphen that is followed by a letter or digit, so
     * a long name wraps at spaces and hyphens only, never inside a word. The text itself does not change visibly.
     */
    fun withBreakOpportunities(street: String): String {
        val out = StringBuilder(street.length + 4)
        for (i in street.indices) {
            val c = street[i]
            out.append(c)
            if (c == '-' && i + 1 < street.length && street[i + 1].isLetterOrDigit()) out.append(ZWSP)
        }
        return out.toString()
    }
}
