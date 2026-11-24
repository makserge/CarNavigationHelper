package com.smsoft.carnavigationhelper.ui.screen.usb

import com.smsoft.carnavigationhelper.data.usb.Offer
import com.smsoft.carnavigationhelper.data.usb.OfferStatus
import com.smsoft.carnavigationhelper.data.usb.UsbImportUi
import com.smsoft.carnavigationhelper.data.usb.UsbItemResult
import com.smsoft.carnavigationhelper.data.usb.UsbPhase
import com.smsoft.carnavigationhelper.data.usb.UsbProgress

// What the screen "Import from USB" shows for a row and for the progress. No Android and no Compose here (unit-tested).

/** The label at the right end of a row: the state of the file, always a text and an icon, never the colour alone. */
enum class UsbChip {
    NEW, NEWER, DIFFERENT, OLDER, SAME, MISSING, BAD_SIZE,

    /** Part of the running import: waiting for its turn / being copied right now. */
    WAITING, COPYING,

    /** The result of the last import. */
    INSTALLED, FAILED,
}

/** The colour role of a chip. */
enum class UsbTone { ACCENT, NOTICE, NEUTRAL, ERROR }

enum class UsbSizeUnit { KB, MB, GB }

/** What a pack offers, counted for the line under its title. */
data class UsbCounts(val updates: Int, val older: Int, val same: Int, val unusable: Int)

object UsbUiRules {
    /** Smallest height of a row of the list and of a button (touch use on the car screen). */
    const val ROW_MIN_DP = 64
    const val BUTTON_DP = 64
    const val MB = 1024L * 1024L
    const val GB = 1024L * MB

    /** A result of the last import wins, then the running import, then what the pack offers. */
    fun chip(offer: Offer, result: UsbItemResult?, import: UsbImportUi): UsbChip {
        when (result) {
            UsbItemResult.Installed -> return UsbChip.INSTALLED
            is UsbItemResult.Failed -> return UsbChip.FAILED
            null -> Unit
        }
        if (import.active && offer.item.key in import.keys) {
            val current = import.progress?.item?.key
            return if (import.phase == UsbPhase.RUNNING && current == offer.item.key) UsbChip.COPYING else UsbChip.WAITING
        }
        return when (offer.status) {
            OfferStatus.NEW -> UsbChip.NEW
            OfferStatus.NEWER -> UsbChip.NEWER
            OfferStatus.DIFFERENT -> UsbChip.DIFFERENT
            OfferStatus.OLDER -> UsbChip.OLDER
            OfferStatus.SAME -> UsbChip.SAME
            OfferStatus.SOURCE_MISSING -> UsbChip.MISSING
            OfferStatus.SOURCE_BAD_SIZE -> UsbChip.BAD_SIZE
        }
    }

    fun tone(chip: UsbChip): UsbTone = when (chip) {
        UsbChip.NEW, UsbChip.NEWER, UsbChip.COPYING, UsbChip.INSTALLED -> UsbTone.ACCENT
        UsbChip.DIFFERENT, UsbChip.OLDER -> UsbTone.NOTICE
        UsbChip.SAME, UsbChip.WAITING -> UsbTone.NEUTRAL
        UsbChip.MISSING, UsbChip.BAD_SIZE, UsbChip.FAILED -> UsbTone.ERROR
    }

    /** A result is drawn as a filled chip, a state of the pack as an outlined one. */
    fun filled(chip: UsbChip): Boolean = chip == UsbChip.INSTALLED || chip == UsbChip.FAILED

    fun counts(offers: List<Offer>): UsbCounts = UsbCounts(
        updates = offers.count { it.selectedByDefault },
        older = offers.count { it.status == OfferStatus.OLDER },
        same = offers.count { it.status == OfferStatus.SAME },
        unusable = offers.count { it.status == OfferStatus.SOURCE_MISSING || it.status == OfferStatus.SOURCE_BAD_SIZE },
    )

    /** Bytes of the selected files (the line next to the button "Import"). */
    fun selectedBytes(offers: List<Offer>, keys: Set<String>): Long = offers.filter { it.selectable && it.item.key in keys }.sumOf { it.item.bytes }

    /** The unit a size reads best in: a charger database of some hundred kB is not "0 MB". */
    fun sizeUnit(bytes: Long): UsbSizeUnit = when {
        bytes >= GB -> UsbSizeUnit.GB
        bytes >= MB -> UsbSizeUnit.MB
        else -> UsbSizeUnit.KB
    }

    /** Share of the whole import that is copied, 0..1. */
    fun fraction(progress: UsbProgress?): Float {
        if (progress == null || progress.totalBytes <= 0) return 0f
        return (progress.totalBytesDone.toDouble() / progress.totalBytes).coerceIn(0.0, 1.0).toFloat()
    }

    /** Whole percent, rounded down: 100 only when every byte is copied. */
    fun percent(progress: UsbProgress?): Int {
        if (progress == null || progress.totalBytes <= 0) return 0
        return (progress.totalBytesDone * 100 / progress.totalBytes).toInt().coerceIn(0, 100)
    }
}
