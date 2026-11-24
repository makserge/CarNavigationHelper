package com.smsoft.carnavigationhelper.ui.sync

import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.maps.RegionDlState
import com.smsoft.carnavigationhelper.data.transfer.TransferPhase
import com.smsoft.carnavigationhelper.data.transfer.TransferProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

// What the sync progress block shows: the bar, the sizes, the speed, the time left and how calm the numbers stay
class SyncProgressRulesTest {
    private val kb = 1024L
    private val mb = 1024L * kb
    private val gb = 1024L * mb
    private val en = Locale.ENGLISH
    private val de = Locale.GERMAN

    private fun progress(
        phase: TransferPhase = TransferPhase.COPYING,
        done: Long = 0,
        total: Long = 0,
        known: Boolean = true,
        speed: Double? = null,
        filesDone: Int = 0,
        filesTotal: Int = 0,
        current: List<String> = emptyList(),
        streams: Int = 0,
        ceiling: Double? = null,
        eta: Long? = null,
    ) = TransferProgress(phase, filesDone, filesTotal, done, total, known, speed, eta, current, streams, ceiling, 1L)

    // ---- Fraction and percent --------------------------------------------------------------------------------

    @Test
    fun aZeroTotalHasNoFraction() {
        val p = progress(done = 0, total = 0)
        assertNull(SyncProgressRules.fraction(p))
        assertNull(SyncProgressRules.percent(p))
        assertNull(SyncProgressRules.bytesLeft(p))
        assertEquals(SyncBarState.INDETERMINATE, SyncProgressRules.barState(p))
        assertNull(SyncProgressRules.barFraction(p))
    }

    @Test
    fun anUnknownTotalHasNoFractionEvenWithBytes() {
        val p = progress(done = 5 * mb, total = 10 * mb, known = false, speed = 1.0 * mb)
        assertNull(SyncProgressRules.fraction(p))
        assertNull(SyncProgressRules.percent(p))
        assertNull(SyncProgressRules.bytesLeft(p))
        assertEquals(SyncBarState.INDETERMINATE, SyncProgressRules.barState(p))
    }

    @Test
    fun moreDoneThanTotalIsAFullBarAndNeverMore() {
        val p = progress(done = 12 * mb, total = 10 * mb)
        assertEquals(1f, SyncProgressRules.fraction(p)!!, 0f)
        assertEquals(100, SyncProgressRules.percent(p))
        assertEquals(0L, SyncProgressRules.bytesLeft(p))
    }

    @Test
    fun aCounterBelowZeroIsAnEmptyBar() {
        val p = progress(done = -5, total = 10 * mb)
        assertEquals(0f, SyncProgressRules.fraction(p)!!, 0f)
        assertEquals(0, SyncProgressRules.percent(p))
        assertEquals(10 * mb, SyncProgressRules.bytesLeft(p))
    }

    @Test
    fun thePercentIsRoundedDownAndReaches100OnlyAtTheEnd() {
        assertEquals(42, SyncProgressRules.percent(progress(done = 429, total = 1000)))
        assertEquals(99, SyncProgressRules.percent(progress(done = 9_999, total = 10_000)))
        assertEquals(99, SyncProgressRules.percent(progress(done = 3 * gb - 1, total = 3 * gb)))
        assertEquals(100, SyncProgressRules.percent(progress(done = 3 * gb, total = 3 * gb)))
        assertEquals(0, SyncProgressRules.percent(progress(done = 1, total = 3 * gb)))
    }

    // ---- Bar state -------------------------------------------------------------------------------------------

    @Test
    fun theBarFollowsThePhase() {
        val half = { phase: TransferPhase -> progress(phase, done = 5 * mb, total = 10 * mb, speed = 1.0 * mb) }
        assertEquals(SyncBarState.INDETERMINATE, SyncProgressRules.barState(progress(TransferPhase.LISTING)))
        assertEquals(SyncBarState.INDETERMINATE, SyncProgressRules.barState(progress(TransferPhase.PROBING, total = 10 * mb)))
        assertEquals(SyncBarState.RUNNING, SyncProgressRules.barState(half(TransferPhase.COPYING)))
        assertEquals(SyncBarState.INDETERMINATE, SyncProgressRules.barState(half(TransferPhase.VERIFYING)))
        assertEquals(SyncBarState.INDETERMINATE, SyncProgressRules.barState(half(TransferPhase.FINISHING)))
        assertEquals(SyncBarState.STOPPED, SyncProgressRules.barState(half(TransferPhase.STOPPED)))
        assertEquals(SyncBarState.FAILED, SyncProgressRules.barState(half(TransferPhase.FAILED)))
        assertEquals(SyncBarState.DONE, SyncProgressRules.barState(progress(TransferPhase.DONE, done = 10 * mb, total = 10 * mb)))
    }

