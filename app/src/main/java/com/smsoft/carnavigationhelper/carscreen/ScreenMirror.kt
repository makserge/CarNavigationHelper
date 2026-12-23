package com.smsoft.carnavigationhelper.carscreen

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The surface the car gave the app. */
data class CarSurface(val surface: Surface, val width: Int, val height: Int, val dpi: Int)

enum class MirrorState { IDLE, STARTING, RUNNING, STOPPED }

/**
 * Shows the device's own screen on the car surface: a virtual display that mirrors the default display and draws
 * straight into the surface. One screen capture lives as long as the car session; when the car replaces its surface
 * only the target changes, because Android 14+ allows one virtual display per consent. Main thread only.
 */
object ScreenMirror {
    private const val TAG = "ScreenMirror"
    private const val START_TIMEOUT_MS = 15_000L

    private val main = Handler(Looper.getMainLooper())
    private val mutableState = MutableStateFlow(MirrorState.IDLE)
    val state: StateFlow<MirrorState> = mutableState.asStateFlow()

    private var target: CarSurface? = null
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null

    private val startTimeout = Runnable {
        if (mutableState.value == MirrorState.STARTING) {
            Log.w(TAG, "No screen capture after ${START_TIMEOUT_MS / 1000} s (consent not given, or the start was blocked)")
            mutableState.value = MirrorState.STOPPED
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "Screen capture ended by the system")
            release()
            mutableState.value = if (target == null) MirrorState.IDLE else MirrorState.STOPPED
        }
    }

    fun attach(context: Context, car: CarSurface) {
        target = car
        val running = display
        if (running != null) {
            running.resize(car.width, car.height, car.dpi)
            running.surface = car.surface
        } else {
            requestStart(context)
        }
    }

    fun detach(surface: Surface?) {
        // A late "destroyed" of an old surface must not take away the new one
        if (surface != null && target?.surface !== surface) return
        target = null
        display?.surface = null
    }

    /** Asks for the capture. Silent when the PROJECT_MEDIA app op was allowed over adb, else Android's dialog shows. */
    fun requestStart(context: Context) {
        if (projection != null || mutableState.value == MirrorState.STARTING) return
        mutableState.value = MirrorState.STARTING
        main.removeCallbacks(startTimeout)
        main.postDelayed(startTimeout, START_TIMEOUT_MS)
        val app = context.applicationContext
        try {
            // On the device's own display: the car session has a virtual display of its own
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY)
            app.startActivity(
                Intent(app, MirrorConsentActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
                options.toBundle(),
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not ask for the screen capture", e)
            startFailed()
        }
    }

    fun startFailed() {
        main.removeCallbacks(startTimeout)
        mutableState.value = MirrorState.STOPPED
    }

    /** Called by [ScreenMirrorService] once it runs in the foreground. False: nothing is mirrored, the service can end. */
    fun start(newProjection: MediaProjection): Boolean {
        main.removeCallbacks(startTimeout)
        val car = target
        if (car == null || projection != null) {
            newProjection.stop()
            if (projection == null) mutableState.value = MirrorState.IDLE
            return projection != null
        }
        newProjection.registerCallback(projectionCallback, main)
        projection = newProjection
        try {
            display = newProjection.createVirtualDisplay(
                "carnav-car-screen", car.width, car.height, car.dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, car.surface, null, main,
            )
        } catch (e: Exception) {
            release()
            throw e
        }
        Log.i(TAG, "Mirroring to ${car.width}x${car.height}@${car.dpi}")
        mutableState.value = MirrorState.RUNNING
        return true
    }

    /** The car session ended. */
    fun stop(context: Context) {
        main.removeCallbacks(startTimeout)
        target = null
        release()
        mutableState.value = MirrorState.IDLE
        val app = context.applicationContext
        app.stopService(Intent(app, ScreenMirrorService::class.java))
    }

    private fun release() {
        display?.release()
        display = null
        projection?.let {
            it.unregisterCallback(projectionCallback)
            it.stop()
        }
        projection = null
    }

    fun geometry(context: Context): MirrorGeometry? {
        val car = target ?: return null
        val screen = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val size = Point()
        @Suppress("DEPRECATION") // the real size in the current rotation, without needing a window
        screen.getRealSize(size)
        return MirrorGeometry(car.width, car.height, size.x, size.y).takeIf { it.valid }
    }
}
