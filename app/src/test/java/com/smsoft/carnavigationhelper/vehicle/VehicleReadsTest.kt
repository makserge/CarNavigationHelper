package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ui.CellCheckView
import com.smsoft.carnavigationhelper.vehicle.ui.CellHold
import com.smsoft.carnavigationhelper.vehicle.ui.DtcSession
import com.smsoft.carnavigationhelper.vehicle.ui.DtcUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** V1: the cells of a running check stay on the screen between chunks; Back stops the check. */
class CellHoldTest {
    private val total = VehicleProtocol.CELL_TOTAL

    private fun block(attempted: Int, complete: Boolean, at: Long = attempted.toLong()) =
        CellBlock(List(total) { if (it < attempted) 3800 + it else null }, 1000, at, attempted, complete)

    @Test
    fun theGridFillsChunkByChunkAndNeverBlanksBetweenThem() {
        val hold = CellHold()
        val old = block(108, true, at = 1)
        // before: the old result is shown
        assertSame(old, hold.update(CellBlockState.Ready(old), CellCheckState.Idle))
        // the check starts: the old result stays on the screen until the first chunk of this check replaces it
        assertSame(old, hold.update(CellBlockState.Ready(old), CellCheckState.Running(0, total)))
        assertSame("still the old block of the link", old, hold.update(CellBlockState.Ready(old), CellCheckState.Running(0, total)))
        // chunk 1 arrives
        val c1 = block(20, false, at = 2)
        assertSame(c1, hold.update(CellBlockState.Ready(c1), CellCheckState.Running(20, total)))
        // the link goes through Loading for the next chunk: the cells read stay
        assertSame(c1, hold.update(CellBlockState.Loading(0, 0), CellCheckState.Running(20, total)))
        assertSame(c1, hold.update(CellBlockState.Loading(1, 3), CellCheckState.Running(20, total)))
        val c2 = block(40, false, at = 3)
        assertSame(c2, hold.update(CellBlockState.Ready(c2), CellCheckState.Running(40, total)))
        assertSame(c2, hold.update(CellBlockState.Loading(0, 0), CellCheckState.Running(40, total)))
        val done = block(108, true, at = 4)
        assertSame(done, hold.update(CellBlockState.Ready(done), CellCheckState.Done(5)))
        assertEquals(108, done.cellMv.count { it != null })
    }

    @Test
    fun aStoppedCheckKeepsItsPartialResultAndSaysSo() {
        val hold = CellHold()
        val c1 = block(40, false)
        hold.update(CellBlockState.Idle, CellCheckState.Running(0, total))
        hold.update(CellBlockState.Ready(c1), CellCheckState.Running(40, total))
        hold.update(CellBlockState.Loading(0, 0), CellCheckState.Running(40, total))
        val shown = hold.update(CellBlockState.Failed, CellCheckState.Failed(CheckProblem.STOPPED))
        assertSame(c1, shown)
        assertEquals(40, CellCheckView.partialCells(shown, CellCheckState.Failed(CheckProblem.STOPPED)))
        assertNull("while running it is progress, not partial", CellCheckView.partialCells(shown, CellCheckState.Running(40, total)))
        assertNull(CellCheckView.partialCells(block(108, true), CellCheckState.Done(1)))
        assertNull(CellCheckView.partialCells(null, CellCheckState.Failed(CheckProblem.STOPPED)))
    }

    @Test
    fun aStoppedPartialResultSurvivesLeavingTheScreenAndShowsUntilNewDataReplacesIt() {
        // the check was stopped at 37 cells: the link keeps the block (Ready), a new screen starts with a new hold
        val partial = block(37, false, at = 5)
        val hold = CellHold()
        val shown = hold.update(CellBlockState.Ready(partial), CellCheckState.Idle)
        assertSame(partial, shown)
        assertEquals(37, CellCheckView.partialCells(shown, CellCheckState.Idle))
        // a later Check: the partial result stays while it runs, until the first new chunk
        assertSame(partial, hold.update(CellBlockState.Ready(partial), CellCheckState.Running(0, total)))
        assertSame(partial, hold.update(CellBlockState.Loading(0, 0), CellCheckState.Running(0, total)))
        val c1 = block(20, false, at = 6)
        assertSame(c1, hold.update(CellBlockState.Ready(c1), CellCheckState.Running(20, total)))
    }

