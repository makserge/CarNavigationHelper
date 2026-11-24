package com.smsoft.carnavigationhelper.ui.sync

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.transfer.TransferPhase
import com.smsoft.carnavigationhelper.data.transfer.TransferProgress
import kotlinx.coroutines.flow.Flow

/**
 * The ongoing notification of a music sync: the bar and one line, "42 % · 1.44 GB of 3.42 GB · 8.3 MB/s · about 4 min
 * left". Used by the automatic sync (SyncWorker) and by "Sync now" (ContentSyncService), so both look the same.
 */
object SyncProgressNotification {
    /** [line] null = no text and no bar yet (the notification the service starts with). */
    fun build(context: Context, channelId: String, progress: TransferProgress?, line: String?): Notification {
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        val builder = NotificationCompat.Builder(context, channelId)
            .setContentTitle(context.getString(R.string.sync_notification_title))
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            // Updates never make a sound or pop up again, and the entry keeps its place in the list
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
        if (progress != null && SyncProgressRules.isActive(progress)) {
            if (!line.isNullOrEmpty()) builder.setContentText(line)
            val percent = SyncProgressRules.percent(progress)
            val moving = percent == null || SyncProgressRules.barState(progress) == SyncBarState.INDETERMINATE
            builder.setProgress(100, percent ?: 0, moving)
        }
        return builder.build()
    }

    /**
     * Follows [progress] until cancelled and hands a new notification to [post] at most every
     * [SyncProgressRules.NOTIFICATION_INTERVAL_MS] (a new phase at once). Speed and time left are the smoothed
     * readouts of the screen, so the text does not flicker between two values.
     */
    suspend fun follow(
        context: Context,
        channelId: String,
        progress: Flow<TransferProgress?>,
        kind: SyncKind = SyncKind.MUSIC,
        post: suspend (Notification) -> Unit,
    ) {
        val text = SyncProgressText(context.resources)
        val speedReadout = SpeedReadout()
        val etaReadout = EtaReadout()
        postPaced(
            states = progress,
            pacer = NotificationPacer(),
            intervalMs = SyncProgressRules.NOTIFICATION_INTERVAL_MS,
            clock = { SystemClock.elapsedRealtime() },
            render = { p, now ->
                if (p == null || !SyncProgressRules.isActive(p)) {
                    null
                } else {
                    val copying = p.phase == TransferPhase.COPYING
                    val speed = speedReadout.update(now, p.bytesPerSecond.takeIf { copying })
                    val eta = etaReadout.update(now, SyncProgressRules.etaSeconds(SyncProgressRules.bytesLeft(p), speed).takeIf { copying })
                    p.phase to text.line(p, kind, speed, eta)
                }
            },
        ) { p, line -> post(build(context, channelId, p, line)) }
    }
}
