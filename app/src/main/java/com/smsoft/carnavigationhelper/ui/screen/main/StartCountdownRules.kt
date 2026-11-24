package com.smsoft.carnavigationhelper.ui.screen.main

import com.smsoft.carnavigationhelper.data.GeoPoint
import com.smsoft.carnavigationhelper.data.LocationType
import com.smsoft.carnavigationhelper.nav.NavigationState

/** When the home/work start countdown may run: only while the start dialog is showing (own navigation idle, no picking). */
object StartCountdownRules {
    fun allowed(nav: NavigationState, picking: Boolean): Boolean = nav is NavigationState.Idle && !picking

    /** What the start dialog ("Start automatic trip") shows. It has no choices: the route is chosen automatically. */
    enum class Dialog {
        /** Nothing automatic is going on: no dialog, the map is free. */
        HIDDEN,

        /** Launched, the position is not known yet: "Waiting for position". */
        WAITING,

        /** The countdown to the automatically chosen route runs. */
        COUNTDOWN,

        /** The automatic start cannot happen: the reason is shown until the driver closes it. */
        PROBLEM,
    }

    /** Why no automatic trip starts (shown in the dialog). */
    enum class StartProblem {
        /** Neither home nor work is set. */
        NOT_SET,

        /** At home, but the work place is not set. */
        TARGET_WORK_MISSING,

        /** At work, but the home place is not set. */
        TARGET_HOME_MISSING,

        /** No usable position within the waiting window. */
        NO_FIX,

        /** Positions came in, none at home or work. */
        ELSEWHERE,

        /** Neither the fused nor the GPS location source could be started. */
        LOCATION_FAILED,
    }

    /**
     * A [problem] is always shown. Otherwise the dialog shows while the automatic start is under way ([countdownActive],
     * [autoStartEnabled]): waiting for the position, then the countdown once a route is known with a running timer of
     * [totalSeconds].
     */
    fun dialog(
        countdownActive: Boolean,
        locationType: LocationType,
        totalSeconds: Int,
        problem: StartProblem? = null,
        autoStartEnabled: Boolean = true,
    ): Dialog = when {
        problem != null -> Dialog.PROBLEM
        !countdownActive || !autoStartEnabled -> Dialog.HIDDEN
        locationType != LocationType.UNKNOWN && totalSeconds > 0 -> Dialog.COUNTDOWN
        else -> Dialog.WAITING
    }

    /** Filled share of the progress bar: the time that is left, 1 at the start and 0 when the trip starts. */
    fun progress(remainingSeconds: Int, totalSeconds: Int): Float =
        if (totalSeconds <= 0) 0f else (remainingSeconds.toFloat() / totalSeconds).coerceIn(0f, 1f)

    /** A point is usable as home/work only when it is set and valid (not null, not the 0,0 placeholder). */
    fun isSet(point: GeoPoint?): Boolean =
        point != null && point.latitude in -90.0..90.0 && point.longitude in -180.0..180.0 &&
            !(point.latitude == 0.0 && point.longitude == 0.0)

    private fun near(lat: Double, lon: Double, point: GeoPoint, radius: Double) =
        lat in (point.latitude - radius)..(point.latitude + radius) &&
            lon in (point.longitude - radius)..(point.longitude + radius)

    /** A reported position is usable: finite, in range, not the 0,0 placeholder, accuracy (0 = unknown) not worse than [MAX_ACCURACY_M]. */
    fun usableFix(lat: Double, lon: Double, accuracyM: Float): Boolean =
        lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0 &&
            !(lat == 0.0 && lon == 0.0) && (accuracyM <= 0f || accuracyM <= MAX_ACCURACY_M)

    /**
     * What to do with a position while waiting for the first fix. Without internet there is no assisted GPS: a cold
     * start needs 30-90 s, so one failed one-shot request is no reason to give up. Only a position that is at home or
     * at work ends the waiting; a stale last known position elsewhere ([LocationType.UNKNOWN]) keeps it going.
     */
    fun keepWaiting(type: LocationType, elapsedMs: Long, windowMs: Long = FIX_WINDOW_MS): Boolean =
        type == LocationType.UNKNOWN && elapsedMs < windowMs

    /** At home: go to work; at work: go home; unknown when nothing matches or the places are not set. */
    fun locationType(lat: Double, lon: Double, home: GeoPoint?, work: GeoPoint?, radius: Double = LOCATION_RADIUS): LocationType = when {
        isSet(home) && near(lat, lon, home!!, radius) -> LocationType.WORK
        isSet(work) && near(lat, lon, work!!, radius) -> LocationType.HOME
        else -> LocationType.UNKNOWN
    }
}

/**
 * The start dialog's countdown as a small pure state machine. It runs only right after the app was launched (once per
 * process start) and only while the user has not touched anything: a touch, another screen, the app leaving the
 * foreground or a navigation that started or stopped cancels it for good (the dialog stays, without a timer).
 */
const val FIX_WINDOW_MS = 60_000L
const val MAX_ACCURACY_M = 1_000f

object StartCountdown {
    enum class Phase {
        /** The app has not been launched yet. */
        FRESH,

        /** Launched and untouched: the countdown may run. */
        ARMED,

        /** Cancelled for good (until the process dies). */
        CANCELLED,

        /** The countdown ran out and executed the default action. */
        FINISHED,
    }

    enum class Event { AppLaunched, UserTouched, ScreenOpened, Backgrounded, NavigationStarted, NavigationStopped, Expired }

    fun reduce(phase: Phase, event: Event): Phase = when (event) {
        // Only the first launch of the process arms it; a later resume (back from Settings, from the background) never does
        Event.AppLaunched -> if (phase == Phase.FRESH) Phase.ARMED else phase
        Event.Expired -> if (phase == Phase.ARMED) Phase.FINISHED else phase
        Event.UserTouched, Event.ScreenOpened, Event.Backgrounded, Event.NavigationStarted, Event.NavigationStopped ->
            if (phase == Phase.FRESH || phase == Phase.ARMED) Phase.CANCELLED else phase
    }

    fun mayRun(phase: Phase): Boolean = phase == Phase.ARMED

    /** The countdown value 0 means no automatic action. */
    fun enabled(delaySeconds: Int): Boolean = delaySeconds > 0
}

/** The one state of the countdown for the whole process (each Main screen entry has its own view model). */
object StartCountdownState {
    private val _phase = kotlinx.coroutines.flow.MutableStateFlow(StartCountdown.Phase.FRESH)
    val phase: kotlinx.coroutines.flow.StateFlow<StartCountdown.Phase> = _phase

    fun send(event: StartCountdown.Event) {
        _phase.value = StartCountdown.reduce(_phase.value, event)
    }
}
