package com.smsoft.carnavigationhelper.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.nav.NavigationController
import com.smsoft.carnavigationhelper.nav.NavigationState
import com.smsoft.carnavigationhelper.nav.Speaker
import com.smsoft.carnavigationhelper.nav.ev.EvPhase
import com.smsoft.carnavigationhelper.nav.ev.EvTripController
import com.smsoft.carnavigationhelper.ui.MainActivity
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Foreground service (location | connectedDevice) that keeps the own navigation alive: with the screen off or another
 * app in front Android would otherwise throttle the location updates and the Bluetooth link. It has a persistent
 * notification with a "Stop navigation" action and stops the navigation when the task is swiped away. The navigation
 * itself still runs in [NavigationController]; this service only keeps the process and the sensors allowed.
 */
@AndroidEntryPoint
class NavigationService : Service() {
    @Inject lateinit var navigation: NavigationController
    @Inject lateinit var evTrip: EvTripController
    @Inject lateinit var speaker: Speaker

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        startAsForeground()
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopNavigationAndSelf()
            return START_NOT_STICKY
        }
        startAsForeground()
        // Never restarted by the system: the saved trip is taken up when the app opens again (TripResumer)
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // The app was swiped away: no screen to stop the voice prompts and the trip recording with
        stopNavigationAndSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        releaseWakeLock()
        // The voice must not go on after the service ended (swipe away, Stop action, arrival)
        speaker.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopNavigationAndSelf() {
        evTrip.cancel()
        navigation.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startAsForeground() {
        val type = foregroundTypeFor(this)
        if (type == null) {
            // Not allowed to run as a foreground service without the location permission
            stopSelf()
            return
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), type)
        } catch (_: Exception) {
            // Refused by the system (started from the background): the navigation then runs without the service
            stopSelf()
        }
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.nav_service_channel_name), NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addCategory(Intent.CATEGORY_LAUNCHER)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, NavigationService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.nav_service_title))
            .setContentText(getString(R.string.nav_service_text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .addAction(0, getString(R.string.nav_service_stop), stop)
            .build()
    }

    // The fixes keep coming with the screen off: the CPU stays awake for the navigation (bounded, released with the service)
    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CarNavigationHelper:navigation").apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_MAX_MS)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    companion object {
        const val ACTION_STOP = "com.smsoft.carnavigationhelper.action.STOP_NAVIGATION"
        private const val CHANNEL_ID = "navigation"
        private const val NOTIFICATION_ID = 2002
        private const val WAKE_LOCK_MAX_MS = 6 * 60 * 60 * 1000L

        /** The service types for the permissions granted now, null when it can not run as a foreground service. */
        fun foregroundTypeFor(context: Context): Int? {
            fun granted(permission: String) =
                context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
            return NavigationServiceRules.foregroundType(
                Build.VERSION.SDK_INT,
                hasLocationPermission = granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
                    granted(Manifest.permission.ACCESS_COARSE_LOCATION),
                hasBluetoothConnect = Build.VERSION.SDK_INT < 31 || granted(Manifest.permission.BLUETOOTH_CONNECT),
            )
        }

        fun start(context: Context) {
            context.startForegroundService(Intent(context, NavigationService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, NavigationService::class.java))
        }
    }
}

/**
 * Starts the [NavigationService] when the navigation or an EV leg becomes active and stops it afterwards (a few
 * seconds after the arrival so the last prompt is heard). Created with the navigation (it is injected where the
 * navigation is used) and lives as long as the process.
 */
@Singleton
class NavigationServiceLauncher @Inject constructor(
    @ApplicationContext private val context: Context,
    private val navigation: Lazy<NavigationController>,
    private val evTrip: Lazy<EvTripController>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var started = false
    private var stopJob: Job? = null
    private var running = false

    /** Idempotent: begins to watch the navigation. */
    fun ensureWatching() {
        if (started) return
        started = true
        scope.launch {
            combine(navigation.get().state, evTrip.get().state) { n, e -> n to e.phase }
                .collect { (n, phase) -> onChange(n, phase) }
        }
    }

    private fun onChange(nav: NavigationState, phase: EvPhase) {
        if (NavigationServiceRules.serviceWanted(nav, phase)) {
            stopJob?.cancel()
            stopJob = null
            if (!running && NavigationService.foregroundTypeFor(context) != null) {
                running = true
                try {
                    NavigationService.start(context)
                } catch (_: Exception) {
                    // Not allowed from the background: the navigation goes on without the service
                    running = false
                }
            }
        } else if (running && stopJob == null) {
            val linger = if (nav is NavigationState.Arrived) NavigationServiceRules.ARRIVAL_LINGER_MS else 0L
            stopJob = scope.launch {
                if (linger > 0) delay(linger)
                NavigationService.stop(context)
                running = false
                stopJob = null
            }
        }
    }
}
