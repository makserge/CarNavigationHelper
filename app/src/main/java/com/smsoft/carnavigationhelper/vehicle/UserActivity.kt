package com.smsoft.carnavigationhelper.vehicle

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * When the user last put a finger on the app (Activity.dispatchTouchEvent ACTION_DOWN only: keys, onUserInteraction, onStart and focus events never count). The polling guard drops every polling wish when nobody has
 * touched the app for minutes and no trip is running, so a forgotten open screen can not keep the adapter reading a locked car.
 */
object UserActivity {
    /** Monotonic milliseconds (not the wall clock: it can be set). */
    fun nowMs(): Long = System.nanoTime() / 1_000_000L

    private val mutable = MutableStateFlow(nowMs())

    /** The time of the last touch; every touch emits. */
    val lastMs: StateFlow<Long> = mutable.asStateFlow()

    fun touch(now: Long = nowMs()) {
        mutable.value = now
    }
}