    @Test
    fun aStoppedOrFailedBarStaysWhereItWasAndADoneBarIsFull() {
        assertEquals(0.5f, SyncProgressRules.barFraction(progress(TransferPhase.STOPPED, done = 5 * mb, total = 10 * mb))!!, 0.001f)
        assertEquals(0.5f, SyncProgressRules.barFraction(progress(TransferPhase.FAILED, done = 5 * mb, total = 10 * mb))!!, 0.001f)
        assertEquals(0f, SyncProgressRules.barFraction(progress(TransferPhase.FAILED))!!, 0f)
        assertEquals(1f, SyncProgressRules.barFraction(progress(TransferPhase.DONE, done = 10 * mb, total = 10 * mb))!!, 0f)
        // Done with nothing to count (unknown total) is full too
        assertEquals(1f, SyncProgressRules.barFraction(progress(TransferPhase.DONE, done = 10 * mb, known = false))!!, 0f)
    }

    @Test
    fun noBytesForAWhileIsStalledButNoSpeedYetIsNot() {
        assertFalse(SyncProgressRules.isStalled(progress(done = mb, total = 10 * mb, speed = null)))
        assertTrue(SyncProgressRules.isStalled(progress(done = mb, total = 10 * mb, speed = 0.0)))
        assertTrue(SyncProgressRules.isStalled(progress(done = mb, total = 10 * mb, speed = 1023.0)))
        assertFalse(SyncProgressRules.isStalled(progress(done = mb, total = 10 * mb, speed = 1024.0)))
        // Only a copy can stand still
        assertFalse(SyncProgressRules.isStalled(progress(TransferPhase.VERIFYING, done = mb, total = 10 * mb, speed = 0.0)))
        assertEquals(SyncBarState.STALLED, SyncProgressRules.barState(progress(done = mb, total = 10 * mb, speed = 0.0)))
    }

    @Test
    fun aRunThatEndedShortIsNotShownAsDone() {
        val short = progress(TransferPhase.DONE, done = 6 * mb, total = 10 * mb)
        assertTrue(SyncProgressRules.incomplete(short))
        assertEquals(SyncBarState.STOPPED, SyncProgressRules.barState(short))
        assertEquals(0.6f, SyncProgressRules.barFraction(short)!!, 0.001f)
        assertEquals(R.string.sync_progress_phase_incomplete_music, SyncProgressRules.phaseText(short, SyncKind.MUSIC))
        assertEquals(R.string.sync_progress_phase_incomplete_regions, SyncProgressRules.phaseText(short, SyncKind.REGIONS))
        // The counters are rounded: a few kB short is complete
        val nearly = progress(TransferPhase.DONE, done = 10 * mb - 16 * kb, total = 10 * mb)
        assertFalse(SyncProgressRules.incomplete(nearly))
        assertEquals(SyncBarState.DONE, SyncProgressRules.barState(nearly))
        // Without a known total there is nothing to compare
        assertFalse(SyncProgressRules.incomplete(progress(TransferPhase.DONE, done = 6 * mb, total = 10 * mb, known = false)))
        assertFalse(SyncProgressRules.incomplete(progress(TransferPhase.COPYING, done = 6 * mb, total = 10 * mb)))
    }

    @Test
    fun activeAndShownStates() {
        assertFalse(SyncProgressRules.isActive(null))
        assertFalse(SyncProgressRules.showBlock(null))
        for (phase in TransferPhase.entries) {
            val ended = phase == TransferPhase.DONE || phase == TransferPhase.STOPPED || phase == TransferPhase.FAILED
            assertEquals(phase.name, !ended, SyncProgressRules.isActive(progress(phase)))
            assertEquals(phase.name, ended, SyncProgressRules.isEnded(phase))
            // A run without anything to copy leaves no block behind; a running one always shows
            assertEquals(phase.name, !ended, SyncProgressRules.showBlock(progress(phase)))
            assertTrue(phase.name, SyncProgressRules.showBlock(progress(phase, done = mb, total = 2 * mb)))
        }
        assertTrue(SyncProgressRules.showBlock(progress(TransferPhase.FAILED, filesTotal = 3)))
    }

    // ---- Phase texts -----------------------------------------------------------------------------------------

