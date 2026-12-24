package com.smsoft.carnavigationhelper.ui.screen.main

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.CountDownTimer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.Priority
import com.smsoft.carnavigationhelper.data.GeoPoint
import com.smsoft.carnavigationhelper.data.LocationType
import com.smsoft.carnavigationhelper.nav.NavigationState
import com.smsoft.carnavigationhelper.nav.NavigationController
import com.smsoft.carnavigationhelper.nav.RoutePoint
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.DEFAULT_COUNTDOWN_TIMER_DELAY
import com.smsoft.carnavigationhelper.service.ButtonService
import com.smsoft.carnavigationhelper.service.CollapseRules
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class MainViewModel @Inject constructor(
    private val userPreferencesRepository: UserPreferencesRepository,
    private val coroutineScope: CoroutineScope,
    private val navigationController: NavigationController,
    private val vehicleLink: com.smsoft.carnavigationhelper.vehicle.VehicleLink,
) : ViewModel() {

    private val homePosition: Flow<GeoPoint?>
        get() = userPreferencesRepository.homePositionFlow

    private val workPosition: Flow<GeoPoint?>
        get() = userPreferencesRepository.workPositionFlow

    private val locationTypePrivate = MutableStateFlow(LocationType.UNKNOWN)
    val locationType = locationTypePrivate.asStateFlow()

    // Why no automatic trip starts (the start dialog shows it until it is closed), and a warning while waiting
    private val problemPrivate = MutableStateFlow<StartCountdownRules.StartProblem?>(null)
    val startProblem = problemPrivate.asStateFlow()
    private val gpsOffPrivate = MutableStateFlow(false)
    val gpsOff = gpsOffPrivate.asStateFlow()
    private var fixSeen = false

    /** The home place is set: "Go home" can be offered in the problem dialog. */
    val homeSet = homePosition
        .map { StartCountdownRules.isSet(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private var problemTimeout: kotlinx.coroutines.Job? = null

    private val countdownTimerDelay: Flow<Int>
        get() = userPreferencesRepository.countdownTimerDelayFlow

    private val countdownTimerPrivate = MutableStateFlow(DEFAULT_COUNTDOWN_TIMER_DELAY)
    val countdownTimer = countdownTimerPrivate.asStateFlow()

    // Length of the running countdown in seconds (the full progress bar), 0 while no timer runs
    private val countdownTotalPrivate = MutableStateFlow(0)
    val countdownTotal = countdownTotalPrivate.asStateFlow()

    private var countDownTimer: CountDownTimer? = null

    // Set while this screen waits for its location. A late location result must not start
    // the countdown after the user has left the screen or chosen another action.
    private var isCountdownArmed = false

    /** The own navigation: while it is not idle (or a destination is being chosen) the start dialog stays away. */
    val navigationState = navigationController.state
    val navigationPicking = navigationController.picking

    private fun countdownAllowed() = StartCountdownRules.allowed(navigationController.state.value, navigationController.picking.value)

    /** A countdown time of 0 means no automatic start: then the dialog stays away. */
    val autoStartEnabled = countdownTimerDelay
        .map { StartCountdown.enabled(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    // The start dialog shows the countdown only while it may still run
    val countdownActive = StartCountdownState.phase
        .map { StartCountdown.mayRun(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** The app was launched (called on every resume; only the first one of the process arms the countdown). */
    fun appLaunched() = StartCountdownState.send(StartCountdown.Event.AppLaunched)

    /** The app left the foreground or this screen went away. */
    fun backgrounded() = StartCountdownState.send(StartCountdown.Event.Backgrounded)

    /** The screen is back (call before [startNavigationForLocation]): inside the launch grace this re-arms a countdown the display change suspended. */
    fun resumed() = StartCountdownState.send(StartCountdown.Event.Resumed)

    // Retries of a failed position wait (no fix, location failed), see StartCountdown.retryDelayMs
    private var retryCount = 0
    private var retryClient: FusedLocationProviderClient? = null
    private var retryContext: Context? = null
    private val retryRunnable = Runnable {
        val client = retryClient ?: return@Runnable
        startNavigationForLocation(client, retryContext, isRetry = true)
    }

    // Declared before init: its collectors run at once on the main thread and reach stopFixUpdates()
    private var fixCallback: LocationCallback? = null
    private var fixClient: FusedLocationProviderClient? = null
    private var gpsListener: LocationListener? = null
    private var locationManager: LocationManager? = null
    private val fixHandler = Handler(Looper.getMainLooper())
    private val fixTimeout = Runnable { windowOver() }
    private var fixStartedAt = 0L

    init {
        // The countdown ends as soon as the navigation leaves Idle or a destination is being picked
        // Any other state than armed ends a running timer
        viewModelScope.launch {
            StartCountdownState.phase.collect { if (!StartCountdown.mayRun(it)) cancelCountDownTimer() }
        }
        // Navigation started or stopped: no countdown from then on
        viewModelScope.launch {
            var before: NavigationState? = null
            navigationController.state.collect { s ->
                val was = before
                before = s
                if (was != null) {
                    val wasIdle = was is NavigationState.Idle
                    val isIdle = s is NavigationState.Idle
                    if (wasIdle && !isIdle) StartCountdownState.send(StartCountdown.Event.NavigationStarted)
                    if (!wasIdle && isIdle) StartCountdownState.send(StartCountdown.Event.NavigationStopped)
                }
            }
        }
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(navigationController.state, navigationController.picking) { s, p -> StartCountdownRules.allowed(s, p) }
                .collect { allowed -> if (!allowed) cancelCountDownTimer() }
        }
    }

    /** "Cancel" of the start dialog: no automatic trip. */
    fun cancelAutomaticStart() {
        problemTimeout?.cancel()
        problemTimeout = null
        StartCountdownState.send(StartCountdown.Event.UserTouched)
        problemPrivate.value = null
        cancelCountDownTimer()
    }

    /** "Go home" of the problem dialog: no automatic trip, a route to the home place instead. */
    fun goHome() {
        cancelAutomaticStart()
        startRouteToHome()
    }

    private fun failStart(problem: StartCountdownRules.StartProblem) {
        problemPrivate.value = problem
        // The dialog closes by itself after a minute, like a touch on "Close"
        problemTimeout?.cancel()
        problemTimeout = viewModelScope.launch {
            kotlinx.coroutines.delay(StartCountdownRules.PROBLEM_TIMEOUT_MS)
            if (problemPrivate.value == problem) cancelAutomaticStart()
        }
        isCountdownArmed = false
        stopFixUpdates()
        // A cold GPS or a box not yet in view of the sky is no reason to give up for good
        val retryable = problem == StartCountdownRules.StartProblem.NO_FIX || problem == StartCountdownRules.StartProblem.LOCATION_FAILED
        val delay = if (retryable) StartCountdown.retryDelayMs(retryCount) else null
        if (delay != null && retryClient != null && StartCountdown.mayRun(StartCountdownState.phase.value)) {
            retryCount++
            fixHandler.postDelayed(retryRunnable, delay)
        }
    }

    /** The waiting window is over: when no countdown runs by now, say why. */
    private fun windowOver() {
        stopFixUpdates()
        if (!isCountdownArmed || locationTypePrivate.value != LocationType.UNKNOWN) return
        failStart(if (fixSeen) StartCountdownRules.StartProblem.ELSEWHERE else StartCountdownRules.StartProblem.NO_FIX)
    }

    private fun startRouteTo(location: GeoPoint) {
        cancelCountDownTimer()
        // Only the countdown comes here
        navigationController.start(RoutePoint(location.latitude, location.longitude), byOwner = false)
    }

    fun closeApp(activity: Activity?) {
        cancelCountDownTimer()
        // Closing the app stops any polling of the car at once (every screen / trip wish is dropped, OFF goes to the adapter)
        vehicleLink.carClosed()
        activity?.let {
            val app = it.applicationContext
            it.finish()
            // The button of a closed app stays only while a route runs
            if (CollapseRules.navigationActive(navigationController.state.value)) {
                ButtonService.showButtonUntilNavigationEnds(app)
            } else {
                ButtonService.stop(app)
            }
        }
    }

    fun checkLocationPermission(context: Context): Boolean {
        return context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Waits up to [FIX_WINDOW_MS] for the first position at home or work. Works with GPS only: a fused request
     * (fine without Play services' network location) and the plain GPS provider run in parallel, the last known
     * position gives a quick answer. A position elsewhere or a missing fix does not end the waiting.
     */
    @SuppressLint("MissingPermission")
    fun startNavigationForLocation(
        fusedLocationClient: FusedLocationProviderClient,
        context: Context? = null,
        isRetry: Boolean = false,
    ) {
        if (!isRetry) retryCount = 0
        fixHandler.removeCallbacks(retryRunnable)
        retryClient = fusedLocationClient
        retryContext = context?.applicationContext
        // A running (or just ended) own navigation: the dialog with the countdown is hidden, so no hidden countdown
        if (!countdownAllowed() || !StartCountdown.mayRun(StartCountdownState.phase.value)) return
        isCountdownArmed = true
        problemPrivate.value = null
        gpsOffPrivate.value = false
        fixSeen = false
        stopFixUpdates()
        fixStartedAt = android.os.SystemClock.elapsedRealtime()
        // Location switched off for the whole device: say so here, the system would pop up its own dialog instead
        (context?.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.let { lm ->
            if (!androidx.core.location.LocationManagerCompat.isLocationEnabled(lm)) {
                failStart(StartCountdownRules.StartProblem.LOCATION_FAILED)
                return
            }
        }
        // Nothing to go to: say so at once instead of waiting for a position
        coroutineScope.launch {
            if (!StartCountdownRules.isSet(homePosition.first()) && !StartCountdownRules.isSet(workPosition.first())) {
                failStart(StartCountdownRules.StartProblem.NOT_SET)
            }
        }

        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                result.locations.forEach { handleFix(it) }
            }
        }
        fixCallback = callback
        fixClient = fusedLocationClient
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1_000L)
            .setDurationMillis(FIX_WINDOW_MS)
            .build()
        var fusedOk = true
        var gpsOk = false
        try {
            fusedLocationClient.requestLocationUpdates(request, callback, Looper.getMainLooper())
        } catch (e: Exception) {
            // No fused provider: the GPS provider below still works
            fusedOk = false
        }

        // The plain GPS provider does not need Google Play services nor any network
        val manager = context?.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (manager != null) {
            locationManager = manager
            val listener = LocationListener { handleFix(it) }
            gpsListener = listener
            try {
                if (manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, listener, Looper.getMainLooper())
                    gpsOk = true
                    manager.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { handleFix(it) }
                } else {
                    gpsOffPrivate.value = true
                }
            } catch (e: Exception) {
                // Permission lost or no GPS provider: the fused request remains
            }
        }
        if (!fusedOk && !gpsOk) {
            failStart(StartCountdownRules.StartProblem.LOCATION_FAILED)
            return
        }
        // The car has not moved since it was parked: the last known position answers at once
        fusedLocationClient.lastLocation.addOnSuccessListener { last -> last?.let { handleFix(it) } }
        fixHandler.postDelayed(fixTimeout, FIX_WINDOW_MS)
    }

    private fun handleFix(location: Location) {
        if (!isCountdownArmed) return
        if (!StartCountdownRules.usableFix(location.latitude, location.longitude, location.accuracy)) return
        fixSeen = true
        onLocationDetermined(location)
    }

    private fun stopFixUpdates() {
        fixHandler.removeCallbacks(fixTimeout)
        fixCallback?.let { cb -> try { fixClient?.removeLocationUpdates(cb) } catch (_: Exception) {} }
        gpsListener?.let { l -> try { locationManager?.removeUpdates(l) } catch (_: Exception) {} }
        fixCallback = null
        gpsListener = null
    }

    private fun onLocationDetermined(location: Location) {
        coroutineScope.launch {
            if (!countdownAllowed()) return@launch
            val home = homePosition.first()
            val work = workPosition.first()
            val type = StartCountdownRules.locationType(location.latitude, location.longitude, home, work)
            // At home with no work place (or the other way round) there is nowhere to go
            if (type == LocationType.WORK && !StartCountdownRules.isSet(work)) {
                return@launch failStart(StartCountdownRules.StartProblem.TARGET_WORK_MISSING)
            }
            if (type == LocationType.HOME && !StartCountdownRules.isSet(home)) {
                return@launch failStart(StartCountdownRules.StartProblem.TARGET_HOME_MISSING)
            }
            locationTypePrivate.update { type }
            val elapsed = android.os.SystemClock.elapsedRealtime() - fixStartedAt
            if (!StartCountdownRules.keepWaiting(type, elapsed)) stopFixUpdates()
            if (type != LocationType.UNKNOWN) {
                restartCountDownTimer()
            } else if (elapsed >= FIX_WINDOW_MS) {
                windowOver()
            }
        }
    }

    fun launchPlayer(onPlay: () -> Unit) {
        // Navigate after the resume callback has finished, not while it runs
        coroutineScope.launch(Dispatchers.Main) {
            onPlay()
        }
    }

    private fun restartCountDownTimer() {
        coroutineScope.launch {
            val timerDelay = countdownTimerDelay.first()
            if (!isCountdownArmed) return@launch
            if (!countdownAllowed()) return@launch
            // 0 means no automatic action; not armed (touched, backgrounded) means no countdown either
            if (!StartCountdown.enabled(timerDelay) || !StartCountdown.mayRun(StartCountdownState.phase.value)) return@launch

            countdownTimerPrivate.update { timerDelay }
            countdownTotalPrivate.update { timerDelay }
            countDownTimer?.cancel()

            countDownTimer = object : CountDownTimer(timerDelay * 1000L, 1000) {
                override fun onTick(millisUntilFinished: Long) {
                    countdownTimerPrivate.update { (millisUntilFinished / 1000).toInt() }
                }

                override fun onFinish() {
                    // Never start or replace a navigation that is running, or while the dialog is not shown
                    if (!countdownAllowed()) return
                    if (!StartCountdown.mayRun(StartCountdownState.phase.value)) return
                    StartCountdownState.send(StartCountdown.Event.Expired)
                    when (locationType.value) {
                        LocationType.WORK -> startRouteToWork()
                        LocationType.HOME -> startRouteToHome()
                        else -> {}
                    }
                }
            }.start()
        }
    }

    fun cancelCountDownTimer() {
        fixHandler.removeCallbacks(retryRunnable)
        isCountdownArmed = false
        stopFixUpdates()
        countDownTimer?.cancel()
        countdownTotalPrivate.update { 0 }
        coroutineScope.launch {
            val timerDelay = countdownTimerDelay.first()
            countdownTimerPrivate.update { timerDelay }
        }
    }

    private fun startRouteToWork() {
        coroutineScope.launch {
            val point = workPosition.first()
            if (StartCountdownRules.isSet(point)) startRouteTo(point!!)
        }
    }

    private fun startRouteToHome() {
        coroutineScope.launch {
            val point = homePosition.first()
            if (StartCountdownRules.isSet(point)) startRouteTo(point!!)
        }
    }

    override fun onCleared() {
        // The countdown belongs to this screen, it must not fire after the screen is gone
        isCountdownArmed = false
        stopFixUpdates()
        countDownTimer?.cancel()
    }
}

const val LOCATION_RADIUS = 0.01
const val LOCATION_REQUEST_DURATION_MS = 20_000L
