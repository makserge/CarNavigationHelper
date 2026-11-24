package com.smsoft.carnavigationhelper.ui.sync

/** Pure rules of the transfer log viewer (unit-tested). */
object TransferLogRules {
    /** Lines read from the ring log. */
    const val MAX_LINES = 200

    /** Longest text handed to the clipboard or to another app (an Intent carries well under 1 MB). */
    const val MAX_SHARE_CHARS = 200_000

    /** The log as one text, oldest line first. Too long: the oldest lines are left out (whole lines only). */
    fun text(lines: List<String>, maxChars: Int = MAX_SHARE_CHARS): String {
        var size = 0
        var from = lines.size
        while (from > 0) {
            val next = lines[from - 1].length + 1
            if (size + next > maxChars && from < lines.size) break
            size += next
            from--
            if (size > maxChars) break
        }
        return lines.subList(from, lines.size).joinToString("\n").take(maxChars)
    }

    /**
     * A line for the narrow viewer: the date is dropped ("2026-11-23 14:02:11.123 [sync] ..." keeps the time), because
     * every line of one evening has the same one.
     */
    fun shortLine(line: String): String {
        val m = STAMP.find(line) ?: return line
        return line.substring(m.groupValues[1].length + 1)
    }

    private val STAMP = Regex("""^(\d{4}-\d{2}-\d{2}) \d{2}:\d{2}:\d{2}""")
}