    @Test
    fun everyPhaseHasItsOwnTextForMusicAndForRegions() {
        for (kind in SyncKind.entries) {
            val ids = TransferPhase.entries.map { SyncProgressRules.phaseText(it, kind) }
            assertEquals(kind.name, TransferPhase.entries.size, ids.toSet().size)
            assertTrue(ids.all { it != 0 })
        }
        assertEquals(R.string.sync_progress_phase_listing, SyncProgressRules.phaseText(TransferPhase.LISTING, SyncKind.MUSIC))
        assertEquals(R.string.sync_progress_phase_probing, SyncProgressRules.phaseText(TransferPhase.PROBING, SyncKind.MUSIC))
        assertEquals(R.string.sync_progress_phase_copying_music, SyncProgressRules.phaseText(TransferPhase.COPYING, SyncKind.MUSIC))
        assertEquals(R.string.sync_progress_phase_copying_regions, SyncProgressRules.phaseText(TransferPhase.COPYING, SyncKind.REGIONS))
        assertEquals(R.string.sync_progress_phase_verifying, SyncProgressRules.phaseText(TransferPhase.VERIFYING, SyncKind.REGIONS))
        assertEquals(R.string.sync_progress_phase_finishing, SyncProgressRules.phaseText(TransferPhase.FINISHING, SyncKind.MUSIC))
        assertEquals(R.string.sync_progress_phase_done_music, SyncProgressRules.phaseText(TransferPhase.DONE, SyncKind.MUSIC))
        assertEquals(R.string.sync_progress_phase_done_regions, SyncProgressRules.phaseText(TransferPhase.DONE, SyncKind.REGIONS))
        assertEquals(R.string.sync_progress_phase_stopped_music, SyncProgressRules.phaseText(TransferPhase.STOPPED, SyncKind.MUSIC))
        assertEquals(R.string.sync_progress_phase_stopped_regions, SyncProgressRules.phaseText(TransferPhase.STOPPED, SyncKind.REGIONS))
        assertEquals(R.string.sync_progress_phase_failed_music, SyncProgressRules.phaseText(TransferPhase.FAILED, SyncKind.MUSIC))
        assertEquals(R.string.sync_progress_phase_failed_regions, SyncProgressRules.phaseText(TransferPhase.FAILED, SyncKind.REGIONS))
        // A complete run keeps the plain text of its phase
        val done = progress(TransferPhase.DONE, done = mb, total = mb)
        assertEquals(R.string.sync_progress_phase_done_music, SyncProgressRules.phaseText(done, SyncKind.MUSIC))
    }

    // ---- Sizes -----------------------------------------------------------------------------------------------

    @Test
    fun sizesAreGbWithTwoDecimalsMbWithOneAndWholeKb() {
        assertEquals("1.44 GB", SyncProgressRules.formatBytes(1_546_188_226L, en))
        assertEquals("3.42 GB", SyncProgressRules.formatBytes(3_672_198_349L, en))
        assertEquals("1.00 GB", SyncProgressRules.formatBytes(gb, en))
        assertEquals("120.3 MB", SyncProgressRules.formatBytes(126_143_693L, en))
        assertEquals("1.0 MB", SyncProgressRules.formatBytes(mb, en))
        assertEquals("1024.0 MB", SyncProgressRules.formatBytes(gb - 1, en))
        assertEquals("500 kB", SyncProgressRules.formatBytes(512_000L, en))
        assertEquals("0 kB", SyncProgressRules.formatBytes(0L, en))
        assertEquals("0 kB", SyncProgressRules.formatBytes(-10L, en))
    }

    @Test
    fun bothNumbersOfAPairUseTheUnitOfTheTotal() {
        // 300 MB of 3.42 GB reads "0.29 GB of 3.42 GB", not "300.0 MB of 3.42 GB"
        assertEquals("0.29 GB", SyncProgressRules.formatBytes(300 * mb, en, unitOf = 3_672_198_349L))
        assertEquals("0.00 GB", SyncProgressRules.formatBytes(0, en, unitOf = 2 * gb))
        assertEquals("0.5 MB", SyncProgressRules.formatBytes(512 * kb, en, unitOf = 20 * mb))
    }

    @Test
    fun sizesUseTheDecimalSignOfTheLanguage() {
        assertEquals("1,44 GB", SyncProgressRules.formatBytes(1_546_188_226L, de))
        assertEquals("120,3 MB", SyncProgressRules.formatBytes(126_143_693L, de))
        assertEquals("1,9 GB", SyncProgressRules.formatLeft(2_040_109_466L, de))
        assertEquals("8,3 MB/s", SyncProgressRules.formatSpeed(8.3 * mb, de))
    }

