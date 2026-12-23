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

    /** The "automatic start is not possible" dialog closes by itself after this time (the driver is driving, not reading). */
    const val PROBLEM_TIMEOUT_MS = 60_000L

    /**
     * "Go home" is offered next to the reason when the home place is set and the automatic start failed because the car is
     * somewhere else or its position is not known: the driver can still choose the one obvious trip. Not when the car is at
     * home (the work place is missing) and not when home itself is missing.
     */
    fun goHomeOffered(problem: StartProblem?, homeSet: Boolean): Boolean =
        homeSet && (problem == StartProblem.ELSEWHERE || problem == StartProblem.NO_FIX || problem == StartProblem.LOCATION_FAILED)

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

        /**
         * The app left the foreground within [LAUNCH_GRACE_MS] of the launch. That is what a display change does when
         * Android Auto connects after the app started, so a resume or a car connection inside the grace re-arms.
         */
        SUSPENDED,

        /** Cancelled for good (until the process dies). */
        CANCELLED,

        /** The countdown ran out and executed the default action. */
        FINISHED,
    }

    enum class Event { AppLaunched, UserTouched, ScreenOpened, Backgrounded, NavigationStarted, NavigationStopped, Expired, Resumed, CarConnected }

    fun reduce(phase: Phase, event: Event): Phase = when (event) {
        // Only the first launch of the process arms it; a later resume (back from Settings, from the background) never does
        Event.AppLaunched -> if (phase == Phase.FRESH) Phase.ARMED else phase
        Event.Expired -> if (phase == Phase.ARMED) Phase.FINISHED else phase
        Event.UserTouched, Event.ScreenOpened, Event.Backgrounded, Event.NavigationStarted, Event.NavigationStopped ->
            if (phase == Phase.FRESH || phase == Phase.ARMED || phase == Phase.SUSPENDED) Phase.CANCELLED else phase
        // Without the launch grace (see reduceInGrace) they change nothing
        Event.Resumed, Event.CarConnected -> phase
    }

    /** The first [LAUNCH_GRACE_MS] after the launch: the app may leave and come back (car display change) without losing the countdown. */
    const val LAUNCH_GRACE_MS = 120_000L

    /**
     * [reduce] with the launch grace: inside it a Backgrounded only suspends an armed countdown, and Resumed or
     * CarConnected arm a suspended one again. A touch, another screen or a navigation still cancel for good, and
     * a suspended countdown that is resumed after the grace is cancelled.
     */
    fun reduceInGrace(phase: Phase, event: Event, withinGrace: Boolean): Phase = when {
        event == Event.Backgrounded && phase == Phase.ARMED && withinGrace -> Phase.SUSPENDED
        event == Event.Backgrounded && phase == Phase.SUSPENDED && withinGrace -> Phase.SUSPENDED
        (event == Event.Resumed || event == Event.CarConnected) && phase == Phase.SUSPENDED ->
            if (withinGrace) Phase.ARMED else Phase.CANCELLED
        else -> reduce(phase, event)
    }

    /** Pauses before the retries of a failed position wait (no fix, location failed): at most three, in total under a minute and a half. */
    val RETRY_DELAYS_MS = longArrayOf(5_000L, 15_000L, 45_000L)

    /** The pause before retry number [attempt] (0 based), null when the retries are used up. */
    fun retryDelayMs(attempt: Int): Long? = RETRY_DELAYS_MS.getOrNull(attempt)

    fun mayRun(phase: Phase): Boolean = phase == Phase.ARMED

    /** The countdown value 0 means no automatic action. */
    fun enabled(delaySeconds: Int): Boolean = delaySeconds > 0
}

/** The one state of the countdown for the whole process (each Main screen entry has its own view model). */
object StartCountdownState {
    private val _phase = kotlinx.coroutines.flow.MutableStateFlow(StartCountdown.Phase.FRESH)
    val phase: kotlinx.coroutines.flow.StateFlow<StartCountdown.Phase> = _phase
    private var launchedAtMs = 0L

    // Monotonic clock: the box may set its wall clock (GPS/network time) within the first minutes after boot
    fun send(event: StartCountdown.Event, nowMs: Long = System.nanoTime() / 1_000_000L) {
        val before = _phase.value
        val grace = before != StartCountdown.Phase.FRESH && nowMs - launchedAtMs <= StartCountdown.LAUNCH_GRACE_MS
        val after = StartCountdown.reduceInGrace(before, event, grace)
        if (before == StartCountdown.Phase.FRESH && after == StartCountdown.Phase.ARMED) launchedAtMs = nowMs
        _phase.value = after
    }
}
