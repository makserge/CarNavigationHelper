package com.smsoft.carnavigationhelper.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import com.smsoft.carnavigationhelper.nav.ActiveTripStore
import com.smsoft.carnavigationhelper.nav.NavigationController
import com.smsoft.carnavigationhelper.nav.NavigationState
import com.smsoft.carnavigationhelper.nav.TripResume
import com.smsoft.carnavigationhelper.nav.ev.EvPhase
import com.smsoft.carnavigationhelper.nav.ev.EvTripController
import com.smsoft.carnavigationhelper.ui.screen.main.StartCountdown
import com.smsoft.carnavigationhelper.ui.screen.main.StartCountdownState
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** Takes up the route or EV trip that a power cut or the end of the process interrupted. Once per process. */
@Singleton
class TripResumer @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: ActiveTripStore,
    private val navigation: NavigationController,
    private val evTrip: EvTripController,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var done = false

    fun resumeOnce() {
        if (done) return
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        done = true
        scope.launch {
            val saved = withContext(Dispatchers.IO) { store.load() } ?: return@launch
            // The user was faster: that trip has replaced the saved one
            if (navigation.state.value !is NavigationState.Idle || navigation.picking.value || evTrip.state.value.phase != EvPhase.IDLE) return@launch
            if (!TripResume.worthTrying(saved, store.nowMs())) {
                store.clear()
                return@launch
            }
            // The automatic trip to home or work must not replace the restored one
            StartCountdownState.send(StartCountdown.Event.NavigationStarted)
            store.beginResume(saved)
            if (saved.ev) evTrip.resume(saved) else navigation.resume(saved)
            delay(CONFIRM_MS)
            store.confirmResume()
        }
    }

    private companion object {
        const val CONFIRM_MS = 60_000L
    }
}
