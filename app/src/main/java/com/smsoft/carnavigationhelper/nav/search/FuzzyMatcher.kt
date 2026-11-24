package com.smsoft.carnavigationhelper.nav.search

/**
 * Tolerant matching for the offline search: typos, spelling variants (ph/f, ck/k, ss/ß, ue/ü ...), missing or extra
 * spaces. Pure; used only on a small candidate pool that an indexed prefix query delivered.
 */
object FuzzyMatcher {
    const val NONE = 0
    const val FUZZY = 1
    const val PREFIX = 2
    const val EXACT = 3

    /** 0 for under 4 characters, 1 for 4-6, 2 for longer. */
    fun maxDistance(length: Int): Int = when {
        length < 4 -> 0
        length <= 6 -> 1
        else -> 2
    }

    /** A spelling-insensitive key of an already normalized word (see [QueryBuilder.normalize]). */
    fun key(word: String): String {
        var s = word
        s = s.replace("sankt", "st")
        s = s.replace("ae", "a").replace("oe", "o").replace("ue", "u")
        s = s.replace("ph", "f").replace("ck", "k").replace("th", "t").replace("dt", "t").replace("tz", "z")
        s = s.replace("ey", "ai").replace("ei", "ai").replace("ay", "ai").replace("y", "i").replace("v", "f")
        val sb = StringBuilder(s.length)
        for (c in s) if (sb.isEmpty() || sb.last() != c) sb.append(c) // doubled letters
        return sb.toString()
    }

    /** Damerau-Levenshtein (adjacent swap counts 1), or max+1 as soon as it is clear that it exceeds [max]. */
    fun distance(a: String, b: String, max: Int): Int {
        if (kotlin.math.abs(a.length - b.length) > max) return max + 1
        var prev2 = IntArray(b.length + 1)
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            var rowMin = cur[0]
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                var v = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) v = minOf(v, prev2[j - 2] + 1)
                cur[j] = v
                if (v < rowMin) rowMin = v
            }
            if (rowMin > max) return max + 1
            prev2 = prev
            prev = cur
        }
        return prev[b.length]
    }

    /** How well the query token [q] (normalized) matches the word [w] (normalized): [EXACT], [PREFIX], [FUZZY] or [NONE]. */
    fun wordTier(q: String, w: String): Int {
        if (q.isEmpty()) return NONE
        val kq = key(q)
        val kw = key(w)
        if (kq == kw) return EXACT
        if (kw.startsWith(kq)) return PREFIX
        val max = maxDistance(kq.length)
        if (max == 0) return NONE
        if (distance(kq, kw, max) <= max) return FUZZY
        // A typo in a word that is still being typed: compare with the beginning of the word of the same length
        if (kw.length > kq.length && distance(kq, kw.take(kq.length), max) <= max) return FUZZY
        return NONE
    }

    /**
     * The tier of a query as a whole against the words of a row (name and city): the weakest tier of its tokens, each
     * token at its best word. [NONE] when a token fits no word. Also accepts a query that only differs in spaces
     * ("bmwmuseum" for "BMW Museum").
     */
    fun tier(queryTokens: List<String>, words: List<String>): Int {
        if (queryTokens.isEmpty() || words.isEmpty()) return NONE
        var weakest = EXACT
        for (q in queryTokens) {
            var best = NONE
            for (w in words) {
                val t = wordTier(q, w)
                if (t > best) best = t
                if (best == EXACT) break
            }
            if (best == NONE) { weakest = NONE; break }
            if (best < weakest) weakest = best
        }
        if (weakest != NONE) return weakest
        // Different spacing: joined query against joined words
        val joinedQuery = queryTokens.joinToString("")
        val joinedWords = words.joinToString("")
        if (queryTokens.size > 1 || words.size > 1) {
            val kq = key(joinedQuery)
            val kw = key(joinedWords)
            if (kw.startsWith(kq)) return PREFIX
            val max = maxDistance(kq.length)
            if (max > 0 && kw.length >= kq.length && distance(kq, kw.take(kq.length), max) <= max) return FUZZY
        }
        return NONE
    }

    /** The first characters of each token, for the indexed FTS prefix query that delivers the candidates. */
    fun candidateMatch(queryTokens: List<String>, folded: Boolean = false): String? {
        val words = queryTokens.filter { it.any { c -> !c.isDigit() } }
            .map { (if (folded) it.replace("ae", "a").replace("oe", "o").replace("ue", "u") else it).take(PREFIX_LEN) }
            .filter { it.length >= 2 }
        if (words.isEmpty()) return null
        return words.joinToString(" ") { "$it*" }
    }

    const val PREFIX_LEN = 3
}
