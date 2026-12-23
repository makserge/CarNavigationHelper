package com.smsoft.carnavigationhelper.carscreen

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import com.smsoft.carnavigationhelper.R

/** Android captures the screen only while a mediaProjection foreground service runs. The work is in [ScreenMirror]. */
class ScreenMirrorService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val data = intent?.let { IntentCompat.getParcelableExtra(it, EXTRA_DATA, Intent::class.java) }
        val keep = try {
            // Before getMediaProjection: Android 14+ insists on this order
            startInForeground()
            val projection = data?.let {
                getSystemService(MediaProjectionManager::class.java)
                    .getMediaProjection(intent.getIntExtra(EXTRA_RESULT, 0), it)
            }
            if (projection == null) ScreenMirror.startFailed()
            projection != null && ScreenMirror.start(projection)
        } catch (e: Exception) {
            Log.w("ScreenMirror", "Could not start the screen capture", e)
            ScreenMirror.startFailed()
            false
        }
        if (!keep) stopSelf()
        return START_NOT_STICKY // the consent is good for one start only
    }

    private fun startInForeground() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.car_mirror_channel), NotificationManager.IMPORTANCE_LOW),
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_car_home)
            .setContentTitle(getString(R.string.car_mirror_running))
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "car_mirror"
        private const val NOTIFICATION_ID = 4790
        private const val EXTRA_RESULT = "result"
        private const val EXTRA_DATA = "data"

        fun intent(context: Context, resultCode: Int, data: Intent): Intent =
            Intent(context, ScreenMirrorService::class.java).putExtra(EXTRA_RESULT, resultCode).putExtra(EXTRA_DATA, data)
    }
}