    @Test
    fun whatIsLeftIsCoarser() {
        assertEquals("1.9 GB", SyncProgressRules.formatLeft(2_040_109_466L, en))
        assertEquals("1.0 GB", SyncProgressRules.formatLeft(gb, en))
        assertEquals("320 MB", SyncProgressRules.formatLeft(320 * mb, en))
        assertEquals("1 MB", SyncProgressRules.formatLeft(mb, en))
        assertEquals("12 kB", SyncProgressRules.formatLeft(12 * kb, en))
        assertEquals("0 kB", SyncProgressRules.formatLeft(-1, en))
    }

    // ---- Speed -----------------------------------------------------------------------------------------------

    @Test
    fun speedIsWholeMbFromTenOneDecimalBelowAndKbBelowOne() {
        assertEquals("38 MB/s", SyncProgressRules.formatSpeed(38.2 * mb, en))
        assertEquals("10 MB/s", SyncProgressRules.formatSpeed(10.0 * mb, en))
        // Rounded before the form is chosen: never "10.0 MB/s"
        assertEquals("10 MB/s", SyncProgressRules.formatSpeed(9.96 * mb, en))
        assertEquals("9.9 MB/s", SyncProgressRules.formatSpeed(9.94 * mb, en))
        assertEquals("8.3 MB/s", SyncProgressRules.formatSpeed(8.3 * mb, en))
        assertEquals("1.0 MB/s", SyncProgressRules.formatSpeed(1.0 * mb, en))
        // Never "1020 kB/s"
        assertEquals("1.0 MB/s", SyncProgressRules.formatSpeed(1020.0 * kb, en))
        assertEquals("850 kB/s", SyncProgressRules.formatSpeed(853.0 * kb, en))
        assertEquals("100 kB/s", SyncProgressRules.formatSpeed(100.0 * kb, en))
        assertEquals("50 kB/s", SyncProgressRules.formatSpeed(50.2 * kb, en))
        assertEquals("0 kB/s", SyncProgressRules.formatSpeed(0.0, en))
        assertEquals("0 kB/s", SyncProgressRules.formatSpeed(-5.0, en))
    }

    @Test
    fun theSpeedOnTheScreenTakesTheFirstValueAndThenMovesCalmly() {
        val r = SpeedReadout()
        assertEquals(8.0 * mb, r.update(0, 8.0 * mb)!!, 0.0)
        // A ripple of a percent does not change the number
        assertEquals(8.0 * mb, r.update(250, 8.1 * mb)!!, 0.0)
        assertEquals(8.0 * mb, r.update(500, 7.95 * mb)!!, 0.0)
        // A jump of the input is not shown within the same second
        assertEquals(8.0 * mb, r.update(750, 16.0 * mb)!!, 0.0)
        // ... and then the number walks toward it instead of jumping there
        var last = 8.0 * mb
        var changes = 0
        var t = 750L
        var atOneSecond = 0.0
        while (t < 30_000) {
            t += 250
            val shown = r.update(t, 16.0 * mb)!!
            assertTrue("never back down on the way up", shown >= last)
            if (shown != last) changes++
            last = shown
            if (t == 1_000L) atOneSecond = shown
        }
        assertTrue(atOneSecond > 8.0 * mb && atOneSecond < 12.0 * mb)
        // At most one change a second
        assertTrue("changes=$changes", changes <= 30)
        // It ends at the new speed (within the step it ignores)
        assertEquals(16.0 * mb, last, 0.035 * 16.0 * mb)
    }

    @Test
    fun theShownSpeedNeverChangesMoreThanOnceASecond() {
        val r = SpeedReadout()
        var t = 0L
        var last = r.update(t, 5.0 * mb)!!
        var lastChangeAt = 0L
        // A noisy input between 2 and 12 MB/s
        for (i in 1..400) {
            t += 100
            val input = (7.0 + 5.0 * Math.sin(i * 1.7)) * mb
            val shown = r.update(t, input)!!
            if (shown != last) {
                assertTrue("changed after ${t - lastChangeAt} ms", t - lastChangeAt >= 1_000)
                lastChangeAt = t
                last = shown
            }
            // The shown value stays near the middle of the noise, far from its ends
            if (t > 5_000) assertTrue("shown=${shown / mb}", shown > 5.0 * mb && shown < 9.0 * mb)
        }
    }

    @Test
    fun aStandstillAndItsEndAreShownAtOnce() {
        val r = SpeedReadout()
        r.update(0, 8.0 * mb)
        r.update(250, 8.0 * mb)
        assertEquals(0.0, r.update(500, 0.0)!!, 0.0)
        // The first bytes after it start a fresh average: no slow climb from zero
        assertEquals(3.0 * mb, r.update(750, 3.0 * mb)!!, 0.0)
    }