    @Test
    fun theSendTimeOfAFaultCodeRequestFollowsTheAdapterSpacing() {
        val s = DtcSession.SPACING_MS
        assertEquals(1_000L, DtcSession.sendAt(null, 1_000))
        assertEquals("a second request right after the first waits", 1_000 + s, DtcSession.sendAt(1_000, 1_800))
        assertEquals("a request still queued is replaced and keeps its slot", 1_000 + s, DtcSession.sendAt(1_000 + s, 2_500))
        assertEquals("long after the last one it goes at once", 20_000L, DtcSession.sendAt(1_000, 20_000))
        assertEquals("10v: a request behind a read that still runs waits for it (the link serialises)", 1_800L + DtcSession.SERIAL_EXTRA_MS, DtcSession.sendAt(1_000, 1_800, superseding = true))
        assertEquals("also when the one before is still queued", 1_800L + DtcSession.SERIAL_EXTRA_MS, DtcSession.sendAt(1_000 + s, 1_800, superseding = true))
    }

    @Test
    fun aCheckThatFailsBeforeAnyChunkKeepsTheOldResultVisible() {
        val hold = CellHold()
        val old = block(108, true, at = 1)
        hold.update(CellBlockState.Ready(old), CellCheckState.Idle)
        hold.update(CellBlockState.Ready(old), CellCheckState.Running(0, total))
        assertSame(old, hold.update(CellBlockState.Ready(old), CellCheckState.Failed(CheckProblem.NOT_READY)))
    }

    @Test
    fun aResetOfTheLinkClearsTheCells() {
        val hold = CellHold()
        hold.update(CellBlockState.Ready(block(108, true)), CellCheckState.Idle)
        assertNull(hold.update(CellBlockState.Idle, CellCheckState.Idle))
    }

    @Test
    fun backStopsARunningCheckAndIsHandledByTheScreenOnlyWhenItHasSomethingToDo() {
        val running = CellCheckState.Running(20, total)
        assertTrue(CellCheckView.backStopsCheck(running))
        assertFalse(CellCheckView.backStopsCheck(CellCheckState.Idle))
        assertFalse(CellCheckView.backStopsCheck(CellCheckState.Done(1)))
        assertFalse(CellCheckView.backStopsCheck(CellCheckState.Failed(CheckProblem.STOPPED)))
        assertTrue(CellCheckView.backConsumed(pageOpen = true, check = CellCheckState.Idle))
        assertTrue(CellCheckView.backConsumed(pageOpen = false, check = running))
        assertFalse(CellCheckView.backConsumed(pageOpen = false, check = CellCheckState.Idle))
    }
}

/** V2: one fault code read at a time; the selected unit only; a late answer of another unit is ignored. */
class DtcSessionTest {
    private val sent = ArrayList<Int>()
    private val session = DtcSession { sent += it }

    private fun answer(ecu: Int, seq: Long, codes: Int = 1) =
        DtcResult(ecu, true, 0, List(codes) { DtcRecord("P0A%02X".format(it), 0x08) }, seq)

    @Test
    fun aReadWaitsThenShowsTheAnswerOfThatUnit() {
        assertEquals(DtcUi(), session.ui)
        val id = session.request(0)
        assertNotNull(id)
        assertEquals(listOf(0), sent)
        assertEquals(DtcUi(selected = 0, waiting = true), session.ui)
        session.onAnswer(answer(0, 1))
        assertFalse(session.ui.waiting)
        assertEquals(0, session.ui.selected)
        assertEquals(0, session.ui.result!!.ecu)
    }

