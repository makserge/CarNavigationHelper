package com.smsoft.carnavigationhelper.vehicle

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Whether the app is in front: counts the started activities (no lifecycle-process library). */
object AppForeground {
    private var started = 0
    private val mutable = MutableStateFlow(false)
    val state: StateFlow<Boolean> = mutable.asStateFlow()

    @Synchronized fun onActivityStarted() {
        started++
        mutable.value = true
    }

    @Synchronized fun onActivityStopped() {
        started = (started - 1).coerceAtLeast(0)
        mutable.value = started > 0
    }
}

/**
 * The one focus of the app: the activity is RESUMED and top-resumed (not paused, not in split view behind another app, not on
 * a removed display). Only a focus event resumes CAN activity; navigation or an EV trip do not count. [reset] is for a new
 * activity instance. Top-resumed defaults to true where the platform has no such callback (before API 29).
 */
object AppFocus {
    private var resumed = false
    private var topResumed = true
    private val mutable = MutableStateFlow(false)
    val state: StateFlow<Boolean> = mutable.asStateFlow()

    @Synchronized fun onResumed(value: Boolean) { resumed = value; publish() }

    @Synchronized fun onTopResumed(value: Boolean) { topResumed = value; publish() }

    /** A new activity instance: not resumed, and (with the callback available) not top-resumed until told. */
    @Synchronized fun reset(topResumedCallbackAvailable: Boolean) {
        resumed = false
        topResumed = !topResumedCallbackAvailable
        publish()
    }

    private fun publish() { mutable.value = resumed && topResumed }
}

/**
 * Keeps the vehicle link up while the app has focus and a REAL adapter is selected, so the EV plan has live SOC. Unfocused the
 * link is released (its OFF is written first), navigation or an EV trip do not keep it. The mock is not held: it stays cheap
 * and runs only while the Vehicle screen is shown.
 */
class VehicleLinkKeeper(
    private val link: LinkHolds,
    private val choice: Flow<AdapterChoice?>,
    private val focus: Flow<Boolean>,
    private val scope: CoroutineScope,
) {
    private var started = false

    /** Idempotent. */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            combine(choice, focus) { c, f -> wanted(c, f) }
                .distinctUntilChanged()
                .collect { link.hold(OWNER, it) }
        }
    }

    companion object {
        const val OWNER = "app"

        fun wanted(choice: AdapterChoice?, focused: Boolean): Boolean =
            (choice == AdapterChoice.REAL || choice == AdapterChoice.UART) && focused
    }
}