    @Test
    fun noSpeedGivesNoNumberAndForgetsTheAverage() {
        val r = SpeedReadout()
        assertNull(r.update(0, null))
        assertEquals(8.0 * mb, r.update(100, 8.0 * mb)!!, 0.0)
        assertNull(r.update(200, null))
        // A new start is not mixed with the old average
        assertEquals(2.0 * mb, r.update(300, 2.0 * mb)!!, 0.0)
        // A clock that went back (a new run) starts again too
        assertEquals(6.0 * mb, r.update(10, 6.0 * mb)!!, 0.0)
    }

    // ---- Time left -------------------------------------------------------------------------------------------

    @Test
    fun theTimeLeftIsSaidTheWayAPersonWould() {
        assertEquals(EtaPhrase.Calculating, SyncProgressRules.etaPhrase(null))
        assertEquals(EtaPhrase.Calculating, SyncProgressRules.etaPhrase(-1))
        assertEquals(EtaPhrase.UnderMinute, SyncProgressRules.etaPhrase(0))
        assertEquals(EtaPhrase.UnderMinute, SyncProgressRules.etaPhrase(44))
        assertEquals(EtaPhrase.Minutes(1), SyncProgressRules.etaPhrase(45))
        assertEquals(EtaPhrase.Minutes(1), SyncProgressRules.etaPhrase(89))
        assertEquals(EtaPhrase.Minutes(2), SyncProgressRules.etaPhrase(90))
        assertEquals(EtaPhrase.Minutes(12), SyncProgressRules.etaPhrase(12 * 60))
        assertEquals(EtaPhrase.Minutes(12), SyncProgressRules.etaPhrase(12 * 60 + 29))
        assertEquals(EtaPhrase.Minutes(13), SyncProgressRules.etaPhrase(12 * 60 + 30))
        assertEquals(EtaPhrase.Minutes(59), SyncProgressRules.etaPhrase(3_569))
        // From an hour on: steps of five minutes, never "1 h 60 min"
        assertEquals(EtaPhrase.Hours(1, 0), SyncProgressRules.etaPhrase(3_570))
        assertEquals(EtaPhrase.Hours(1, 0), SyncProgressRules.etaPhrase(3_600))
        assertEquals(EtaPhrase.Hours(1, 30), SyncProgressRules.etaPhrase(5_400))
        assertEquals(EtaPhrase.Hours(1, 55), SyncProgressRules.etaPhrase(6_900))
        assertEquals(EtaPhrase.Hours(2, 0), SyncProgressRules.etaPhrase(7_199))
        assertEquals(EtaPhrase.Hours(30, 0), SyncProgressRules.etaPhrase(30L * 3_600))
        for (s in 3_570L..40_000L step 7) {
            val h = SyncProgressRules.etaPhrase(s) as EtaPhrase.Hours
            assertTrue("$s", h.minutes in 0..55 && h.minutes % 5 == 0 && h.hours >= 1)
        }
    }

    @Test
    fun theTimeLeftNeedsATotalAndASpeed() {
        assertNull(SyncProgressRules.etaSeconds(null, 1.0 * mb))
        assertNull(SyncProgressRules.etaSeconds(10 * mb, null))
        // Standing still: no promise
        assertNull(SyncProgressRules.etaSeconds(10 * mb, 0.0))
        assertNull(SyncProgressRules.etaSeconds(10 * mb, 1000.0))
        assertEquals(11L, SyncProgressRules.etaSeconds(10 * mb, 1.0 * mb))
        assertEquals(0L, SyncProgressRules.etaSeconds(0, 1.0 * mb))
        assertEquals(0L, SyncProgressRules.etaSeconds(-5, 1.0 * mb))
    }

    @Test
    fun theShownTimeLeftIsHeldAndOnlyABigChangeBreaksIn() {
        val r = EtaReadout()
        assertEquals(600L, r.update(0, 600))
        // A little shorter or longer a moment later: the text stays
        assertEquals(600L, r.update(1_000, 590))
        assertEquals(600L, r.update(2_000, 640))
        // Much longer (the link dropped): shown at once
        assertEquals(1_200L, r.update(3_000, 1_200))
        assertEquals(1_200L, r.update(4_000, 1_150))
        // After the hold time the newest estimate is taken
        assertEquals(1_100L, r.update(8_000, 1_100))
        // Appearing and going away are never held back
        assertNull(r.update(8_100, null))
        assertNull(r.update(8_200, null))
        assertEquals(30L, r.update(8_300, 30))
        // Short times: a few seconds of difference are no jump
        assertEquals(30L, r.update(8_400, 20))
    }