    @Test
    fun theSameUnitIsNotAskedTwiceWhileItWaits() {
        session.request(1)
        assertNull(session.request(1))
        assertEquals(listOf(1), sent)
        session.onAnswer(answer(1, 1))
        // after the answer it can be read again
        assertNotNull(session.request(1))
        assertEquals(listOf(1, 1), sent)
        assertNull("the old result is not shown while the new read waits", session.ui.result)
    }

    @Test
    fun switchingStopsTheCurrentReadAndIgnoresItsLateAnswer() {
        session.request(0)
        session.request(2)
        assertEquals("one request per selection, nothing repeated for the first", listOf(0, 2), sent)
        assertEquals(DtcUi(selected = 2, waiting = true), session.ui)
        // 10v: the first unit's read ends first (the link serialises): its result is kept on screen while the selected one still waits
        session.onAnswer(answer(0, 1, codes = 3))
        assertTrue(session.ui.waiting)
        assertEquals(2, session.ui.selected)
        assertEquals(0, session.ui.result!!.ecu)
        assertEquals(3, session.ui.result!!.records.size)
        session.onAnswer(answer(2, 2, codes = 2))
        assertFalse(session.ui.waiting)
        assertEquals(2, session.ui.result!!.ecu)
        assertEquals(2, session.ui.result!!.records.size)
        // and a still later answer of the first changes nothing
        session.onAnswer(answer(0, 3))
        assertEquals(2, session.ui.result!!.ecu)
    }

    @Test
    fun theFirstUnitsResultStaysWhenTheSelectedOneEndsBusy() {
        session.request(0)
        session.request(2)
        session.onAnswer(answer(0, 1))
        session.onBusy(2)
        assertFalse(session.ui.waiting)
        assertTrue(session.ui.busy)
        assertEquals("the first unit's result is still there", 0, session.ui.result!!.ecu)
    }

    @Test
    fun theResultOfAnotherUnitIsNeverShownForTheSelectedOne() {
        session.request(0)
        session.onAnswer(answer(0, 1))
        session.request(1)
        assertNull(session.ui.result)
        assertTrue(session.ui.waiting)
        assertEquals(1, session.ui.selected)
    }

    @Test
    fun anOldAnswerFromBeforeTheScreenIsNeverTakenForTheRead() {
        session.seed(7)
        session.request(0)
        session.onAnswer(answer(0, 7))
        assertTrue("an answer that was there before the request is not the answer to it", session.ui.waiting)
        session.onAnswer(answer(0, 8))
        assertFalse(session.ui.waiting)
    }

    @Test
    fun twoReadsWithTheSameCodesAreTwoAnswers() {
        session.request(0)
        session.onAnswer(answer(0, 1))
        session.request(0)
        assertTrue(session.ui.waiting)
        session.onAnswer(answer(0, 2))          // equal codes, the next number
        assertFalse(session.ui.waiting)
    }

    @Test
    fun noAnswerEndsTheWaitOfThatReadOnly() {
        val first = session.request(0)!!
        val second = session.request(1)!!
        session.onTimeout(first)                                    // the timer of the stopped read
        assertTrue("the selected read still waits", session.ui.waiting)
        session.onTimeout(second)
        assertFalse(session.ui.waiting)
        assertTrue(session.ui.noAnswer)
        assertEquals(1, session.ui.selected)
        // a new read starts clean
        session.request(1)
        assertFalse(session.ui.noAnswer)
        assertTrue(session.ui.waiting)
    }

    @Test
    fun leavingTheScreenGivesUpTheWait() {
        session.request(0)
        session.abandon()
        assertFalse(session.ui.waiting)
        assertFalse(session.ui.noAnswer)
        session.onAnswer(answer(0, 1))
        assertNull(session.ui.result)
    }

