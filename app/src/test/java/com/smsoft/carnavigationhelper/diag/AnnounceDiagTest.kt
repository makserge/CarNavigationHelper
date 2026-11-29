package com.smsoft.carnavigationhelper.diag

import com.smsoft.carnavigationhelper.audio.PathTestPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AnnounceDiagTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class FakeIo : RingIo {
        var current = StringBuilder()
        var old = StringBuilder()
        var rotations = 0
        override fun length(): Long = current.toString().toByteArray(Charsets.UTF_8).size.toLong()
        override fun append(text: String) { current.append(text) }
        override fun rotate() { old = current; current = StringBuilder(); rotations++ }
        override fun readAll(): String = old.toString() + current.toString()
        override fun clear() { old = StringBuilder(); current = StringBuilder() }
    }

    private fun sample() = PromptDiag(
        timeText = "2026-11-23 10:00:00.000", route = "MIX_ALONE", priority = "URGENT", renderMs = 12, dueToStartMs = 640,
        leadInMs = 500, padMs = 0, readyWaitMs = 180, readyResult = "ready", focus = "no", ownMusic = false, musicActive = false,
        keeperRunning = true, keeperRunningMs = 1200, bassStartedBefore = 0, sinceLastPromptMs = 65_000, posAdvanceMs = 40, posLeadMs = 560,
        devices = "BLUETOOTH_A2DP", kind = PromptKind.NEAR, textLength = 24, textHash = "1a2b3c4d",
        players = "media=2 speech=0 game=0 unknown=1 other=0", otherMusic = "false music=true keeper=true base=1/false",
    )

    @Test
    fun theLineCarriesTheRequiredFields() {
        val line = AnnounceDiag.line(sample())
        for (part in listOf(
            "route=MIX_ALONE", "prio=URGENT", "render=12ms", "due2start=640ms", "lead=500ms", "readyWait=180ms/ready",
            "keeper=on(1200ms)", "bassStarted=0", "sincePrompt=65000ms", "posAdvance=40ms", "posLead=560ms", "dev=BLUETOOTH_A2DP",
            "primer2engine=-ms", "kind=near len=24 hash=1a2b3c4d", "players=media=2,speech=0,game=0,unknown=1,other=0",
            "other=false,music=true,keeper=true,base=1/false",
        )) assertTrue("$part in $line", line.contains(part))
        assertFalse(line.contains("\n"))
    }

    @Test
    fun theLineNeverContainsSpokenText() {
        // There is no field for the words: even a text-like value of another field would be the caller's doing
        val words = "In 300 meters turn right onto Hauptstrasse"
        val (kind, hash) = PromptKind.of(words) to PromptKind.hash(words, "salt")
        val line = AnnounceDiag.line(sample().copy(kind = kind, textLength = words.length, textHash = hash))
        assertFalse(line, line.contains("Hauptstrasse"))
        assertFalse(line, line.contains("turn right"))
        assertTrue(line, line.contains("kind=near len=${words.length} hash=$hash"))
        assertFalse(line.contains('"'))
    }

    @Test
    fun theKindComesFromTheDistancePhrase() {
        assertEquals(PromptKind.FAR, PromptKind.of("In 800 meters turn left onto A Street"))
        assertEquals(PromptKind.FAR, PromptKind.of("In 1.5 kilometers keep right"))
        assertEquals(PromptKind.FAR, PromptKind.of("In 2 Kilometern links abbiegen"))
        assertEquals(PromptKind.FAR, PromptKind.of("In 400 Metern rechts"))
        assertEquals(PromptKind.NEAR, PromptKind.of("In 300 meters turn right"))
        assertEquals(PromptKind.NEAR, PromptKind.of("In 100 Metern rechts abbiegen"))
        assertEquals(PromptKind.NOW, PromptKind.of("Now turn right onto Main Street"))
        assertEquals(PromptKind.NOW, PromptKind.of("Jetzt links"))
        assertEquals(PromptKind.OTHER, PromptKind.of("Continue for 12 kilometers."))
        assertEquals(PromptKind.OTHER, PromptKind.of("You have arrived at your destination"))
        assertEquals(PromptKind.OTHER, PromptKind.of(""))
    }

    @Test
    fun theHashIsShortSaltedAndStableWithinAProcess() {
        val a = PromptKind.hash("Hauptstrasse", "s1")
        assertEquals(8, a.length)
        assertEquals(a, PromptKind.hash(" Hauptstrasse ", "s1"))
        assertFalse(a == PromptKind.hash("Hauptstrasse", "s2"))
        assertFalse(a == PromptKind.hash("Nebenstrasse", "s1"))
        assertFalse(a.contains("Haupt"))
    }

    @Test
    fun firstStartOfTheNewFormatRemovesOlderLogsAndCopies() {
        val dir = folder.newFolder("diag-old")
        val current = java.io.File(dir, "announce.log").apply { writeText("old line with \"In 300 meters turn right onto Hauptstrasse\"\n") }
        val old = java.io.File(dir, "announce.log.1").apply { writeText("older text\n") }
        val share = folder.newFile("share-copy.txt").apply { writeText("text") }
        val saved = folder.newFile("saved-copy.txt").apply { writeText("text") }
        assertTrue(DiagFormat.migrate(dir, "announce.log", listOf(share, saved)))
        assertFalse(current.exists())
        assertFalse(old.exists())
        assertFalse(share.exists())
        assertFalse(saved.exists())
        // New lines are kept on the next start; a copy exported after the migration is left alone
        current.writeText("new line\n")
        val share2 = folder.newFile("share-copy2.txt").apply { writeText("new") }
        assertFalse(DiagFormat.migrate(dir, "announce.log", listOf(share2)))
        assertTrue(current.exists())
        assertTrue(share2.exists())
        assertEquals("new line\n", current.readText())
    }

    @Test
    fun unknownValuesAreDashesAndAFallbackNamesItsReason() {
        val line = AnnounceDiag.line(PromptDiag(timeText = "t", route = "SYSTEM_VOICE", priority = "ROUTINE", fallbackReason = "render-deadline", primerToEngineMs = 850))
        assertTrue(line, line.contains("reason=render-deadline"))
        assertTrue(line, line.contains("primer2engine=850ms"))
        assertTrue(line, line.contains("bassStarted=-"))
        assertTrue(line, line.contains("keeper=off"))
        assertTrue(line, line.contains("dev=-"))
    }

    @Test
    fun pathTestLineNamesTheParameters() {
        val line = AnnounceDiag.pathTest("t", 60_000, withKeeper = false, bassStartedBefore = 0, devices = "USB_DEVICE")
        assertTrue(line, line.contains("pathtest idle=60000ms keeper=off beeps=10 bassStarted=0 dev=USB_DEVICE"))
    }

    @Test
    fun deviceTypesHaveNames() {
        assertEquals("BLUETOOTH_A2DP,USB_DEVICE", AnnounceDiag.devicesText(listOf(8, 11, 8)))
        assertEquals("TYPE_9999", AnnounceDiag.deviceTypeName(9999))
    }

    // ---- ring ----

    @Test
    fun ringRotatesInsteadOfGrowing() {
        val io = FakeIo()
        val ring = RingLog(io, maxBytesPerFile = 100)
        repeat(30) { ring.write("line-$it xxxxxxxxxx") } // 20 bytes with the newline each
        assertTrue(io.rotations >= 5)
        assertTrue(io.length() <= 100)
        // Never more than two parts
        val total = io.readAll().toByteArray().size
        assertTrue("total=$total", total <= 200)
        // The newest line is kept, the oldest is gone
        val tail = ring.tail(1000)
        assertEquals("line-29 xxxxxxxxxx", tail.last())
        assertFalse(tail.contains("line-0 xxxxxxxxxx"))
    }

    @Test
    fun tailReturnsTheLastLinesOldestFirst() {
        val ring = RingLog(FakeIo(), 10_000)
        for (i in 1..10) ring.write("l$i")
        assertEquals(listOf("l8", "l9", "l10"), ring.tail(3))
        assertEquals(10, ring.tail(100).size)
        assertTrue(ring.tail(0).isEmpty())
    }

    @Test
    fun clearEmptiesTheLog() {
        val ring = RingLog(FakeIo(), 10_000)
        ring.write("a")
        ring.clear()
        assertTrue(ring.tail(10).isEmpty())
    }

    @Test
    fun theDefaultCapIsAbout256Kb() {
        assertEquals(256L * 1024, RingLog.DEFAULT_PART_BYTES * 2)
    }

    @Test
    fun fileRingKeepsTwoFilesAndSurvivesAReopen() {
        val dir = folder.newFolder("diag")
        val io = FileRingIo(dir)
        val ring = RingLog(io, maxBytesPerFile = 200)
        repeat(40) { ring.write("entry number $it") }
        assertTrue(io.current.length() <= 200)
        assertTrue(io.old.exists())
        assertTrue(io.current.length() + io.old.length() <= 400)
        // A new process reads what is there
        val again = RingLog(FileRingIo(dir), 200)
        assertEquals("entry number 39", again.tail(1).single())
        again.clear()
        assertFalse(io.current.exists())
        assertFalse(io.old.exists())
    }

    // ---- path test plan ----

    @Test
    fun theTestHasTenBeepsAHundredMsApartRisingInPitch() {
        assertEquals(10, PathTestPlan.BEEPS)
        assertEquals(100, PathTestPlan.SPACING_MS)
        for (i in 1 until PathTestPlan.BEEPS) {
            assertEquals(100, PathTestPlan.startMs(i) - PathTestPlan.startMs(i - 1))
            assertTrue(PathTestPlan.frequencyHz(i) > PathTestPlan.frequencyHz(i - 1))
        }
        assertTrue(PathTestPlan.BEEP_MS < PathTestPlan.SPACING_MS)
    }

    @Test
    fun renderedBeepsSitWhereThePlanSaysAndStayBelowFullScale() {
        val rate = 44100
        val s = PathTestPlan.render(rate)
        assertEquals(rate * PathTestPlan.totalMs() / 1000, s.size)
        assertTrue(s.maxOf { kotlin.math.abs(it) } <= PathTestPlan.AMPLITUDE + 1e-6f)
        for (i in 0 until PathTestPlan.BEEPS) {
            val start = rate * PathTestPlan.startMs(i) / 1000
            val beepEnd = start + rate * PathTestPlan.BEEP_MS / 1000
            // Energy inside the beep, silence in the gap after it
            val inside = (start until beepEnd).maxOf { kotlin.math.abs(s[it]) }
            assertTrue("beep $i", inside > 0.2f)
            val gapEnd = minOf(s.size, start + rate * PathTestPlan.SPACING_MS / 1000)
            if (beepEnd + 10 < gapEnd) assertEquals("gap $i", 0f, (beepEnd + 5 until gapEnd).maxOf { kotlin.math.abs(s[it]) }, 0f)
        }
    }

    @Test
    fun theTestCanPlayTheWakePreRollBeforeTheBeepsAsAPromptHasIt() {
        val rate = 44100
        val beeps = PathTestPlan.render(rate)
        val s = PathTestPlan.withWake(beeps, rate, 600)
        val lead = rate * 600 / 1000
        assertEquals(lead + beeps.size, s.size)
        // The pre-roll has the level of the wake tone, far below the beeps; the beeps follow unchanged
        val pre = s.copyOfRange(0, lead).maxOf { kotlin.math.abs(it) }
        assertTrue("pre-roll peak $pre", pre > 0.002f && pre < 0.04f)
        assertTrue(beeps.contentEquals(s.copyOfRange(lead, s.size)))
        // Without it the beeps are played as they are
        assertTrue(PathTestPlan.withWake(beeps, rate, 0) === beeps)
        val line = AnnounceDiag.pathTest("t", 60_000, withKeeper = true, bassStartedBefore = 1, devices = "USB_DEVICE", note = "wake=600ms")
        assertTrue(line, line.endsWith("keeper=on beeps=10 bassStarted=1 dev=USB_DEVICE wake=600ms"))
    }

    @Test
    fun theBeepsStartWithoutAClick() {
        val s = PathTestPlan.render(44100)
        assertEquals(0f, s[0], 1e-6f)
    }

    @Test
    fun frequenciesAreRecoveredByZeroCrossings() {
        val rate = 44100
        val s = PathTestPlan.render(rate)
        for (i in listOf(0, 4, 9)) {
            val start = rate * PathTestPlan.startMs(i) / 1000
            val end = start + rate * PathTestPlan.BEEP_MS / 1000
            var crossings = 0
            for (n in start + 1 until end) if ((s[n - 1] < 0) != (s[n] < 0)) crossings++
            val hz = crossings / 2.0 / (PathTestPlan.BEEP_MS / 1000.0)
            assertEquals("beep $i", PathTestPlan.frequencyHz(i), hz, 60.0)
        }
    }

    @Test
    fun lostMsFollowsTheCountOfHeardBeeps() {
        assertEquals(0, PathTestPlan.lostMs(10))
        assertEquals(300, PathTestPlan.lostMs(7))
        assertEquals(1000, PathTestPlan.lostMs(0))
        assertEquals(1000, PathTestPlan.lostMs(-3))
        assertEquals(listOf(0L, 10_000L, 60_000L, 300_000L), PathTestPlan.IDLE_OPTIONS_MS)
    }
}