    // ---- Files, link -----------------------------------------------------------------------------------------

    @Test
    fun filesDoneNeverPassTheTotal() {
        assertNull(SyncProgressRules.filesDone(progress(filesDone = 3, filesTotal = 0)))
        assertEquals(3, SyncProgressRules.filesDone(progress(filesDone = 3, filesTotal = 20)))
        assertEquals(20, SyncProgressRules.filesDone(progress(filesDone = 25, filesTotal = 20)))
        assertEquals(0, SyncProgressRules.filesDone(progress(filesDone = -1, filesTotal = 20)))
    }

    @Test
    fun theCurrentFileIsShownByItsOwnName() {
        assertNull(SyncProgressRules.currentFiles(emptyList()))
        assertNull(SyncProgressRules.currentFiles(listOf("", "  ")))
        assertEquals(CurrentFiles("01 Song.mp3", 0), SyncProgressRules.currentFiles(listOf("Album/CD 1/01 Song.mp3")))
        assertEquals(CurrentFiles("01 Song.mp3", 3), SyncProgressRules.currentFiles(listOf("A/01 Song.mp3", "A/02.mp3", "B/03.mp3", "04.mp3")))
        assertEquals("map.pmtiles", SyncProgressRules.fileName("map.pmtiles"))
        assertEquals("b.tar", SyncProgressRules.fileName("a\\b.tar"))
        assertEquals("Album", SyncProgressRules.fileName("Music/Album/"))
    }

    @Test
    fun theLinkLineSaysWhetherTheNetworkIsTheLimit() {
        assertNull(SyncProgressRules.linkInfo(progress(), null))
        // Streams only: no link measured
        assertEquals(LinkInfo(4, null, null), SyncProgressRules.linkInfo(progress(streams = 4), 8.0 * mb))
        val measured = progress(streams = 4, ceiling = 10.0 * mb)
        assertEquals(LinkInfo(4, 10.0 * mb, LinkUse.AtLimit), SyncProgressRules.linkInfo(measured, 8.0 * mb))
        assertEquals(LinkInfo(4, 10.0 * mb, LinkUse.AtLimit), SyncProgressRules.linkInfo(measured, 12.0 * mb))
        assertEquals(LinkInfo(4, 10.0 * mb, LinkUse.Share(79)), SyncProgressRules.linkInfo(measured, 7.99 * mb))
        assertEquals(LinkInfo(4, 10.0 * mb, LinkUse.Share(22)), SyncProgressRules.linkInfo(measured, 2.2 * mb))
        assertEquals(LinkInfo(4, 10.0 * mb, LinkUse.Share(1)), SyncProgressRules.linkInfo(measured, 2.0 * kb))
        // No speed (yet, or standing still): only the facts
        assertEquals(LinkInfo(4, 10.0 * mb, null), SyncProgressRules.linkInfo(measured, null))
        assertEquals(LinkInfo(4, 10.0 * mb, null), SyncProgressRules.linkInfo(measured, 0.0))
        // Outside the copy nothing is compared
        assertEquals(LinkInfo(4, 10.0 * mb, null), SyncProgressRules.linkInfo(measured.copy(phase = TransferPhase.VERIFYING), 8.0 * mb))
        // A measured link of nothing is no measurement
        assertNull(SyncProgressRules.linkInfo(progress(ceiling = 0.0), 8.0 * mb))
        assertEquals(LinkInfo(0, 10.0 * mb, LinkUse.AtLimit), SyncProgressRules.linkInfo(progress(ceiling = 10.0 * mb), 9.0 * mb))
    }

    // ---- Regions row -----------------------------------------------------------------------------------------

    @Test
    fun aRegionRowKeepsItsBytesAndTakesSpeedAndStreamsFromTheEngine() {
        val dl = RegionDlState.Downloading(bytesDone = 100 * mb, totalBytes = 400 * mb, etaSeconds = 70, bytesPerSecond = 4.0 * mb)
        val hub = progress(
            done = 90 * mb, total = 380 * mb, speed = 5.0 * mb, filesDone = 1, filesTotal = 3,
            current = listOf("a.pmtiles"), streams = 3, ceiling = 9.0 * mb, eta = 60,
        )
        val p = SyncProgressRules.regionProgress(dl, hub)
        assertEquals(TransferPhase.COPYING, p.phase)
        assertEquals(100 * mb, p.bytesDone)
        assertEquals(400 * mb, p.bytesTotal)
        assertTrue(p.bytesTotalKnown)
        assertEquals(5.0 * mb, p.bytesPerSecond!!, 0.0)
        assertEquals(60L, p.etaSeconds)
        assertEquals(3, p.streams)
        assertEquals(9.0 * mb, p.ceilingBytesPerSecond!!, 0.0)
        assertEquals(listOf("a.pmtiles"), p.currentFiles)
        assertEquals(1, p.filesDone)
        assertEquals(3, p.filesTotal)
        assertEquals(25, SyncProgressRules.percent(p))
    }

