package com.smsoft.carnavigationhelper.data.usb

import com.smsoft.carnavigationhelper.data.maps.QueueEntry
import com.smsoft.carnavigationhelper.data.maps.RegionQueue

// The state of the import as the screen shows it, and how the live state is checked against the install lane. No Android.

enum class UsbPhase { IDLE, QUEUED, RUNNING, FINISHED, CANCELLED, FAILED }

// A problem of the whole import (not of one item)
enum class UsbRunProblem {
    // The pack folder or its manifest is gone (stick pulled before the import started)
    NO_PACK,
    BAD_MANIFEST,
    BUSY,
}

data class UsbImportUi(
    val phase: UsbPhase = UsbPhase.IDLE,
    val progress: UsbProgress? = null,
    // Result per item key, as they come in
    val results: Map<String, UsbItemResult> = emptyMap(),
    val problem: UsbRunProblem? = null,
    // 1-based place behind a running region download (0 = not waiting for another install)
    val queuePosition: Int = 0,
    // The items this import is for (key)
    val keys: Set<String> = emptySet(),
) {
    val active: Boolean get() = phase == UsbPhase.QUEUED || phase == UsbPhase.RUNNING
}

object UsbImport {
    // The id of the import in the install queue (RegionQueue): it takes the single install slot like a region does.
    // Fits the region id pattern, so the queue stores it; no region of the catalogue may use it
    const val QUEUE_ID = "usb-import"

    fun entry() = QueueEntry(QUEUE_ID, mobile = false, owner = false)

    fun inQueue(queue: List<QueueEntry>) = queue.any { it.id == QUEUE_ID }

    // Waits behind another install: its 1-based place among the waiting ones, 0 when it runs or is not queued
    fun queuePosition(queue: List<QueueEntry>, running: Set<String>): Int = RegionQueue.positions(queue, running)[QUEUE_ID] ?: 0
}

object UsbImportRules {
    // held: what the worker wrote. workRunning / workQueued: what WorkManager says about the work of the import.
    // After a restart of the process the holder is empty while the work still runs or waits; a state of a job that is
    // gone must not stay
    fun merge(held: UsbImportUi, workRunning: Boolean, workQueued: Boolean, inQueue: Boolean, queuePosition: Int): UsbImportUi = when {
        workRunning -> if (held.phase == UsbPhase.RUNNING) held else held.copy(phase = UsbPhase.RUNNING, queuePosition = 0)
        workQueued || inQueue -> held.copy(phase = UsbPhase.QUEUED, queuePosition = queuePosition)
        held.phase == UsbPhase.RUNNING || held.phase == UsbPhase.QUEUED -> UsbImportUi()
        else -> held
    }

    // The summary of a finished import
    fun installedCount(results: Map<String, UsbItemResult>): Int = results.values.count { it is UsbItemResult.Installed }

    fun failedCount(results: Map<String, UsbItemResult>): Int = results.values.count { it is UsbItemResult.Failed }
}
