package com.smsoft.carnavigationhelper.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.network.LocalNetworkPermission
import com.smsoft.carnavigationhelper.data.server.ContentServer
import com.smsoft.carnavigationhelper.data.server.ServerState
import com.smsoft.carnavigationhelper.data.server.ServerStateRules
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import com.smsoft.carnavigationhelper.repository.AccessKeyRules
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@EntryPoint
@InstallIn(SingletonComponent::class)
interface ServerEntryPoint {
    fun userPreferences(): UserPreferencesRepository
}

// Runs the second sync server in the foreground, so Android keeps it alive while the car app is in the background.
// Reads its settings on each start; the settings screen restarts it after a change.
class ContentServerService : Service() {
    @Volatile private var server: ContentServer? = null
    @Volatile private var destroyed = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Two quick starts (Apply tapped twice) must not run at once: the second would find the port still taken
    private val startLock = Mutex()
    // The published state and onDestroy exclude each other, so a start that ends after onDestroy can not report
    // "running" over the "stopped" that onDestroy published
    private val stateLock = Any()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
        scope.launch { startLock.withLock { applySettings() } }
        return START_STICKY
    }

    private suspend fun applySettings() {
        // Also for a restart (Apply) and for a start the system made itself (sticky restart), which nobody marked
        publish(ServerState.STARTING)
        val prefs = EntryPointAccessors
            .fromApplication(applicationContext, ServerEntryPoint::class.java)
            .userPreferences()
        val enabled = prefs.serverEnabledFlow.first()
        val folder = prefs.playerPlaylistPathFlow.first()
        val port = prefs.serverPortFlow.first()
        val key = prefs.serverKeyFlow.first()
        server?.stop()
        server = null
        if (!enabled) {
            publish(ServerState.STOPPED)
            stopSelf()
            return
        }
        // Without the grant persisted when the folder was picked, every request would fail
        val hasFolderAccess = folder.isNotBlank() && contentResolver.persistedUriPermissions.any {
            it.uri == folder.toUri() && it.isReadPermission
        }
        if (!hasFolderAccess) {
            refuse(prefs, getString(R.string.server_error_folder))
            return
        }
        if (!AccessKeyRules.isValidServerKey(key)) {
            refuse(prefs, getString(R.string.server_error_key))
            return
        }
        // Android 17+ blocks the local network until the user allows it: the socket would bind and the toast would say
        // "running", but cyp's connections would only time out. The settings ask for the permission before the switch
        if (!LocalNetworkPermission.isGranted(applicationContext)) {
            refuse(prefs, getString(R.string.server_error_local_network))
            return
        }
        try {
            val started = ContentServer(applicationContext, folder.toUri(), port, key.trim()).also { it.start() }
            server = started
            // onDestroy may have run while the server was starting and then found no server to stop
            if (destroyed) {
                started.stop()
                server = null
                return
            }
            publish(ServerState.RUNNING)
            toast(getString(R.string.server_started, port))
        } catch (e: Exception) {
            refuse(prefs, getString(R.string.server_error_start, e.message ?: e.javaClass.simpleName))
        }
    }

    // A server that can not run turns its switch off. Otherwise every app start (also in the background, while
    // driving) would start it again and show the same error
    private suspend fun refuse(prefs: UserPreferencesRepository, message: String) {
        prefs.setServerEnabled(false)
        // After the switch is off: a start that finds "stopped" then also finds the switch off, so it can not loop
        publish(ServerState.STOPPED)
        toast(message)
        stopSelf()
    }

    // Only a live service reports the state
    private fun publish(state: ServerState) {
        synchronized(stateLock) {
            if (!destroyed) _state.value = state
        }
    }

    override fun onDestroy() {
        synchronized(stateLock) {
            destroyed = true
            _state.value = ServerState.STOPPED
        }
        scope.cancel()
        server?.stop()
        server = null
        super.onDestroy()
    }

    private fun toast(text: String) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show() }
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.server_channel_name), NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification() =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.server_notification_title))
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    companion object {
        private const val CHANNEL_ID = "second_sync_server"
        private const val NOTIFICATION_ID = 4731

        // What the server really does in this process. The stored switch only says what the user wants: it stays on
        // when Android refused a start in the background, and then nothing runs
        private val _state = MutableStateFlow(ServerState.STOPPED)
        val state: StateFlow<ServerState> = _state.asStateFlow()

        // onlyIfStopped is for the automatic starts (process start, app in the foreground): nothing happens while a
        // server runs or is on its way, and the check and the mark are one step, so two callers never both start it.
        // Throws if Android refuses the start (12+, from the background)
        fun start(context: Context, onlyIfStopped: Boolean = false) {
            // Marked here, before the service exists: until it does, a second caller would still see "stopped"
            val before = _state.getAndUpdate(ServerStateRules::afterStartRequest)
            if (onlyIfStopped && before != ServerState.STOPPED) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, ContentServerService::class.java))
            } catch (e: Exception) {
                // Nothing is on its way now, so the next caller may try
                _state.update { ServerStateRules.afterStartRefused(it, before) }
                throw e
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ContentServerService::class.java))
            // A start that was refused or has not created the service yet has no onDestroy to report it
            _state.value = ServerState.STOPPED
        }
    }
}