    @Test
    fun aRegionRowWithoutALiveEngineUsesItsOwnEstimate() {
        val dl = RegionDlState.Downloading(bytesDone = 100 * mb, totalBytes = 400 * mb, etaSeconds = 70, bytesPerSecond = 4.0 * mb)
        for (hub in listOf(null, progress(TransferPhase.DONE, done = mb, total = mb, speed = 9.0 * mb, streams = 4))) {
            val p = SyncProgressRules.regionProgress(dl, hub)
            assertEquals(4.0 * mb, p.bytesPerSecond!!, 0.0)
            assertEquals(70L, p.etaSeconds)
            assertEquals(0, p.streams)
            assertNull(p.ceilingBytesPerSecond)
        }
        // "0" is the row's word for "not known yet"
        assertNull(SyncProgressRules.regionProgress(dl.copy(bytesPerSecond = 0.0, etaSeconds = null), null).bytesPerSecond)
        // Checking the file: a moving bar, whatever the engine still says
        val checking = SyncProgressRules.regionProgress(dl.copy(verifying = true), progress(speed = 5.0 * mb))
        assertEquals(TransferPhase.VERIFYING, checking.phase)
        assertEquals(SyncBarState.INDETERMINATE, SyncProgressRules.barState(checking))
        // A pack without a size has no bar to fill
        assertFalse(SyncProgressRules.regionProgress(RegionDlState.Downloading(0, 0), null).bytesTotalKnown)
    }

    // ---- Map card --------------------------------------------------------------------------------------------

    @Test
    fun theMapCardFollowsTheRunningTransferMusicFirst() {
        val running = progress(done = mb, total = 2 * mb)
        val ended = progress(TransferPhase.DONE, done = mb, total = mb)
        assertNull(SyncProgressRules.mapCardSource(null, null))
        assertNull(SyncProgressRules.mapCardSource(ended, ended))
        assertEquals(SyncKind.MUSIC, SyncProgressRules.mapCardSource(running, null))
        assertEquals(SyncKind.MUSIC, SyncProgressRules.mapCardSource(running, running))
        assertEquals(SyncKind.REGIONS, SyncProgressRules.mapCardSource(ended, running))
        assertEquals(SyncKind.REGIONS, SyncProgressRules.mapCardSource(null, progress(TransferPhase.LISTING)))
    }

    @Test
    fun theMapCardIsOnTheIdleMapOnly() {
        assertTrue(SyncProgressRules.mapCardAllowed(mapInFront = true, navigating = false, startDialogShown = false, panelOpen = false))
        // Never while navigating, whatever else is true
        for (front in listOf(true, false)) for (dialog in listOf(true, false)) for (panel in listOf(true, false)) {
            assertFalse(SyncProgressRules.mapCardAllowed(front, navigating = true, startDialogShown = dialog, panelOpen = panel))
        }
        assertFalse(SyncProgressRules.mapCardAllowed(mapInFront = true, navigating = false, startDialogShown = true, panelOpen = false))
        assertFalse(SyncProgressRules.mapCardAllowed(mapInFront = true, navigating = false, startDialogShown = false, panelOpen = true))
        assertFalse(SyncProgressRules.mapCardAllowed(mapInFront = false, navigating = false, startDialogShown = false, panelOpen = false))
    }

    @Test
    fun thePillTakesTheFullestLineThatFits() {
        val lines = listOf("42 % · 8.3 MB/s · about 4 min left", "42 % · about 4 min left", "42 %")
        val width = { s: String -> s.length * 10f }
        assertEquals(lines[0], SyncProgressRules.firstThatFits(lines, 400f, width))
        assertEquals(lines[1], SyncProgressRules.firstThatFits(lines, 300f, width))
        assertEquals(lines[2], SyncProgressRules.firstThatFits(lines, 100f, width))
        // Nothing fits: the shortest, cut off by the text itself
        assertEquals(lines[2], SyncProgressRules.firstThatFits(lines, 10f, width))
        assertNull(SyncProgressRules.firstThatFits(emptyList<String>(), 100f, width))
    }