    @Test
    fun theNewDtcNumberDoesNotChangeTheParsedAnswer() {
        val parsed = DtcCodec.parse(byteArrayOf(0, 1, 0x22))
        assertEquals(0L, parsed!!.seq)
        assertEquals(parsed.copy(seq = 5), parsed.copy(seq = 5))
        assertTrue(parsed != parsed.copy(seq = 5))
    }

    @Test
    fun aBusyAdapterEndsTheWaitWithTryAgainOnlyForTheAwaitedUnit() {
        session.request(1)
        session.onBusy(2) // another unit: ignored
        assertEquals(DtcUi(selected = 1, waiting = true), session.ui)
        session.onBusy(1)
        assertEquals(DtcUi(selected = 1, waiting = false, busy = true), session.ui)
        assertNull("no stale result, no 'no answer'", session.ui.result)
        assertFalse(session.ui.noAnswer)
        // a late timeout of that read changes nothing, and a new selection starts clean
        session.onTimeout(1)
        assertFalse(session.ui.noAnswer)
        assertNotNull(session.request(1))
        assertEquals(DtcUi(selected = 1, waiting = true), session.ui)
    }

    @Test
    fun anAnswerClearsTheBusyFlag() {
        session.request(0)
        session.onBusy(0)
        session.request(0)
        session.onAnswer(answer(0, 1))
        assertFalse(session.ui.busy)
        assertEquals(0, session.ui.result!!.ecu)
    }
}

/** The texts of the new states, in both languages, short enough for the car screen. */
class VehicleReadsStringsTest {
    private fun load(file: String, dir: String): Map<String, String> {
        var d: File? = File("").absoluteFile
        while (d != null) {
            val f = File(d, "app/src/main/res/$dir/$file").takeIf { it.isFile } ?: File(d, "src/main/res/$dir/$file").takeIf { it.isFile }
            if (f != null) {
                return Regex("<string name=\"([^\"]+)\"[^>]*>(.*?)</string>", RegexOption.DOT_MATCHES_ALL).findAll(f.readText())
                    .associate { it.groupValues[1] to it.groupValues[2] }
            }
            d = d.parentFile
        }
        error("$file not found")
    }

    @Test
    fun vehicleTexts() {
        val en = load("strings_vehicle.xml", "values")
        val de = load("strings_vehicle.xml", "values-de")
        val keys = listOf("vehicle_check_partial", "vehicle_dtc_waiting", "vehicle_dtc_no_answer", "vehicle_check_running")
        for (k in keys) {
            assertTrue("en $k", !en[k].isNullOrBlank()); assertTrue("de $k", !de[k].isNullOrBlank())
            assertTrue("en $k: ${en[k]}", en[k]!!.length <= 40)
            assertTrue("de $k: ${de[k]}", de[k]!!.length <= 40)
        }
        assertEquals("Waiting ...", en["vehicle_dtc_waiting"])
        assertEquals("Checking %1\$d / %2\$d", en["vehicle_check_running"])
        // no "invalid" wording came in (10i)
        for ((k, v) in en + de) if (k.startsWith("vehicle_dtc") || k.startsWith("vehicle_check")) assertFalse("$k: $v", v.contains("invalid", ignoreCase = true) || v.contains("ungültig", ignoreCase = true))
    }

    @Test
    fun evTexts() {
        val en = load("strings_ev.xml", "values")
        val de = load("strings_ev.xml", "values-de")
        val keys = listOf("ev_stage_position", "ev_stage_route", "ev_stage_soc", "ev_stage_chargers", "ev_stage_stops", "ev_stop_operator")
        for (k in keys) {
            assertTrue("en $k", !en[k].isNullOrBlank()); assertTrue("de $k", !de[k].isNullOrBlank())
            assertTrue("en $k: ${en[k]}", en[k]!!.length <= 32)
            assertTrue("de $k: ${de[k]}", de[k]!!.length <= 40)
        }
        assertEquals(en.keys, de.keys)
    }
}
