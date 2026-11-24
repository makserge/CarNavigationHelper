package com.smsoft.carnavigationhelper.ui.map

import androidx.lifecycle.Lifecycle

/**
 * Turns lifecycle events into the MapView calls that are still due, each at most once and in a legal order. The
 * lifecycle replays ON_CREATE..ON_RESUME to a new observer by itself, and after ON_DESTROY (every rotation) the
 * composable is disposed: without this the MapView got onStart twice and onPause/onStop/onDestroy after destroy.
 */
class MapViewLifecycle {
    enum class Step { CREATE, START, RESUME, PAUSE, STOP, DESTROY }

    private var created = false
    private var started = false
    private var resumed = false
    private var destroyed = false

    fun onEvent(event: Lifecycle.Event): List<Step> = when (event) {
        Lifecycle.Event.ON_CREATE -> if (!created && !destroyed) { created = true; listOf(Step.CREATE) } else emptyList()
        Lifecycle.Event.ON_START -> if (created && !started && !destroyed) { started = true; listOf(Step.START) } else emptyList()
        Lifecycle.Event.ON_RESUME -> if (started && !resumed && !destroyed) { resumed = true; listOf(Step.RESUME) } else emptyList()
        Lifecycle.Event.ON_PAUSE -> if (resumed) { resumed = false; listOf(Step.PAUSE) } else emptyList()
        Lifecycle.Event.ON_STOP -> if (started) { started = false; listOf(Step.STOP) } else emptyList()
        Lifecycle.Event.ON_DESTROY -> if (created && !destroyed) { destroyed = true; listOf(Step.DESTROY) } else emptyList()
        else -> emptyList()
    }

    /** The composable leaves: whatever has not happened yet (pause, stop, destroy), nothing after a destroy. */
    fun dispose(): List<Step> =
        onEvent(Lifecycle.Event.ON_PAUSE) + onEvent(Lifecycle.Event.ON_STOP) + onEvent(Lifecycle.Event.ON_DESTROY)
}
