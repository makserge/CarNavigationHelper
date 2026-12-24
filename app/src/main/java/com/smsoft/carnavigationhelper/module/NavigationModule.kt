package com.smsoft.carnavigationhelper.module

import android.content.Context
import com.smsoft.carnavigationhelper.nav.AndroidSpeaker
import com.smsoft.carnavigationhelper.nav.FusedLocationSource
import com.smsoft.carnavigationhelper.nav.LocationSource
import com.smsoft.carnavigationhelper.nav.NavLanguage
import com.smsoft.carnavigationhelper.nav.NoSpeedLimits
import com.smsoft.carnavigationhelper.nav.SpeedLimitProvider
import com.smsoft.carnavigationhelper.nav.NavigationController
import com.smsoft.carnavigationhelper.nav.Speaker
import com.smsoft.carnavigationhelper.nav.RoutingEngine
import com.smsoft.carnavigationhelper.nav.ValhallaRoutingEngine
import com.smsoft.carnavigationhelper.nav.VoiceStatus
import com.smsoft.carnavigationhelper.nav.events.HttpAutobahnClient
import com.smsoft.carnavigationhelper.nav.events.RoadEventTracker
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import com.smsoft.carnavigationhelper.trips.AtomicFiles
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Singleton
import kotlin.coroutines.resume

@Module
@InstallIn(SingletonComponent::class)
object NavigationModule {
    private const val VOICE_STATUS_TRIES = 10
    private const val VOICE_STATUS_RETRY_MS = 30_000L

    /** One speaker for the navigation and the EV trip, so that their prompts do not overlap. */
    @Provides
    @Singleton
    fun provideSpeaker(@ApplicationContext context: Context, preferences: UserPreferencesRepository): Speaker {
        val speaker = AndroidSpeaker(context)
        // The voice volume setting is applied as it changes (and once at the start)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope.launch { preferences.voiceVolumeFlow.collect { speaker.setVolume(it) } }
        // The voice gain follows its setting the same way
        scope.launch { preferences.voiceGainDbFlow.collect { speaker.setVoiceGainDb(it) } }
        // The audio path delay (prompts are spoken earlier by it)
        scope.launch { preferences.audioLagMsFlow.collect { com.smsoft.carnavigationhelper.nav.AudioLag.currentMs = it } }
        // Keep the audio path awake during a trip (the keep-alive stream; the BASS device itself may stop between trips)
        scope.launch { preferences.keepPathAwakeFlow.collect { speaker.setKeepPathAwake(it) } }
        // The focus setting and the guidance keep-alive experiment
        scope.launch { preferences.focusModeFlow.collect { speaker.setFocusMode(it) } }
        scope.launch { preferences.guidanceKeepAliveFlow.collect { speaker.setGuidanceKeepAlive(it) } }
        scope.launch { preferences.audioTestFlagsFlow.collect { speaker.setAudioTestFlags(it) } }
        // The prompts always play on the navigation stream: there is no "prompt output" setting to apply any more
        // Engine and voice per language
        scope.launch { preferences.voiceSelectionFlow.collect { speaker.setVoiceSelection(it) } }
        // Engine and render path warm up at app start (a throwaway phrase, no sound), in the language and with the voice
        // of the settings, so the first real prompt does not pay the engine start and the voice loading
        scope.launch {
            speaker.setVoiceSelection(preferences.voiceSelectionFlow.first())
            speaker.warmUp(NavLanguage.fromTag(preferences.navLanguageFlow.first()))
        }
        // What the engine says about its voice, for the installer's check of the box; again after a change of the language or voice
        scope.launch {
            combine(preferences.navLanguageFlow, preferences.voiceSelectionFlow) { tag, selection -> tag to selection }
                .distinctUntilChanged()
                .collectLatest { (tag, selection) ->
                    speaker.setVoiceSelection(selection)
                    // An engine that did not start is tried again by the speaker: look again for a while
                    repeat(VOICE_STATUS_TRIES) {
                        val status = suspendCancellableCoroutine { c ->
                            speaker.whenReady { if (c.isActive) c.resume(speaker.voiceStatus(NavLanguage.fromTag(tag))) }
                        }
                        withContext(Dispatchers.IO) {
                            AtomicFiles.write(File(context.noBackupFilesDir, VoiceStatus.FILE_NAME), status.text(System.currentTimeMillis() / 1000))
                        }
                        if (status.verdict != VoiceStatus.Verdict.NO_ENGINE) return@collectLatest
                        delay(VOICE_STATUS_RETRY_MS)
                    }
                }
        }
        // The mute button of the navigation screen: prompts are dropped while muted, a running one is cut
        com.smsoft.carnavigationhelper.nav.VoiceMute.onMute { speaker.stop() }
        return com.smsoft.carnavigationhelper.nav.MutingSpeaker(speaker)
    }

