package com.smsoft.carnavigationhelper.nav.search

/** Text normalization and the FTS4 query for the offline place search. Must match the address database builder. */
object QueryBuilder {
    const val MIN_LENGTH = 2
    const val MAX_TOKENS = 8

    private val SPACES = Regex("\\s+")

    /**
     * Lowercase; the German sharp s and umlauts become ss, a, o, u; a token ending with "str." or "str" becomes
     * "...strasse"; every character that is no letter or digit becomes a space; spaces are collapsed and trimmed.
     */
    fun normalize(text: String): String {
        val folded = StringBuilder(text.length)
        for (ch in text.lowercase(java.util.Locale.ROOT)) {
            when (ch) {
                'ß' -> folded.append("ss")
                'ä' -> folded.append('a')
                'ö' -> folded.append('o')
                'ü' -> folded.append('u')
                else -> folded.append(ch)
            }
        }
        val expanded = folded.split(SPACES).joinToString(" ") { token ->
            when {
                token.endsWith("str.") -> token.dropLast(4) + "strasse"
                token.endsWith("str") -> token.dropLast(3) + "strasse"
                else -> token
            }
        }
        val clean = StringBuilder(expanded.length)
        for (ch in expanded) clean.append(if (Character.isLetterOrDigit(ch)) ch else ' ')
        return clean.split(' ').filter { it.isNotEmpty() }.joinToString(" ")
    }

    /** The normalized tokens of a user text. */
    fun tokens(text: String): List<String> =
        normalize(text).split(' ').filter { it.isNotEmpty() }

    /**
     * Users without umlaut keys write "mueller" for "Müller". The database holds "muller", so this folds ae/oe/ue to
     * a/o/u. Null when nothing changes. Only a fallback: "neue" or "quelle" would be folded wrongly.
     */
    fun alternate(text: String): String? {
        val tokens = tokens(text)
        val folded = tokens.map { it.replace("ae", "a").replace("oe", "o").replace("ue", "u") }
        if (folded == tokens) return null
        return build(folded.joinToString(" "))
    }

    /**
     * The FTS4 MATCH string, every token a prefix term ("a* b*", all must match), or null when the text is
     * empty or shorter than [MIN_LENGTH] characters. Tokens only hold letters and digits, so nothing can
     * break out of the query syntax.
     */
    fun build(text: String): String? {
        val tokens = tokens(text).take(MAX_TOKENS)
        if (tokens.sumOf { it.length } < MIN_LENGTH) return null
        return tokens.joinToString(" ") { "$it*" }
    }
}
