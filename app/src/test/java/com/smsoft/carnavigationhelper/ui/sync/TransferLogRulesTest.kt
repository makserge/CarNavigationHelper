package com.smsoft.carnavigationhelper.ui.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// The text of the transfer log viewer: what is copied or shared, and how a line is shortened for the screen
class TransferLogRulesTest {
    @Test
    fun theLogIsOneTextOldestLineFirst() {
        assertEquals("", TransferLogRules.text(emptyList()))
        assertEquals("a", TransferLogRules.text(listOf("a")))
        assertEquals("a\nb\nc", TransferLogRules.text(listOf("a", "b", "c")))
    }

    @Test
    fun aLogThatIsTooLongLosesItsOldestLinesNeverAHalfLine() {
        val lines = (1..100).map { "line %03d".format(it) }
        val text = TransferLogRules.text(lines, maxChars = 50)
        assertTrue(text.length <= 50)
        // Whole lines only, and the newest ones
        assertEquals(listOf("line 096", "line 097", "line 098", "line 099", "line 100"), text.split("\n"))
    }

    @Test
    fun oneLineLongerThanTheLimitIsCutRatherThanDropped() {
        val text = TransferLogRules.text(listOf("old", "x".repeat(80)), maxChars = 50)
        assertEquals("x".repeat(50), text)
    }

    @Test
    fun theViewerDropsTheDateOfALine() {
        assertEquals(
            "14:02:11.123 [sync] streams=4",
            TransferLogRules.shortLine("2026-11-23 14:02:11.123 [sync] streams=4"),
        )
        // Anything that does not start with a time stamp is shown as it is
        assertEquals("no stamp here", TransferLogRules.shortLine("no stamp here"))
        assertEquals("", TransferLogRules.shortLine(""))
    }
}
