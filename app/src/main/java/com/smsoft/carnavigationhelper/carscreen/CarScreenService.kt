package com.smsoft.carnavigationhelper.carscreen

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.car.app.AppManager
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.validation.HostValidator
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.smsoft.carnavigationhelper.R
import kotlinx.coroutines.launch

/** What Android Auto starts: the device's whole screen on the car display (see [ScreenMirror]). */
class CarScreenService : CarAppService() {
    // The host gets a picture of the whole screen and can tap on it: outside debug builds only the known hosts
    override fun createHostValidator(): HostValidator =
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        } else {
            HostValidator.Builder(applicationContext)
                .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
                .build()
        }

    override fun onCreateSession(): Session = object : Session() {
        override fun onCreateScreen(intent: Intent): Screen = MirrorCarScreen(carContext)
    }
}

private class MirrorCarScreen(carContext: CarContext) : Screen(carContext), SurfaceCallback {
    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                carContext.getCarService(AppManager::class.java).setSurfaceCallback(this@MirrorCarScreen)
            }

            override fun onDestroy(owner: LifecycleOwner) = ScreenMirror.stop(carContext)
        })
        lifecycleScope.launch { ScreenMirror.state.collect { invalidate() } }
    }

    override fun onGetTemplate(): Template {
        val state = ScreenMirror.state.value
        val strip = ActionStrip.Builder()
        if (state == MirrorState.STOPPED) {
            strip.addAction(action(R.drawable.ic_car_retry) { ScreenMirror.requestStart(carContext) })
        } else {
            strip.addAction(action(R.drawable.ic_car_back) { global(AccessibilityService.GLOBAL_ACTION_BACK) })
            strip.addAction(action(R.drawable.ic_car_home) { global(AccessibilityService.GLOBAL_ACTION_HOME) })
        }
        val template = NavigationTemplate.Builder().setActionStrip(strip.build())
        // Without a pan action the host passes on no touches of the surface
        if (carContext.carAppApiLevel >= 2) {
            template.setMapActionStrip(ActionStrip.Builder().addAction(Action.PAN).build())
        }
        if (state != MirrorState.RUNNING) {
            val text = if (state == MirrorState.STOPPED) R.string.car_mirror_stopped else R.string.car_mirror_starting
            template.setNavigationInfo(MessageInfo.Builder(carContext.getString(text)).build())
        }
        return template.build()
    }

    private fun action(icon: Int, onClick: () -> Unit) = Action.Builder()
        .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, icon)).build())
        .setOnClickListener(onClick)
        .build()

    private fun global(action: Int) {
        touch()?.performGlobalAction(action)
    }

    private fun touch(): MirrorTouchService? = MirrorTouchService.instance.also {
        if (it == null) Log.w("ScreenMirror", "Touch ignored: the accessibility service is off")
    }

    override fun onSurfaceAvailable(container: SurfaceContainer) {
        val surface = container.surface ?: return
        if (container.width <= 0 || container.height <= 0) return
        ScreenMirror.attach(carContext, CarSurface(surface, container.width, container.height, container.dpi.coerceAtLeast(1)))
    }

    override fun onSurfaceDestroyed(container: SurfaceContainer) = ScreenMirror.detach(container.surface)

    override fun onClick(x: Float, y: Float) {
        val at = ScreenMirror.geometry(carContext)?.toScreen(x, y) ?: return
        touch()?.tap(at)
    }

    // Distances count against the finger: positive when it moves left or up
    override fun onScroll(distanceX: Float, distanceY: Float) {
        val g = ScreenMirror.geometry(carContext) ?: return
        touch()?.drag(g, -distanceX / g.scale, -distanceY / g.scale)
    }

    override fun onFling(velocityX: Float, velocityY: Float) {
        val g = ScreenMirror.geometry(carContext) ?: return
        touch()?.fling(g, velocityX / g.scale, velocityY / g.scale)
    }

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        val g = ScreenMirror.geometry(carContext) ?: return
        touch()?.pinch(g, g.toScreen(focusX, focusY), scaleFactor)
    }
}
