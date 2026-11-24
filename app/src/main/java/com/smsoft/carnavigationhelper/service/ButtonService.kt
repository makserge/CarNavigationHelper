package com.smsoft.carnavigationhelper.service

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.nav.NavigationController
import com.smsoft.carnavigationhelper.ui.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class ButtonService : Service() {
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)

    companion object {
        private const val SHOW_BUTTON = "SHOW_BUTTON"
        private const val REMOVE_WHEN_NAV_ENDS = "REMOVE_WHEN_NAV_ENDS"
        private const val CHANNEL_ID = "floating_button"
        private const val NOTIFICATION_ID = 2001
        private const val TAG = "ButtonService"
        // The activity hides the button in onStart; still visible after this time means the launch did not happen
        private const val LAUNCH_CHECK_MS = 2000L

        private var _serviceStarted = MutableStateFlow(false)
        val serviceStarted: StateFlow<Boolean>
            get() = _serviceStarted.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, ButtonService::class.java)
            startService(context, intent)
        }

        fun showButton(context: Context) {
            val intent = Intent(context, ButtonService::class.java).apply {
                putExtra(SHOW_BUTTON, true)
            }
            startService(context, intent)
        }

        /** Shown for a closed app with a running own navigation: the service removes the button when it ends. */
        fun showButtonUntilNavigationEnds(context: Context) {
            val intent = Intent(context, ButtonService::class.java).apply {
                putExtra(SHOW_BUTTON, true)
                putExtra(REMOVE_WHEN_NAV_ENDS, true)
            }
            startService(context, intent)
        }

        /** Removes the floating button and ends the service. */
        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, ButtonService::class.java))
            } catch (_: Exception) {
            }
        }

        fun hideButton(context: Context) {
            val intent = Intent(context, ButtonService::class.java).apply {
                putExtra(SHOW_BUTTON, false)
            }
            startService(context, intent)
        }

        // Not allowed from the background after the system stopped the service of an idle app,
        // the button then just stays hidden instead of crashing the app
        private fun startService(context: Context, intent: Intent) {
            try {
                context.startService(intent)
            } catch (_: IllegalStateException) {
            }
        }
    }

    @Inject
    lateinit var serviceOverlay: ServiceOverlay

    @Inject
    lateinit var navigation: NavigationController

    // Set while the button stands in for a closed app (own navigation still running)
    @Volatile
    private var removeWhenNavigationEnds = false

    override fun onCreate() {
        super.onCreate()
        _serviceStarted.update { true }
        startAsForeground()
        val context = this
        // Collect once per service instance, onStartCommand runs on every start/show/hide
        serviceScope.launch {
            navigation.state.collect { nav ->
                if (CollapseRules.removeWhenNavigationEnded(removeWhenNavigationEnds, nav)) {
                    withContext(Dispatchers.Main) { stopSelf() }
                }
            }
        }
        serviceScope.launch {
            serviceOverlay.navigateToNext.collect { shouldNavigate ->
                if (shouldNavigate) launchApp()
            }
        }
    }

    // Back to the app from the floating button. Not a plain startActivity from this service (that works only through the
    // background-start exemption of the overlay permission): a PendingIntent that the system sends on behalf of this app,
    // with the background start explicitly allowed (Android 14 and newer). A start that is blocked anyway is not silent:
    // the activity reports its start in AppVisibility, so an activity that is not started after a moment means it failed.
    @Suppress("DEPRECATION")
    private suspend fun launchApp() {
        // Same action/category as the launcher intent, so the existing task is brought to the front
        val intent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            val pending = PendingIntent.getActivity(
                this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val options = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                ).toBundle()
            } else {
                null
            }
            pending.send(this, 0, null, null, null, null, options)
        } catch (e: Exception) {
            Log.w(TAG, "Return to the app via PendingIntent failed, trying a direct start", e)
            try {
                startActivity(intent)
            } catch (e2: Exception) {
                Log.w(TAG, "Return to the app is blocked", e2)
                warnLaunchBlocked()
                return
            }
        }
        delay(LAUNCH_CHECK_MS)
        if (!AppVisibility.activityStarted) {
            Log.w(TAG, "The app did not come to the front after the tap on the floating button (start blocked?)")
            warnLaunchBlocked()
        }
    }

    private suspend fun warnLaunchBlocked() = withContext(Dispatchers.Main) {
        Toast.makeText(applicationContext, R.string.button_launch_blocked, Toast.LENGTH_LONG).show()
    }

    // Foreground, so the button stays above other apps while this app is in the background. Refused starts
    // (app not in front) are not fatal, the service then simply runs as a plain one.
    private fun startAsForeground() {
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.button_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                )
            )
            val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(getString(R.string.button_notification_title))
                .setContentText(getString(R.string.button_notification_text))
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
        } catch (_: Exception) {
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A null intent is a sticky restart after process death, so bring the button back
        val isShowButton = intent?.getBooleanExtra(SHOW_BUTTON, false) ?: true
        // Only a show request with the flag sets it; hide (the app is in front again) and a plain show clear it
        removeWhenNavigationEnds = isShowButton && (intent?.getBooleanExtra(REMOVE_WHEN_NAV_ENDS, false) ?: false)
        // The route may have ended just before this request: the state flow does not emit again, so look now
        if (CollapseRules.removeWhenNavigationEnded(removeWhenNavigationEnds, navigation.state.value)) {
            serviceOverlay.hide()
            stopSelf()
            return START_NOT_STICKY
        }
        if (isShowButton) {
            serviceOverlay.show()
        } else {
            serviceOverlay.hide()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        serviceJob.cancel()
        _serviceStarted.update { false }
        serviceOverlay.close()
        super.onDestroy()
    }
}