package com.smsoft.carnavigationhelper.ui.screen.usb

import com.smsoft.carnavigationhelper.data.usb.Offer
import com.smsoft.carnavigationhelper.data.usb.OfferStatus
import com.smsoft.carnavigationhelper.data.usb.UsbImportError
import com.smsoft.carnavigationhelper.data.usb.UsbImportUi
import com.smsoft.carnavigationhelper.data.usb.UsbItem
import com.smsoft.carnavigationhelper.data.usb.UsbItemResult
import com.smsoft.carnavigationhelper.data.usb.UsbKind
import com.smsoft.carnavigationhelper.data.usb.UsbPhase
import com.smsoft.carnavigationhelper.data.usb.UsbProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// What a row and the progress of "Import from USB" show
class UsbUiRulesTest {
    private fun item(id: String, bytes: Long = 100) = UsbItem(UsbKind.MAP, id, "2026-11-19", "$id.pmtiles", bytes, "a".repeat(64))

    private fun offer(id: String, status: OfferStatus, bytes: Long = 100) = Offer(item(id, bytes), status, null)

    private fun progress(item: UsbItem, done: Long, total: Long) = UsbProgress(0, 2, item, done, done, total)

    @Test
    fun everyStatusOfThePackHasItsOwnChip() {
        val chips = OfferStatus.entries.map { UsbUiRules.chip(offer("a", it), null, UsbImportUi()) }
        assertEquals(
            listOf(UsbChip.NEW, UsbChip.NEWER, UsbChip.DIFFERENT, UsbChip.OLDER, UsbChip.SAME, UsbChip.MISSING, UsbChip.BAD_SIZE),
            chips,
        )
    }

    @Test
    fun aResultWinsOverTheStatus() {
        val o = offer("a", OfferStatus.SAME)
        assertEquals(UsbChip.INSTALLED, UsbUiRules.chip(o, UsbItemResult.Installed, UsbImportUi(UsbPhase.FINISHED)))
        assertEquals(UsbChip.FAILED, UsbUiRules.chip(o, UsbItemResult.Failed(UsbImportError.HashMismatch), UsbImportUi(UsbPhase.RUNNING, keys = setOf("map:a"))))
    }

    @Test
    fun theRunningImportMarksTheFileThatIsCopiedAndTheOnesThatWait() {
        val a = offer("a", OfferStatus.NEW)
        val b = offer("b", OfferStatus.NEWER)
        val other = offer("c", OfferStatus.OLDER)
        val running = UsbImportUi(UsbPhase.RUNNING, progress = progress(a.item, 10, 200), keys = setOf("map:a", "map:b"))
        assertEquals(UsbChip.COPYING, UsbUiRules.chip(a, null, running))
        assertEquals(UsbChip.WAITING, UsbUiRules.chip(b, null, running))
        // Not part of the import: its status stays
        assertEquals(UsbChip.OLDER, UsbUiRules.chip(other, null, running))
        // Behind a region download nothing is copied yet
        val queued = UsbImportUi(UsbPhase.QUEUED, keys = setOf("map:a"))
        assertEquals(UsbChip.WAITING, UsbUiRules.chip(a, null, queued))
        // The import is over: the status again
        assertEquals(UsbChip.NEW, UsbUiRules.chip(a, null, UsbImportUi(UsbPhase.CANCELLED, keys = setOf("map:a"))))
    }

    @Test
    fun tonesAndFill() {
        assertEquals(UsbTone.ACCENT, UsbUiRules.tone(UsbChip.NEW))
        assertEquals(UsbTone.NOTICE, UsbUiRules.tone(UsbChip.OLDER))
        assertEquals(UsbTone.NEUTRAL, UsbUiRules.tone(UsbChip.SAME))
        assertEquals(UsbTone.ERROR, UsbUiRules.tone(UsbChip.BAD_SIZE))
        assertEquals(UsbTone.ERROR, UsbUiRules.tone(UsbChip.FAILED))
        assertEquals(listOf(UsbChip.INSTALLED, UsbChip.FAILED), UsbChip.entries.filter { UsbUiRules.filled(it) })
    }

    @Test
    fun countsOfAPack() {
        val offers = listOf(
            offer("a", OfferStatus.NEW), offer("b", OfferStatus.NEWER), offer("c", OfferStatus.DIFFERENT),
            offer("d", OfferStatus.OLDER), offer("e", OfferStatus.SAME), offer("f", OfferStatus.SAME),
            offer("g", OfferStatus.SOURCE_MISSING), offer("h", OfferStatus.SOURCE_BAD_SIZE),
        )
        assertEquals(UsbCounts(updates = 3, older = 1, same = 2, unusable = 2), UsbUiRules.counts(offers))
    }

    @Test
    fun selectedBytesCountOnlyWhatCanBeImported() {
        val offers = listOf(offer("a", OfferStatus.NEW, 1000), offer("b", OfferStatus.OLDER, 200), offer("c", OfferStatus.SAME, 50_000))
        assertEquals(1200L, UsbUiRules.selectedBytes(offers, setOf("map:a", "map:b", "map:c", "map:zzz")))
        assertEquals(0L, UsbUiRules.selectedBytes(offers, emptySet()))
    }

    @Test
    fun sizeUnits() {
        assertEquals(UsbSizeUnit.KB, UsbUiRules.sizeUnit(8192))
        assertEquals(UsbSizeUnit.KB, UsbUiRules.sizeUnit(UsbUiRules.MB - 1))
        assertEquals(UsbSizeUnit.MB, UsbUiRules.sizeUnit(UsbUiRules.MB))
        assertEquals(UsbSizeUnit.MB, UsbUiRules.sizeUnit(UsbUiRules.GB - 1))
        assertEquals(UsbSizeUnit.GB, UsbUiRules.sizeUnit(2_450_000_000L))
    }

    @Test
    fun percentIsRoundedDownAndStaysInRange() {
        val i = item("a")
        assertEquals(0, UsbUiRules.percent(null))
        assertEquals(0, UsbUiRules.percent(progress(i, 5, 0)))
        assertEquals(99, UsbUiRules.percent(progress(i, 999, 1000)))
        assertEquals(100, UsbUiRules.percent(progress(i, 1000, 1000)))
        assertEquals(100, UsbUiRules.percent(progress(i, 2000, 1000)))
        assertEquals(0.5f, UsbUiRules.fraction(progress(i, 500, 1000)), 0.0001f)
        assertEquals(0f, UsbUiRules.fraction(null), 0f)
        assertTrue(UsbUiRules.fraction(progress(i, 2000, 1000)) <= 1f)
        assertFalse(UsbUiRules.fraction(progress(i, -5, 1000)) < 0f)
    }

    @Test
    fun rowsAndButtonsAreLargeTouchTargets() {
        assertTrue(UsbUiRules.ROW_MIN_DP >= 56)
        assertTrue(UsbUiRules.BUTTON_DP >= 56)
    }
}
