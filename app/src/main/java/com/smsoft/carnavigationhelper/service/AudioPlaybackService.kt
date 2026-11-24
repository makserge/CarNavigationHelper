package com.smsoft.carnavigationhelper.service

import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@UnstableApi
@AndroidEntryPoint
class AudioPlaybackService : MediaSessionService() {
    @Inject
    lateinit var mediaSession: MediaSession

    override fun onCreate() {
        super.onCreate()
        // Android 15 and newer: a play press from a headset or car button is refused once the service has left the
        // foreground. A longer timeout keeps the service able to start playback for longer than the default
        setForegroundServiceTimeoutMs(FOREGROUND_TIMEOUT_MS)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = mediaSession

    override fun onDestroy() {
        // The session and its BassPlayer are app-wide singletons (PlayerModule) that the next service instance and
        // PlayerViewModel get again, so they are only paused and detached here. Releasing them would hand a freed
        // session to the next service and nothing would play until the process is killed
        mediaSession.player.pause()
        if (isSessionAdded(mediaSession)) {
            removeSession(mediaSession)
        }
        super.onDestroy()
    }

    private companion object {
        // 1 hour
        const val FOREGROUND_TIMEOUT_MS = 60L * 60 * 1000
    }
}
