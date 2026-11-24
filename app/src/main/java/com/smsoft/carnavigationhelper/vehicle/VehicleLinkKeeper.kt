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
 * Keeps the vehicle link up while the app is in use (in front, or navigating / driving an EV trip, which the
 * foreground service keeps alive) and a REAL adapter is selected, so the EV plan and the trips have live SOC outside the
 * Vehicle screen. The mock is not held: it stays cheap and runs only while the Vehicle screen is shown.
 */
class VehicleLinkKeeper(
    private val link: LinkHolds,
    private val choice: Flow<AdapterChoice?>,
    private val foreground: Flow<Boolean>,
    private val navigating: Flow<Boolean>,
    private val scope: CoroutineScope,
) {
    private var started = false

    /** Idempotent. */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            combine(choice, foreground, navigating) { c, fg, nav -> wanted(c, fg, nav) }
                .distinctUntilChanged()
                .collect { link.hold(OWNER, it) }
        }
    }

    companion object {
        const val OWNER = "app"

        fun wanted(choice: AdapterChoice?, appInFront: Boolean, navigating: Boolean): Boolean =
            choice == AdapterChoice.REAL && (appInFront || navigating)
    }
}