    // ---- Screen reader and notification pacing ---------------------------------------------------------------

    @Test
    fun theSpokenSummaryChangesEveryTenSecondsNotEverySecond() {
        val hold = DescriptionHold()
        assertEquals("42 percent", hold.update(0, "copying", "42 percent"))
        var spoken = 1
        var last = "42 percent"
        for (second in 1..60) {
            val text = hold.update(second * 1_000L, "copying", "${42 + second} percent")
            if (text != last) spoken++
            last = text
        }
        // The first text and one per ten seconds of the minute
        assertEquals(7, spoken)
        assertEquals("102 percent", last)
    }

    @Test
    fun aNewStateIsSpokenAtOnce() {
        val hold = DescriptionHold()
        assertEquals("copying 42", hold.update(0, "copying", "copying 42"))
        assertEquals("copying 42", hold.update(1_000, "copying", "copying 43"))
        assertEquals("failed", hold.update(1_500, "failed", "failed"))
        assertEquals("failed", hold.update(2_000, "failed", "failed again"))
        // A clock that went back does not freeze the text
        assertEquals("early", DescriptionHold().apply { update(50_000, "a", "late") }.update(10, "a", "early"))
    }

    @Test
    fun theNotificationIsPostedAtMostEveryTwoSeconds() {
        val pacer = NotificationPacer()
        assertTrue(pacer.shouldPost(0, TransferPhase.COPYING, "1 %"))
        var posts = 1
        // Four updates a second for a minute, the text changes every time
        for (i in 1..240) {
            if (pacer.shouldPost(i * 250L, TransferPhase.COPYING, "${1 + i} %")) posts++
        }
        assertEquals(31, posts)
    }

    @Test
    fun theSameTextIsNeverPostedTwiceAndANewPhaseIsPostedAtOnce() {
        val pacer = NotificationPacer()
        assertTrue(pacer.shouldPost(0, TransferPhase.LISTING, "Reading"))
        assertFalse(pacer.shouldPost(10_000, TransferPhase.LISTING, "Reading"))
        // The copy starts 100 ms later: not held back by the two seconds
        assertTrue(pacer.shouldPost(10_100, TransferPhase.COPYING, "1 %"))
        assertFalse(pacer.shouldPost(10_200, TransferPhase.COPYING, "2 %"))
        assertTrue(pacer.shouldPost(12_100, TransferPhase.COPYING, "3 %"))
        // A clock that went back does not block the next post
        assertTrue(pacer.shouldPost(5, TransferPhase.COPYING, "4 %"))
    }

    private fun nowMs() = System.nanoTime() / 1_000_000

    @Test
    fun aStateHeldBackByTheIntervalIsPostedWhenNothingNewerComes() = kotlinx.coroutines.runBlocking {
        // The stall: "copying" is posted, the speed falls to zero 30 ms later and then nothing more is emitted
        val states = kotlinx.coroutines.flow.flow {
            emit("42 % · 8 MB/s")
            kotlinx.coroutines.delay(30)
            emit("42 % · waiting for the connection")
        }
        val posted = ArrayList<String>()
        postPaced(states, NotificationPacer(200), 200, ::nowMs, { s, _ -> TransferPhase.COPYING to s }) { _, text -> posted.add(text) }
        assertEquals(listOf("42 % · 8 MB/s", "42 % · waiting for the connection"), posted)
    }

    @Test
    fun aSteadyStreamOfStatesIsStillPacedAndEndsWithTheLastOne() = kotlinx.coroutines.runBlocking {
        val states = kotlinx.coroutines.flow.flow {
            for (i in 1..40) {
                emit("$i %")
                kotlinx.coroutines.delay(25)
            }
        }
        val posted = ArrayList<String>()
        postPaced(states, NotificationPacer(200), 200, ::nowMs, { s, _ -> TransferPhase.COPYING to s }) { _, text -> posted.add(text) }
        // About a second of states, one post per 200 ms: far fewer posts than states, none twice, the last state shown
        assertTrue("posts: $posted", posted.size in 3..12)
        assertEquals(posted.distinct(), posted)
        assertEquals("40 %", posted.last())
    }

    @Test
    fun aStateThatIsNotShownIsNotPosted() = kotlinx.coroutines.runBlocking {
        val posted = ArrayList<String>()
        postPaced(kotlinx.coroutines.flow.flowOf("", "a"), NotificationPacer(50), 50, ::nowMs, { s, _ -> if (s.isEmpty()) null else TransferPhase.COPYING to s }) { _, text -> posted.add(text) }
        assertEquals(listOf("a"), posted)
    }
}
