package com.smsoft.carnavigationhelper.diag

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
    fun theLineCarriesTheEngineIdleAndTheWarmLineItsFields() {
        assertTrue(AnnounceDiag.line(sample().copy(engineIdleMs = 1_200_000)).contains(" engineIdle=1200000ms "))
        assertTrue(AnnounceDiag.line(sample()).contains(" engineIdle=-ms "))
        assertEquals("warm render 420ms gap=61000ms", AnnounceDiag.warmLine(420, 61_000))
        assertEquals("warm render 900ms gap=-ms", AnnounceDiag.warmLine(900, null))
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
    fun theLineSaysVoiceSampleRateAndWhetherTheEnhancerAttached() {
        val line = AnnounceDiag.line(sample().copy(voice = "de-de-x-nfh-local", sampleRate = 24000, enhancer = "on(+600mB)"))
        assertTrue(line, line.contains(" voice=de-de-x-nfh-local rate=24000Hz enh=on(+600mB)"))
        // A voice name with a blank stays one field; nothing known: dashes
        assertTrue(AnnounceDiag.line(sample().copy(voice = "Some Voice")).contains(" voice=Some_Voice "))
        val unknown = AnnounceDiag.line(sample())
        assertTrue(unknown, unknown.contains(" voice=- rate=-Hz enh=-"))
        assertTrue(AnnounceDiag.line(sample().copy(enhancer = "failed")).contains(" enh=failed "))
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

    @Test
    fun theLineCarriesTheLevelVolumeFocusAndRoutingFields() {
        val d = sample().copy(
            boxVolume = "9/30", focusMode = "plan", outRmsDb = -12.14, outPeakDb = -1.0, gainDb = 8.0, volumePercent = 100,
            routed = "BUS", ownDuck = "0.80->0.16",
        )
        val line = AnnounceDiag.line(d)
        assertTrue(line, line.contains(" boxVol=9/30 focusMode=plan outRms=-12.1dB peak=-1.0dB gain=8.0dB vol=100% routed=BUS duck=0.80->0.16"))
        // Gap since the last prompt and music are in the same line
        assertTrue(line, line.contains("sincePrompt=65000ms"))
        assertTrue(line, line.contains("ownMusic=false musicActive=false"))
        val unknown = AnnounceDiag.line(sample())
        assertTrue(unknown, unknown.contains(" boxVol=- focusMode=- outRms=- peak=- gain=- vol=- routed=- duck=-"))
    }
}