    /** Hands the setting "GPS source" to AARE (started with the process). */
    @Provides
    @Singleton
    fun provideGpsSourceControl(
        @ApplicationContext context: Context,
        preferences: UserPreferencesRepository,
    ): com.smsoft.carnavigationhelper.nav.GpsSourceControl = com.smsoft.carnavigationhelper.nav.GpsSourceControl(
        detected = com.smsoft.carnavigationhelper.nav.bn220Detected(context),
        choice = preferences.gpsSourceFlow,
        gate = com.smsoft.carnavigationhelper.nav.AareCarPositionGate(context),
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )

    /** The ONE routing engine of the process: the navigation and the EV trip share it (one native Valhalla actor, serialised calls). */
    @Provides
    @Singleton
    fun provideRoutingEngine(@ApplicationContext context: Context, preferences: UserPreferencesRepository): RoutingEngine =
        ValhallaRoutingEngine(context, options = { kotlinx.coroutines.runBlocking { preferences.routeOptionsFlow.first() } })

    /** The running route or EV trip on disk (not backed up: it belongs to this device and this drive). */
    @Provides
    @Singleton
    fun provideActiveTripStore(@ApplicationContext context: Context): com.smsoft.carnavigationhelper.nav.ActiveTripStore =
        com.smsoft.carnavigationhelper.nav.ActiveTripStore(
            com.smsoft.carnavigationhelper.trips.FileTripJournal(java.io.File(context.noBackupFilesDir, "active_trip.json")),
        )

    @Provides
    @Singleton
    fun provideNavigationController(
        @ApplicationContext context: Context,
        speaker: Speaker,
        engine: RoutingEngine,
        preferences: UserPreferencesRepository,
        trips: com.smsoft.carnavigationhelper.trips.TripRecorder,
        activeTrip: com.smsoft.carnavigationhelper.nav.ActiveTripStore,
    ): NavigationController {
        val locations: LocationSource = FusedLocationSource(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e -> android.util.Log.e("CarNav", "Unhandled error in a navigation coroutine", e) })
        val controller = NavigationController(
            engine = engine,
            speaker = speaker,
            locations = locations,
            language = { NavLanguage.fromTag(preferences.navLanguageFlow.first()) },
            scope = scope,
            trips = trips,
            routeMemory = com.smsoft.carnavigationhelper.nav.RouteMemoryStore.inFilesDir(context.filesDir),
            ticks = com.smsoft.carnavigationhelper.nav.navTicks(),
            avoidTolls = { preferences.routeOptionsFlow.first().avoidTolls },
            activeTrip = activeTrip,
            speedLimits = (engine as? SpeedLimitProvider)?.let { com.smsoft.carnavigationhelper.nav.HintedSpeedLimits(it, com.smsoft.carnavigationhelper.nav.SqliteSpeedHints(context)) } ?: NoSpeedLimits,
            roadEvents = RoadEventTracker(
                sources = com.smsoft.carnavigationhelper.nav.events.RoadSources.default(
                    autobahn = HttpAutobahnClient().let { http ->
                        // Debuggable builds only: fixed events from files in Android/data/<app>/files/autobahn-fixture
                        val debuggable = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
                        if (debuggable) com.smsoft.carnavigationhelper.nav.events.FixtureAutobahnClient(context.getExternalFilesDir("autobahn-fixture"), http)
                        else http
                    },
                    infranode = com.smsoft.carnavigationhelper.nav.events.HttpInfraNodeClient(),
                    log = { android.util.Log.i("CarNav", it) },
                ),
                enabled = { preferences.roadEventsEnabledFlow.first() },
                sourceEnabled = { id -> id !in preferences.disabledRoadSourcesFlow.first() },
                scope = scope,
            ),
        )
        // 17a diagnostics: while a route is calculated or followed, every time the main thread does not answer for 200 ms
        // or more is one line in the announce log, with what it was busy with (see StallWatch)
        val stalls = com.smsoft.carnavigationhelper.diag.StallWatch { line ->
            android.util.Log.w("MainStall", line)
            com.smsoft.carnavigationhelper.diag.AnnounceDiagLog.get(context).event(line)
        }
        // 2026-12-18: also the first 60 s after process start (the double map build at start-up showed no stall line)
        var tripActive = false
        var startupWindow = true
        stalls.start()
        scope.launch {
            kotlinx.coroutines.delay(60_000)
            startupWindow = false
            if (!tripActive) stalls.stop()
        }
        scope.launch {
            controller.state.collect { s ->
                val active = s is com.smsoft.carnavigationhelper.nav.NavigationState.Navigating || s is com.smsoft.carnavigationhelper.nav.NavigationState.Routing
                tripActive = active
                if (active) stalls.start() else if (!startupWindow) stalls.stop()
            }
        }
        return controller
    }
}
