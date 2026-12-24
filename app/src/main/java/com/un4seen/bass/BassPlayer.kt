package com.un4seen.bass
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.session.MediaSession
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.audio.Headroom
import com.smsoft.carnavigationhelper.audio.MusicSound
import com.smsoft.carnavigationhelper.data.TrackInfo
import com.smsoft.carnavigationhelper.data.database.repository.PlayerRepository
import com.smsoft.carnavigationhelper.nav.MusicDuck
import com.smsoft.carnavigationhelper.nav.OwnAnnouncement
import com.smsoft.carnavigationhelper.nav.OwnMusic
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import kotlin.math.pow
import kotlin.math.roundToInt

@UnstableApi
class BassPlayer(
    val context: Context,
    looper: Looper,
    private val playerRepository: PlayerRepository,
    private val userPreferencesRepository: UserPreferencesRepository,
) : SimpleBasePlayer(looper) {
    companion object {
        // Stored loudness of a song, put into MediaItem.mediaMetadata.extras by the UI (Double, only when known)
        const val EXTRA_LOUDNESS = "loudness"
        const val EXTRA_PEAK = "peak"

        // Songs after the loaded one that are measured ahead
        private const val MEASURE_AHEAD = 3

        // How often, and over how much sound, the level of the playing music is measured for the voice prompts
        private const val LEVEL_PROBE_MS = 200L
        // From the default to the measured gain
        private const val GAIN_SLIDE_MS = 1500
        // To the gain a changed sound setting (preamp, equaliser) leaves room for
        private const val SOUND_SLIDE_MS = 200
    }

    // What a stream opened ahead is for: the file, and its name (the extension picks the decoder)
    private data class StreamKey(val uri: android.net.Uri, val fileName: String)

    private val handler = Handler(looper)

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var bassHandle: Int = 0
        set(value) {
            field = value
            // The visualiser of the player screen reads the samples of this stream (MusicSpectrumSource)
            MusicSpectrumSource.handle = value
        }
    private var isPrepared = false
    private var currentMediaItem: MediaItem? = null
    // The queue (natural order) with the Media3 data of every item, built once per item (PlayerQueue)
    private val queue = PlayerQueue<MediaItem, MediaItemData>(
        idOf = { it.mediaId },
        storedMsOf = { it.mediaMetadata.durationMs ?: 0L },
        factory = { item, durationMs ->
            val builder = MediaItemData.Builder(item.mediaId)
                .setMediaItem(item)
                .setMediaMetadata(item.mediaMetadata)
            if (durationMs != null) builder.setDurationUs(Util.msToUs(durationMs))
            builder.build()
        },
    )
    private val playlistItems: List<MediaItem> get() = queue.items
    private var currentIndex = 0

    // Shuffle mode: the play order lives in shuffleOrder (by media id), playlistItems stays in its natural order, so
    // the playlist the controllers see does not change when shuffle is switched
    private val shuffleOrder = ShuffleOrder()
    private val shuffleEnabled: Boolean get() = shuffleOrder.enabled

    // Player volume below full scale (the music is lowered by ducking on top of it)
    private var userVolume = 0.8f
    // The music is lowered by this app's own announcement (not tied to the audio focus) and/or by another app's duck
    // (focus listener). A stream created meanwhile must start ducked too, and one ending must not undo the other
    private var ownAnnouncementDuck = false
    private var focusDuck = false
    // The last song of the queue has ended: Play starts the queue again
    private var queueEnded = false
    private val ducked: Boolean get() = MusicDuck.isDucked(ownAnnouncementDuck, focusDuck)

    // The app's own announcements lower the music here, whether or not an audio focus is involved. The speaker calls
    // this itself in the moment its prompt starts (OwnAnnouncement.onChange; both run on the main thread), so the ramp
    // is over before the first word however busy the main thread is
    private val ownAnnouncementChanged: (Boolean) -> Unit = { active ->
        ownAnnouncementDuck = active
        BASS.BASS_ChannelSlideAttribute(
            bassHandle, BASS.BASS_ATTRIB_VOL, PlaybackRules.targetVolume(userVolume, ducked, duckPercent),
            if (active) MusicDuck.DOWN_MS else MusicDuck.UP_MS,
        )
    }

    // Playback starts on the next AUDIOFOCUS_GAIN: the focus was delayed (e.g. during a call)
    // or lost for a while. A pause by the user clears it, so that music is not resumed by itself
    private var resumeOnFocusGain = false

    // Why nothing plays: no song of the queue could be opened. The next successful load clears it. The same object is
    // published until then, because SimpleBasePlayer compares errors by reference and would announce a new one on
    // every state update. Its message is for the user: the player screen and the car display (through the media
    // session) show it as it is
    private var playerError: PlaybackException? = null
    // The pending callback that clears the focus error, so a release can cancel it
    private var clearFocusError: Runnable? = null

    // Format of the loaded song for the player screen, null when nothing is loaded
    private val trackInfoInt = MutableStateFlow<TrackInfo?>(null)
    val trackInfo: StateFlow<TrackInfo?> = trackInfoInt.asStateFlow()

    // Runs on the player's looper, the DB writes switch to IO
    private val scope = CoroutineScope(SupervisorJob() + handler.asCoroutineDispatcher())

    private var normalizationEnabled = UserPreferencesRepository.DEFAULT_VOLUME_NORMALIZATION
    // The gain slider of the player settings, added to the normalisation gain of every song
    private var userGainDb = UserPreferencesRepository.DEFAULT_PLAYER_GAIN_DB
    // Normalisation gain of the loaded song, null when it is off or the song is not measured yet
    private var appliedGainDb: Double? = null
    // How far the gain of the loaded song is held back so that preamp, track gain and equaliser boost fit (Headroom), <= 0
    private var headroomCutDb = 0.0
    // How far the chain would clip the peaks of the loaded song (dB over full scale, 0 = fits); null when not measured yet
    private var overDb: Double? = null
    // The sound settings as the chain has them: the headroom of every song depends on the preamp and the equaliser
    private var sound = MusicSound()

    // Measurements of this run by mediaId (null = failed, not tried again). Stored ones come in the extras
    private val measured = HashMap<String, Loudness?>()
    private val pendingMeasurements = ArrayDeque<MediaItem>()
    private var measuringId: String? = null
    // Decoding a whole file takes a while, so it runs on one background thread with a low priority
    private val analyzer = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            runnable.run()
        }, "Loudness")
    }

    // The stream of the song that comes next is created ahead on this thread while the current one plays: opening the
    // file is a binder call into the content provider (about 0.4 s on the box) and creating the stream reads its
    // header (about 0.3 s), both of which otherwise run on the main thread at the song end
    private val opener = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "BassOpen").apply { isDaemon = true } }
    private val nextStream = StreamPrefetcher<StreamKey>(
        executor = opener,
        open = { key ->
            context.contentResolver.openFileDescriptor(key.uri, "r")?.use { createStream(it, key.fileName) } ?: 0
        },
        free = { BASS.BASS_StreamFree(it) },
        // The output may have been set up anew since the stream was created
        isValid = { BASS.BASS_ChannelGetInfo(it, BASS.BASS_CHANNELINFO()) },
    )

    // "Music level during announcements": how much the music is lowered while a prompt is spoken (percent)
    private var duckPercent = MusicDuck.DEFAULT_PERCENT

    // Equaliser, preamp, and balance on every stream
    private val soundChain = BassSoundChain()

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        val sinceOwnPrompt = OwnAnnouncement.msSinceEdge(android.os.SystemClock.elapsedRealtime())
        val ownActive = OwnAnnouncement.active.value
        val ducksOnly = PlaybackRules.focusLossDucksOnly(focusChange, ownActive, sinceOwnPrompt)
        // Every focus change of the music, with how close it came to an own prompt: adb logcat -s AnnounceAudio
        Log.i(
            "AnnounceAudio",
            "music focus change=$focusChange ownPrompt=$ownActive sinceOwnPrompt=" +
                (if (sinceOwnPrompt == Long.MAX_VALUE) "never" else "${sinceOwnPrompt}ms") +
                (if (ducksOnly && focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) " -> duck only (own prompt)" else ""),
        )
        com.smsoft.carnavigationhelper.diag.AnnounceDiagLog.get(context).event(
            "music focus change=$focusChange ownPrompt=$ownActive sinceOwnPrompt=" +
                (if (sinceOwnPrompt == Long.MAX_VALUE) "never" else "${sinceOwnPrompt}ms") + (if (ducksOnly) " duckOnly" else ""),
        )
        when {
            // A navigation prompt (this app's own or another app's) only lowers the music, to the level of the
            // setting, with a short ramp. A transient loss while this app speaks, or shortly after an own prompt,
            // is treated the same: an own prompt never pauses the music
            ducksOnly -> {
                focusDuck = true
                BASS.BASS_ChannelSlideAttribute(
                    bassHandle, BASS.BASS_ATTRIB_VOL, PlaybackRules.targetVolume(userVolume, true, duckPercent), MusicDuck.DOWN_MS,
                )
            }
            focusChange == AudioManager.AUDIOFOCUS_GAIN -> {
                // Back up to the full level with a short ramp, unless an own announcement still lowers the music
                focusDuck = false
                BASS.BASS_ChannelSlideAttribute(
                    bassHandle, BASS.BASS_ATTRIB_VOL, PlaybackRules.targetVolume(userVolume, ducked, duckPercent), MusicDuck.UP_MS,
                )
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    // The focus has just come back
                    startPlayback(requestFocus = false)
                }
            }
            focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // Pause but keep the focus, so playback resumes when the call or the assistant is over
                if (BASS.BASS_ChannelIsActive(bassHandle) == BASS.BASS_ACTIVE_PLAYING) {
                    resumeOnFocusGain = true
                    BASS.BASS_ChannelPause(bassHandle)
                }
            }
            focusChange == AudioManager.AUDIOFOCUS_LOSS -> {
                focusDuck = false
                handleSetPlayWhenReady(false)
            }
        }
        handler.post { publishState() }
    }

    // One request for both request and abandon: AudioManager matches them by the listener
    private val audioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        )
        .setAcceptsDelayedFocusGain(true)
        // No automatic ducking by the system (it lowers to 20 %): the duck comes to the listener, which lowers the
        // music only as far as the setting says
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener(focusChangeListener)
        .build()

    // The audio output (car Bluetooth, headphones) is about to go away and Android would move the sound to the phone
    // speaker. Unlike ExoPlayer, SimpleBasePlayer does not handle this itself
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(receiverContext: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                // The same path as the pause button, so the Media3 state, the notification and the focus follow
                this@BassPlayer.pause()
            }
        }
    }

    // Registered exactly while the music plays or waits for the audio focus (see updateNoisyReceiver)
    private val noisyRegistration = RegistrationGuard(
        register = {
            // The broadcast arrives on the player's looper, like every other call into the player. It is a protected
            // system broadcast, which a not-exported receiver still gets: from API 33 the platform flag lets the system
            // through, below that the compat registers the receiver with the app's own signature permission, which the
            // system is exempt from
            ContextCompat.registerReceiver(
                context,
                noisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                null,
                handler,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        },
        unregister = { context.unregisterReceiver(noisyReceiver) },
    )

    // The output is shared with the voice prompts, which are mixed into it (BassOutput)
    private var outputAcquired = run {
        // The device's own output rate, the rate BASS_Init gets (BASS uses the device rate on Android anyway)
        BassOutput.nativeRate = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 0
        BassOutput.acquire()
    }

    // The output may not have been there when the player was made (early after a boot): tried again with every load.
    // Until then the player is no user of the output, and the last voice prompt would free it under the music
    private fun ensureOutput() {
        if (!outputAcquired) outputAcquired = BassOutput.acquire()
    }

    init {
        // The saved shuffle mode is applied to the first queue; a change from any controller comes back here as a no-op
        scope.launch {
            userPreferencesRepository.musicShuffleFlow.distinctUntilChanged().collect { enabled ->
                if (enabled != shuffleEnabled) {
                    applyShuffle(enabled)
                    prepareNext()
                    publishState()
                }
            }
        }
        OwnMusic.levels(userVolume, PlaybackRules.targetVolume(userVolume, true, duckPercent))
        OwnMusic.liveVolume = {
            if (bassHandle == 0) null else {
                val v = BASS.FloatValue()
                if (BASS.BASS_ChannelGetAttribute(bassHandle, BASS.BASS_ATTRIB_VOL, v)) v.value else null
            }
        }
        // Switching the normalisation applies to the playing song right away
        scope.launch {
            userPreferencesRepository.volumeNormalizationFlow.distinctUntilChanged().collect { enabled ->
                normalizationEnabled = enabled
                applyGain()
                queueMeasurements()
            }
        }
        // The gain slider applies to the playing song at once
        scope.launch {
            userPreferencesRepository.playerGainFlow.distinctUntilChanged().collect { gainDb ->
                userGainDb = gainDb
                applyGain()
            }
        }
        // Equaliser, preamp and balance apply to the playing song at once (the chain glides, no clicks), and the gain
        // of the song follows to what they leave room for
        scope.launch {
            userPreferencesRepository.musicSoundFlow.distinctUntilChanged().collect {
                sound = it
                soundChain.update(it)
                applyGain(SOUND_SLIDE_MS)
            }
        }
        // An announcement that is being spoken already, and every one after it (see ownAnnouncementChanged)
        ownAnnouncementDuck = OwnAnnouncement.active.value
        OwnAnnouncement.onChange = ownAnnouncementChanged
        scope.launch {
            userPreferencesRepository.musicDuckPercentFlow.distinctUntilChanged().collect { percent ->
                duckPercent = percent
                OwnMusic.levels(userVolume, PlaybackRules.targetVolume(userVolume, true, duckPercent))
                if (ducked) applyVolume()
            }
        }
    }

    private var stateCalls = 0

    override fun getState(): State {
        val timingFrom = NextTiming.begin()
        try {
            return buildState()
        } finally {
            NextTiming.end("getState #${++stateCalls} n=${playlistItems.size}", timingFrom)
        }
    }

    private fun buildState(): State {
        val streamMs: Long? = if (bassHandle != 0) {
            (BASS.BASS_ChannelBytes2Seconds(bassHandle, BASS.BASS_ChannelGetLength(bassHandle, 0)) * 1000).toLong()
        } else null

        val currentPosMs = if (bassHandle != 0) {
            (BASS.BASS_ChannelBytes2Seconds(bassHandle, BASS.BASS_ChannelGetPosition(bassHandle, 0)) * 1000).toLong()
        } else 0L

        // Built once per item (PlayerQueue). Every duration is the stored one, so a song change alone leaves the timeline
        // equal and Media3 pushes no queue to the platform session (it rebuilds the whole queue per timeline change)
        val playlistData = queue.data(currentIndex, streamMs)

        val stateBuilder = State.Builder()
            .setAvailableCommands(
                Player.Commands.Builder().addAll(
                    COMMAND_PLAY_PAUSE,
                    COMMAND_PREPARE,
                    COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                    COMMAND_GET_CURRENT_MEDIA_ITEM,
                    COMMAND_GET_TIMELINE,
                    COMMAND_CHANGE_MEDIA_ITEMS,
                    COMMAND_GET_METADATA,
                    COMMAND_SEEK_TO_NEXT,
                    COMMAND_SEEK_TO_PREVIOUS,
                    COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    // A tap on a playlist row starts that song (handleSeek loads and starts the index)
                    COMMAND_SEEK_TO_MEDIA_ITEM,
                    COMMAND_SET_SHUFFLE_MODE,
            ).build())
            .setShuffleModeEnabled(shuffleEnabled)
            // A refused audio focus keeps the stream loaded, but its error needs STATE_IDLE to be shown
            .setPlaybackState(if (isPrepared && playerError == null) STATE_READY else STATE_IDLE)
            // SimpleBasePlayer accepts an error only in STATE_IDLE
            .setPlayerError(if (isPrepared && playerError == null) null else playerError)
            .setCurrentMediaItemIndex(if (playlistItems.isEmpty()) C.INDEX_UNSET else currentIndex)
            // A start that waits for the audio focus still counts as playing (like ExoPlayer does), so that
            // MediaSessionService stays in the foreground until the focus comes back
            .setPlayWhenReady(isPlayingOrWaiting(), PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackSuppressionReason(
                if (resumeOnFocusGain) PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS else PLAYBACK_SUPPRESSION_REASON_NONE
            )
            .setContentPositionMs(currentPosMs)
            .setPlaylist(playlistData)

        return stateBuilder.build()
    }

    // Items that came through the session carry their uri in requestMetadata only. Reading just localConfiguration gave
    // null for them, so the same file under a new id was taken for another song and lost its position (the
    // ViewModel reads both places, too)
    private fun uriOf(item: MediaItem): String? =
        (item.localConfiguration?.uri ?: item.requestMetadata.mediaUri)?.toString()

    override fun handleSetMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPos: Long): ListenableFuture<*> {
        // What plays now, read before the old stream goes away. A replaced queue keeps the playing state, and the song
        // that is still in it keeps its position (PlaybackRules.planReplace)
        val oldId = currentMediaItem?.mediaId
        val oldUri = currentMediaItem?.let(::uriOf)
        val wasPlaying = isBassPlaying()
        val oldPositionMs = if (bassHandle != 0) {
            (BASS.BASS_ChannelBytes2Seconds(bassHandle, BASS.BASS_ChannelGetPosition(bassHandle, 0)) * 1000).toLong()
        } else 0L

        queue.set(mediaItems)
        // C.INDEX_UNSET resets the position, the old index may not exist in the new (shorter) playlist
        currentIndex = if (startIndex in playlistItems.indices) startIndex else 0

        if (playlistItems.isEmpty()) {
            freeStream()
            publishState()
            return Futures.immediateVoidFuture()
        }

        currentMediaItem = playlistItems[currentIndex]
        syncShuffle()

        loadBassStream()
        if (bassHandle != 0) {
            val plan = PlaybackRules.planReplace(oldId, currentMediaItem?.mediaId, wasPlaying, oldPositionMs, startPos,
                oldUri, currentMediaItem?.let(::uriOf))
            plan.seekToMs?.let { ms ->
                BASS.BASS_ChannelSetPosition(bassHandle, BASS.BASS_ChannelSeconds2Bytes(bassHandle, ms / 1000.0), BASS.BASS_POS_BYTE)
            }
            // The audio focus is held while the music plays, so the new stream just goes on
            if (plan.play) startPlayback(requestFocus = false)
        }
        publishState()

        return Futures.immediateVoidFuture()
    }

    // Songs taken off the blacklist are appended to the running playlist, so the music goes on untouched
    override fun handleAddMediaItems(index: Int, mediaItems: MutableList<MediaItem>): ListenableFuture<*> {
        // The same song twice would break the playlist
        val have = playlistItems.mapTo(HashSet()) { it.mediaId }
        val newItems = mediaItems.distinctBy { it.mediaId }.filter { item -> item.mediaId !in have }
        val wasEmpty = playlistItems.isEmpty()
        queue.add(index, newItems)

        if (wasEmpty && playlistItems.isNotEmpty()) {
            currentIndex = 0
            currentMediaItem = playlistItems[0]
            syncShuffle()
            loadBassStream()
        } else {
            if (index <= currentIndex) currentIndex += newItems.size
            syncShuffle()
            // The song that follows may be another one now
            prepareNext()
        }
        publishState()
        return Futures.immediateVoidFuture()
    }

    // A dislike in the track list: the caller blacklists the song in the DB, here it only leaves the playlist
    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int): ListenableFuture<*> {
        removeItems(fromIndex, toIndex)
        return Futures.immediateVoidFuture()
    }

    // When the loaded song is removed, the one that followed it is loaded (the first one when it was the last)
    // and keeps playing if the removed one was playing. A paused one stays paused (Next starts it in handleSeek)
    // nextId (shuffle only) is the song that follows in the play order: it is loaded instead of the song at fromIndex
    private fun removeItems(fromIndex: Int, toIndex: Int, nextId: String? = null) {
        val currentRemoved = currentIndex in fromIndex until toIndex
        val wasPlaying = BASS.BASS_ChannelIsActive(bassHandle) == BASS.BASS_ACTIVE_PLAYING
        val removedIds = if (shuffleEnabled) playlistItems.subList(fromIndex, toIndex).map { it.mediaId } else emptyList()
        queue.removeRange(fromIndex, toIndex)
        NextTiming.mark("P2 subList.clear")

        when {
            playlistItems.isEmpty() -> {
                // Nothing left to play
                resumeOnFocusGain = false
                abandonFocus()
                currentIndex = 0
                freeStream()
            }
            currentRemoved -> {
                val shuffled = nextId?.let { id -> playlistItems.indexOfFirst { it.mediaId == id } }?.takeIf { it >= 0 }
                currentIndex = shuffled ?: if (fromIndex < playlistItems.size) fromIndex else 0
                currentMediaItem = playlistItems[currentIndex]
                NextTiming.mark("P2b before syncShuffle")
                if (nextId != null && shuffled != null) dropFromShuffle(removedIds) else syncShuffle()
                NextTiming.mark("P3 syncShuffle done")
                loadBassStream()
                NextTiming.mark("P3b loadBassStream done")
                if (wasPlaying) {
                    // The music goes on, so the audio focus is held
                    startPlayback(requestFocus = false)
                }
                NextTiming.mark("P8 startPlayback done")
            }
            else -> {
                if (currentIndex >= toIndex) currentIndex -= toIndex - fromIndex
                dropFromShuffle(removedIds)
                // The song that follows may be another one now
                prepareNext()
            }
        }
        NextTiming.mark("P8b before publishState")
        publishState()
        NextTiming.mark("P8c publishState returned")
    }

    // The play order follows the queue after any change of it, with the loaded song as the fixed point
    // Songs left the queue and the loaded song is the one the order is at: they only leave the order (linear). Otherwise
    // the whole order is brought in line
    private fun dropFromShuffle(removedIds: List<String>) {
        if (!shuffleEnabled) return
        if (shuffleOrder.currentId != currentMediaItem?.mediaId) {
            syncShuffle()
        } else if (removedIds.size == 1) {
            shuffleOrder.remove(removedIds[0])
        } else {
            shuffleOrder.removeAll(removedIds)
        }
    }

    private fun syncShuffle() {
        if (!shuffleEnabled) return
        shuffleOrder.sync(playlistItems.map { it.mediaId }, playlistItems.getOrNull(currentIndex)?.mediaId)
    }

    // Switching the mode never touches the stream: only the order of the songs that follow changes
    private fun applyShuffle(enabled: Boolean) {
        shuffleOrder.setEnabled(enabled, playlistItems.map { it.mediaId }, currentMediaItem?.mediaId)
    }

    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
        if (shuffleModeEnabled != shuffleEnabled) {
            applyShuffle(shuffleModeEnabled)
            prepareNext()
            // Saved for the next start. Every controller (screen, notification, car) comes through here
            scope.launch(Dispatchers.IO) { userPreferencesRepository.setMusicShuffle(shuffleModeEnabled) }
        }
        publishState()
        return Futures.immediateVoidFuture()
    }

    private fun freeStream() {
        currentMediaItem = null
        isPrepared = false
        queueEnded = false
        // No queue, so nothing to report
        playerError = null
        if (bassHandle != 0) {
            BASS.BASS_StreamFree(bassHandle)
            bassHandle = 0
        }
        appliedGainDb = null
        trackInfoInt.value = null
        nextStream.clear()
    }

    // Opens the song at currentIndex, or the first readable one after it. One attempt is bounded (see
    // PlaybackRules.scan): when no song opens, the player stays idle with an error until Play, prepare or Previous
    // tries again from currentIndex, which then is the song after the last one tried. The auto-advance passes
    // autoAdvance: running out of songs at the end of the queue is then its normal end, not an error
    private fun loadBassStream(autoAdvance: Boolean = false) {
        isPrepared = false
        // No invalidateState here (nor at the end): every caller publishes the new state once itself, because each
        // published change of the queue makes Media3 rebuild and push the whole platform queue
        queueEnded = false
        ensureOutput()

        if (bassHandle != 0) {
            BASS.BASS_StreamFree(bassHandle)
            bassHandle = 0
        }
        NextTiming.mark("P5 StreamFree")

        // An unreadable song is skipped to the next one by the loop in scan. Skipping with seekToNext() would recurse
        // once per song and block the main thread (or overflow its stack) when the whole folder is gone
        val startIndex = currentIndex
        when (val scan = PlaybackRules.scan(startIndex, playlistItems.size) { index -> openStream(playlistItems[index]) }) {
            is OpenScan.Opened -> {
                currentIndex = scan.index
                currentMediaItem = playlistItems[currentIndex]
                // A song skipped as unreadable (or chosen from the list) is where the order goes on from
                shuffleOrder.focus(playlistItems[currentIndex].mediaId)
                bassHandle = scan.handle
                soundChain.attach(bassHandle)
                // A new stream starts at BASS's full volume, so the user volume is set before anything plays
                applyVolume()
                isPrepared = true
                playerError = null
                setupAutoAdvance(bassHandle)
                prepareNext()
            }
            is OpenScan.NothingPlayable -> {
                if (autoAdvance && scan.reachedEnd) {
                    // The songs after the one that just ended are all unreadable: stop at the end of the queue like
                    // after its last song, instead of an error and a queue position back at the start
                    currentIndex = playlistItems.size - 1
                    currentMediaItem = playlistItems[currentIndex]
                    playerError = null
                    queueEnded = true
                    Log.i("BassPlayer", "End of the queue: no readable song from #${startIndex + 1}, tried ${scan.tried}, ${scan.failure}")
                } else {
                    currentIndex = scan.nextIndex
                    currentMediaItem = playlistItems.getOrNull(currentIndex)
                    Log.e("BassPlayer", "No song could be opened: tried ${scan.tried} from #${startIndex + 1}, ${scan.failure}")
                    // A new object on every failed attempt: a failed Play is announced again
                    playerError = PlaybackException(errorMessage(scan.failure), null, scan.failure.errorCode)
                }
                // Nothing is left to start, so nothing waits for the audio focus and none is held
                resumeOnFocusGain = false
                abandonFocus()
            }
        }
        // Before the callers start the new stream
        applyGain()
        logStream()

    }

    // One line per song: what BASS really decodes and plays (the codec, the float flag and the resampler quality)
    private fun logStream() {
        if (bassHandle == 0) return
        val info = BASS.BASS_CHANNELINFO()
        if (!BASS.BASS_ChannelGetInfo(bassHandle, info)) return
        val src = BASS.FloatValue()
        BASS.BASS_ChannelGetAttribute(bassHandle, BASS.BASS_ATTRIB_SRC, src)
        val name = currentMediaItem?.mediaMetadata?.displayTitle?.toString() ?: ""
        val line = "stream ${codecName(info.ctype, name)} ctype=0x${Integer.toHexString(info.ctype)} freq=${info.freq} chans=${info.chans} " +
            "origres=${info.origres} float=${(info.flags and BASS.BASS_SAMPLE_FLOAT) != 0} SRC=${src.value.roundToInt()} " +
            "normalisation=${appliedGainDb?.let { "%.1f dB".format(java.util.Locale.ROOT, it) } ?: "none"} " +
            "headroom=${"%.1f dB".format(java.util.Locale.ROOT, headroomCutDb)} " +
            "over=${overText()} " +
            "deviceRate=${BassOutput.nativeRate}"
        Log.i("BassPlayer", line)
        diagOver(line)
    }

    private fun overText(): String = overDb?.let { "%.1f dB".format(java.util.Locale.ROOT, it) } ?: "unmeasured"

    private fun diagOver(line: String) {
        try { com.smsoft.carnavigationhelper.diag.AnnounceDiagLog.get(context).event(line) } catch (_: Throwable) { }
    }

    // The box's media volume at the start of playback: below the maximum it is a digital attenuation in front of the
    // 16-bit link to the head unit (the car's own volume knob is the better control)
    private fun logBoxVolume() {
        val volume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        Log.i("BassPlayer", "box media volume $volume of $max${if (volume < max) " (below maximum: set it to maximum and use the car's volume knob)" else ""}")
    }

    // Says what the user can do about it
    private fun errorMessage(failure: OpenFailure): String = context.getString(
        when (failure) {
            OpenFailure.NO_PERMISSION -> R.string.player_error_no_access
            OpenFailure.NOT_FOUND -> R.string.player_error_not_found
            OpenFailure.IO, OpenFailure.UNPLAYABLE -> R.string.player_error_cannot_play
        }
    )

    private fun openStream(item: MediaItem): OpenAttempt {
        val path = item.mediaMetadata.displayTitle?.toString() ?: ""
        // Created ahead while the song before it played (prefetchNext): nothing to open here
        item.localConfiguration?.uri?.let { uri ->
            val ready = nextStream.take(StreamKey(uri, path))
            if (ready != 0) {
                NextTiming.mark("P6 stream opened ahead")
                return OpenAttempt(ready)
            }
        }
        // The file may be gone since the last scan (deleted, renamed, SD card removed) or the folder grant lost
        val pfd = try {
            val uri = item.localConfiguration?.uri!!
            context.contentResolver.openFileDescriptor(uri, "r")
        } catch (e: Exception) {
            Log.e("BassPlayer", "Open File Error: $e")
            return OpenAttempt(0, PlaybackRules.openFailureOf(e))
        }
        NextTiming.mark("P6 openFileDescriptor")
        if (pfd == null) return OpenAttempt(0, OpenFailure.IO)

        // BASS keeps its own copy of the descriptor, so it is closed once the stream is created
        val handle = pfd.use { createStream(it, path) }
        NextTiming.mark("P6 stream created")
        if (handle == 0) {
            val error = BASS.BASS_ErrorGetCode()
            Log.e("BassPlayer", "BASS File Error: $error.")
            return OpenAttempt(0, OpenFailure.UNPLAYABLE)
        }
        return OpenAttempt(handle)
    }

    // 32-bit float streams: no 16-bit requantisation between the decoder, the gains and the DSP chain, 24-bit FLAC
    // keeps its resolution, lossy peaks above full scale are not clipped by the decoder. Runs on the main thread or on
    // [opener]; 0 when BASS can not decode the file
    private fun createStream(pfd: android.os.ParcelFileDescriptor, fileName: String): Int = when {
        fileName.endsWith(".flac", ignoreCase = true) -> BASSFLAC.BASS_FLAC_StreamCreateFile(pfd, 0, 0, BASS.BASS_SAMPLE_FLOAT)
        fileName.endsWith(".ape", ignoreCase = true) -> BASSAPE.BASS_APE_StreamCreateFile(pfd, 0, 0, BASS.BASS_SAMPLE_FLOAT)
        else -> BASS.BASS_StreamCreateFile(pfd, 0, 0, BASS.BASS_SAMPLE_FLOAT)
    }

    // The queue index of the song the auto-advance will load: the next one of the shuffle order, else the next in the
    // queue. Null at the end
    private fun nextIndex(): Int? = if (shuffleEnabled) {
        shuffleOrder.peekNext()?.let { id -> playlistItems.indexOfFirst { it.mediaId == id } }?.takeIf { it >= 0 }
    } else {
        (currentIndex + 1).takeIf { it < playlistItems.size }
    }

    // After every change of what plays next (a new song, shuffle switched, songs added or removed): its stream is
    // created ahead and its loudness measured
    private fun prepareNext() {
        if (bassHandle == 0) return
        val next = nextIndex()
        prefetchNext(next)
        queueMeasurements(next)
    }

    // Creates the stream of the next song on [opener]; openStream takes it when that song is loaded. A failed open is
    // left to openStream, so an unreadable song is reported and skipped as before
    private fun prefetchNext(next: Int?) {
        val item = next?.let { playlistItems.getOrNull(it) }
        val uri = item?.localConfiguration?.uri
        if (item == null || uri == null) {
            nextStream.clear()
            return
        }
        nextStream.prefetch(StreamKey(uri, item.mediaMetadata.displayTitle?.toString() ?: ""))
    }

    // The focus is given back: a duck another app caused ends with it, no GAIN follows an abandon (A7: it used to stay
    // at the duck level until the next prompt ended)
    private fun abandonFocus() {
        audioManager.abandonAudioFocusRequest(audioFocusRequest)
        focusDuck = PlaybackRules.duckAfterAbandon(focusDuck)
        if (bassHandle != 0) applyVolume()
    }

    // The user volume (lowered while ducked) is a property of the stream, not of the player
    private fun applyVolume() {
        BASS.BASS_ChannelSetAttribute(bassHandle, BASS.BASS_ATTRIB_VOL, PlaybackRules.targetVolume(userVolume, ducked, duckPercent))
    }

    private fun setupAutoAdvance(handle: Int) {
        BASS.BASS_ChannelSetSync(handle, BASS.BASS_SYNC_END, 0, { _, _, _, _ ->
            handler.post {
                // The song that ended may have been replaced before this ran (Next, a dislike, a new queue)
                if (PlaybackRules.isStaleEnd(handle, bassHandle)) return@post
                NextTiming.start("A0 auto-advance n=${playlistItems.size} shuffle=$shuffleEnabled index=$currentIndex")
                // With shuffle the next song of the play order, and its end is the end of the queue as before
                val shuffledNext = if (shuffleEnabled) {
                    shuffleOrder.next({ playlistItems.map { it.mediaId } }, wrapAround = false)
                        ?.let { id -> playlistItems.indexOfFirst { it.mediaId == id } }?.takeIf { it >= 0 }
                } else null
                if (shuffledNext != null || (!shuffleEnabled && currentIndex < playlistItems.size - 1)) {
                    currentIndex = shuffledNext ?: (currentIndex + 1)
                    currentMediaItem = playlistItems[currentIndex]
                    loadBassStream(autoAdvance = true)
                    // The song that ended was playing, so the audio focus is held. No stream is open when the rest of
                    // the queue is unreadable
                    if (isPrepared) startPlayback(requestFocus = false)
                    NextTiming.mark("A1 before publishState")
                    publishState()
                    NextTiming.mark("A2 auto-advance done")
                } else {
                    BASS.BASS_ChannelStop(bassHandle)
                    isPrepared = false
                    queueEnded = true
                    // Another app that was paused for the music may go on
                    abandonFocus()
                    publishState()
                }
            }
        }, 0)
    }

    // Volume normalisation as one static gain per song with BASS_ATTRIB_VOLDSP (may go above 1), apart from
    // BASS_ATTRIB_VOL that carries the user volume and the ducking. A song that is not measured yet plays
    // at the default gain and slides to its own one when the measurement is done. slideMs = 0 sets the gain at once
    private fun applyGain(slideMs: Int = 0) {
        if (bassHandle == 0) {
            appliedGainDb = null
            overDb = null
            headroomCutDb = 0.0
            trackInfoInt.value = null
            return
        }
        val loudness = currentMediaItem?.let { loudnessOf(it) }
        appliedGainDb = if (normalizationEnabled && loudness != null) LoudnessAnalyzer.gainDb(loudness.lufs, loudness.peak) else null
        val normalisationDb = if (normalizationEnabled) appliedGainDb ?: LoudnessAnalyzer.DEFAULT_GAIN_DB else 0.0
        // The user gain also applies with normalisation off. Together with the preamp and an equaliser boost it is
        // held back to what the song has room for (Headroom); a song not measured yet counts as a loud master
        val wantedDb = normalisationDb + userGainDb
        val gainDb = Headroom.staticGainDb(wantedDb, loudness?.lufs ?: LoudnessAnalyzer.DEFAULT_LUFS, loudness?.peak, sound, normalizationEnabled)
        headroomCutDb = gainDb - wantedDb
        overDb = if (loudness == null) null else Headroom.overDb(gainDb, loudness.peak, sound)
        val volume = 10.0.pow(gainDb / 20.0).toFloat()
        if (slideMs <= 0 || !BASS.BASS_ChannelSlideAttribute(bassHandle, BASS.BASS_ATTRIB_VOLDSP, volume, slideMs)) {
            BASS.BASS_ChannelSetAttribute(bassHandle, BASS.BASS_ATTRIB_VOLDSP, volume)
        }
        updateTrackInfo()
    }

    // A measurement of this run, else the stored one that the UI put into the extras
    private fun loudnessOf(item: MediaItem): Loudness? {
        measured[item.mediaId]?.let { return it }
        val extras = item.mediaMetadata.extras ?: return null
        if (!extras.containsKey(EXTRA_LOUDNESS) || !extras.containsKey(EXTRA_PEAK)) return null
        return Loudness(extras.getDouble(EXTRA_LOUDNESS), extras.getDouble(EXTRA_PEAK))
    }

    // The loaded song (when unknown) first, then the ones that play after it, so that they start at their own gain.
    // Also with normalisation off: the peak and the loudness say how much preamp and track gain a song has room for
    private fun queueMeasurements(next: Int? = nextIndex()) {
        pendingMeasurements.clear()
        if (bassHandle == 0) return
        for (index in PlaybackRules.measureOrder(currentIndex, playlistItems.size, shuffleEnabled, next, MEASURE_AHEAD)) {
            val item = playlistItems[index]
            if (item.mediaId != measuringId && !measured.containsKey(item.mediaId) && loudnessOf(item) == null) {
                pendingMeasurements.add(item)
            }
        }
        measureNext()
    }

    private fun measureNext() {
        if (measuringId != null || analyzer.isShutdown) return
        val item = pendingMeasurements.removeFirstOrNull() ?: return
        measuringId = item.mediaId
        val uri = item.localConfiguration?.uri
        val fileName = item.mediaMetadata.displayTitle?.toString() ?: ""
        analyzer.execute {
            val loudness = uri?.let { LoudnessAnalyzer.measure(context, it, fileName) }
            handler.post { onMeasured(item, loudness) }
        }
    }

    private fun onMeasured(item: MediaItem, loudness: Loudness?) {
        measuringId = null
        measured[item.mediaId] = loudness
        if (loudness != null) {
            item.mediaId.toLongOrNull()?.let { id ->
                scope.launch(Dispatchers.IO) { playerRepository.setLoudness(id, loudness.lufs, loudness.peak) }
            }
            if (item.mediaId == currentMediaItem?.mediaId) {
                applyGain(GAIN_SLIDE_MS)
                diagOver("stream measured lufs=${"%.1f".format(java.util.Locale.ROOT, loudness.lufs)} over=${overText()}")
            }
        }
        measureNext()
    }

    private fun updateTrackInfo() {
        val info = BASS.BASS_CHANNELINFO()
        if (bassHandle == 0 || !BASS.BASS_ChannelGetInfo(bassHandle, info)) {
            trackInfoInt.value = null
            return
        }
        val bitrate = BASS.FloatValue()
        BASS.BASS_ChannelGetAttribute(bassHandle, BASS.BASS_ATTRIB_BITRATE, bitrate)
        trackInfoInt.value = TrackInfo(
            codec = codecName(info.ctype, currentMediaItem?.mediaMetadata?.displayTitle?.toString() ?: ""),
            bitrateKbps = if (bitrate.value.isFinite()) bitrate.value.roundToInt() else 0,
        )
    }

    private fun codecName(ctype: Int, fileName: String): String = when (ctype) {
        BASS.BASS_CTYPE_STREAM_MP3 -> "MP3"
        BASS.BASS_CTYPE_STREAM_MP2 -> "MP2"
        BASS.BASS_CTYPE_STREAM_MP1 -> "MP1"
        BASS.BASS_CTYPE_STREAM_OGG -> "OGG"
        BASS.BASS_CTYPE_STREAM_AIFF -> "AIFF"
        BASSFLAC.BASS_CTYPE_STREAM_FLAC, BASSFLAC.BASS_CTYPE_STREAM_FLAC_OGG -> "FLAC"
        BASSAPE.BASS_CTYPE_STREAM_APE -> "APE"
        else -> when {
            (ctype and BASS.BASS_CTYPE_STREAM_WAV) != 0 -> "WAV"
            // Decoded by the OS codecs (BASS_CTYPE_STREAM_AM/MF/CA), the file type tells more, e.g. M4A
            else -> fileName.substringAfterLast('.', "").uppercase().ifEmpty { "?" }
        }
    }

    override fun handlePrepare(): ListenableFuture<*> {
        loadAgainWhenEmpty()
        if (bassHandle != 0) isPrepared = true
        // Also after a failed try (loadAgainWhenEmpty), which shows its error
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    // Only Play, prepare and Previous try again (each attempt is bounded), so an unreadable folder costs nothing
    // while nobody asks for music
    private fun loadAgainWhenEmpty() {
        if (queueEnded && playlistItems.isNotEmpty()) {
            // With shuffle the rest of the order (songs added meanwhile), else a new one
            val shuffled = if (shuffleEnabled) {
                shuffleOrder.next(playlistItems.map { it.mediaId }, wrapAround = true)
                    ?.let { id -> playlistItems.indexOfFirst { it.mediaId == id } }?.takeIf { it >= 0 }
            } else null
            currentIndex = shuffled ?: PlaybackRules.restartIndex(currentIndex, playlistItems.size)
            currentMediaItem = playlistItems[currentIndex]
            loadBassStream()
        } else if (PlaybackRules.shouldReload(bassHandle != 0, playlistItems.size)) {
            loadBassStream()
        }
    }

    private fun isBassPlaying() = BASS.BASS_ChannelIsActive(bassHandle) == BASS.BASS_ACTIVE_PLAYING

    // While the music plays its level is measured every LEVEL_PROBE_MS: "the stream is active" does not say that sound
    // leaves the output (a silent passage, volume 0, a stalled stream), and only real sound keeps the audio path to the
    // car awake for the voice prompts (PathWake). The probe ends by itself when the music stops
    private val levelBuffer = FloatArray(1)
    private var levelProbing = false
    private val levelProbe = object : Runnable {
        override fun run() {
            if (!isBassPlaying()) {
                levelProbing = false
                return
            }
            // The level of the last LEVEL_PROBE_MS as it is mixed (volume and ducking applied)
            if (BASS.BASS_ChannelGetLevelEx(bassHandle, levelBuffer, LEVEL_PROBE_MS / 1000f, BASS.BASS_LEVEL_MONO or BASS.BASS_LEVEL_VOLPAN)) {
                OwnMusic.level(android.os.SystemClock.elapsedRealtime(), levelBuffer[0])
            }
            handler.postDelayed(this, LEVEL_PROBE_MS)
        }
    }

    private fun startLevelProbe() {
        if (levelProbing || !isBassPlaying()) return
        levelProbing = true
        handler.postDelayed(levelProbe, LEVEL_PROBE_MS)
    }

    // Playing or about to play: a start that waits for the audio focus counts too
    private fun isPlayingOrWaiting() = isBassPlaying() || resumeOnFocusGain

    // Ends every change of what plays: Media3 gets the new state and the noisy receiver follows it
    private fun publishState() {
        OwnMusic.set(isBassPlaying())
        startLevelProbe()
        updateNoisyReceiver()
        invalidateState()
    }

    private fun updateNoisyReceiver(needed: Boolean = isPlayingOrWaiting()) {
        try {
            noisyRegistration.update(needed)
        } catch (e: RuntimeException) {
            // The music matters more than reacting to a route change
            Log.e("BassPlayer", "Noisy receiver error: $e")
        }
    }

    // The one place that starts the loaded stream, so that the music never plays without the audio focus.
    // requestFocus = false: the music was playing until now (the next song, a skip) or the focus has just come back,
    // so it is held already. Asking again would take it back from a navigation prompt that ducks the music, and the
    // ducked volume would not be restored
    private fun startPlayback(requestFocus: Boolean) {
        if (bassHandle == 0) return
        logBoxVolume()
        // A duck left over from before (nothing sent a GAIN) must not start the stream at the duck level
        applyVolume()
        // Every start clears the old error: a refused focus sets it again below
        playerError = null
        if (!requestFocus) {
            BASS.BASS_ChannelPlay(bassHandle, false)
            return
        }
        val answer = PlaybackRules.focusAnswer(audioManager.requestAudioFocus(audioFocusRequest))
        // A delayed focus (e.g. during a call) starts playback on the later AUDIOFOCUS_GAIN,
        // even though the stream has never played yet
        resumeOnFocusGain = answer == FocusAnswer.WAIT_FOR_FOCUS
        when (answer) {
            FocusAnswer.PLAY -> {
                // Granted now means nobody ducks the music any more (no callback says so)
                focusDuck = false
                applyVolume()
                BASS.BASS_ChannelPlay(bassHandle, false)
            }
            FocusAnswer.STAY_PAUSED -> {
                Log.w("BassPlayer", "Audio focus refused: the music stays paused")
                // Tell the user why the player is silent. A new object on every refusal: a repeated Play is announced again
                PlaybackRules.focusErrorCode(answer)?.let { code ->
                    val error = PlaybackException(context.getString(R.string.player_error_focus_refused), null, code)
                    playerError = error
                    // Only for a short time: with an error set the notification and its Play button are hidden.
                    // A newer error (or a start, which clears it) must not be cleared by this older callback
                    clearFocusError?.let { handler.removeCallbacks(it) }
                    val clear = Runnable {
                        clearFocusError = null
                        if (playerError === error) {
                            playerError = null
                            publishState()
                        }
                    }
                    clearFocusError = clear
                    handler.postDelayed(clear, PlaybackRules.FOCUS_ERROR_SHOWN_MS)
                }
                BASS.BASS_ChannelPause(bassHandle)
            }
            FocusAnswer.WAIT_FOR_FOCUS -> {}
        }
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playWhenReady) {
            loadAgainWhenEmpty()
        }
        if (playWhenReady && bassHandle != 0) {
            startPlayback(requestFocus = true)
        } else {
            resumeOnFocusGain = false
            BASS.BASS_ChannelPause(bassHandle)
            abandonFocus()
        }
        publishState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int
    ): ListenableFuture<*> {
        // A Next press (app, media notification, car buttons) blacklists the playing song and moves on to the
        // following one. The end of a song advances in setupAutoAdvance, never here. On the last song the index is unset.
        // Once the last song has ended (not prepared) nothing is playing, so Next does nothing, as before
        if (seekCommand == COMMAND_SEEK_TO_NEXT || seekCommand == COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) {
            if (playlistItems.isNotEmpty() && isPrepared) {
                NextTiming.start("P0 Next n=${playlistItems.size} shuffle=$shuffleEnabled index=$currentIndex")
                playlistItems[currentIndex].mediaId.toLongOrNull()?.let { id ->
                    scope.launch(Dispatchers.IO) { playerRepository.setBlacklisted(id, true) }
                }
                // With shuffle the song to load is the next one of the play order (a new order at its end)
                val nextId = if (shuffleEnabled) shuffleOrder.next({ playlistItems.map { it.mediaId } }, wrapAround = true) else null
                NextTiming.mark("P1 shuffleOrder.next")
                removeItems(currentIndex, currentIndex + 1, nextId)
                // Next also starts the music when it was paused, as before (through the audio focus).
                // A start that waits for the focus happens when the focus comes back
                if (PlaybackRules.startAfterItemChange(isBassPlaying(), resumeOnFocusGain, bassHandle != 0) == ItemChangeStart.START) {
                    handleSetPlayWhenReady(true)
                }
                NextTiming.mark("P9 Next returns")
            }
            return Futures.immediateVoidFuture()
        }

        val isPrevious = seekCommand == COMMAND_SEEK_TO_PREVIOUS || seekCommand == COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
        // With shuffle Previous goes back through the songs that were played (the index Media3 computes is the natural
        // neighbour and means nothing here). At the start of the history the song starts again
        var shuffledPrevious: Int? = null
        if (shuffleEnabled && isPrevious && playlistItems.isNotEmpty()) {
            shuffledPrevious = shuffleOrder.previous()
                ?.let { id -> playlistItems.indexOfFirst { it.mediaId == id } }?.takeIf { it >= 0 }
            if (shuffledPrevious == null && bassHandle != 0) {
                BASS.BASS_ChannelSetPosition(bassHandle, 0, BASS.BASS_POS_BYTE)
                publishState()
                return Futures.immediateVoidFuture()
            }
        }

        if (shuffledPrevious == null && (mediaItemIndex == C.INDEX_UNSET || mediaItemIndex >= playlistItems.size)) {
            return Futures.immediateVoidFuture()
        }

        var effectiveMediaItemIndex = shuffledPrevious ?: mediaItemIndex

        if (shuffledPrevious == null && mediaItemIndex == currentIndex && positionMs == 0L && isPrevious) {
            if (currentIndex > 0) {
                effectiveMediaItemIndex = currentIndex - 1
            }
        }

        // Previous on the first song restarts it. With no stream (the last try found no readable song) it loads the
        // song again instead, like Play does
        if (effectiveMediaItemIndex != currentIndex || (bassHandle == 0 && isPrevious)) {
            val wasPlaying = isBassPlaying()
            currentIndex = effectiveMediaItemIndex
            currentMediaItem = playlistItems[currentIndex]
            loadBassStream()
            // A skip starts the music even when it was paused, but through the audio focus. Music that was playing
            // goes on with the focus it holds
            when (PlaybackRules.startAfterItemChange(wasPlaying, resumeOnFocusGain, bassHandle != 0)) {
                ItemChangeStart.CONTINUE -> startPlayback(requestFocus = false)
                ItemChangeStart.START -> startPlayback(requestFocus = true)
                ItemChangeStart.NOTHING -> {}
            }
        } else {
            // A place in the last song was chosen after its end: Play goes on there
            if (bassHandle != 0) queueEnded = false
            val bytes = BASS.BASS_ChannelSeconds2Bytes(bassHandle, positionMs / 1000.0)
            BASS.BASS_ChannelSetPosition(bassHandle, bytes, BASS.BASS_POS_BYTE)
        }
        publishState()
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        // Nothing plays after the release, so the route does not matter any more. A state published later must not
        // register the receiver again
        resumeOnFocusGain = false
        // The delayed clearing of the focus error must not run on a released player
        clearFocusError?.let { handler.removeCallbacks(it) }
        clearFocusError = null
        handler.removeCallbacks(levelProbe)
        if (OwnAnnouncement.onChange === ownAnnouncementChanged) OwnAnnouncement.onChange = null
        updateNoisyReceiver(needed = false)
        audioManager.abandonAudioFocusRequest(audioFocusRequest)
        scope.cancel()
        analyzer.shutdownNow()
        opener.shutdownNow()
        nextStream.close()
        BASS.BASS_StreamFree(bassHandle)
        bassHandle = 0
        OwnMusic.set(false)
        trackInfoInt.value = null
        // The voice prompts may still use the output: BASS is freed with its last user
        if (outputAcquired) BassOutput.release()
        return Futures.immediateVoidFuture()
    }
}

// Play/pause keys of headsets and remotes are a plain toggle. Without this Media3 waits for a second press and turns it
// into Next, which blacklists the song. Next still comes from the Next keys and the notification button
@UnstableApi
class MediaButtonCallback : MediaSession.Callback {
    // The media notification controller defines the platform media session of Media3 (notification, lock screen, car).
    // With the timeline command that session carries the whole queue, and every change of the timeline made Media3
    // rebuild and send all of it (about 1 s per change for 15,000 songs on the main thread). Without it the platform
    // session has no queue list: title, artist, position, play/pause, Next and Previous are not tied to it
    override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
        if (!session.isMediaNotificationController(controller)) {
            return super.onConnect(session, controller)
        }
        return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
            .setAvailablePlayerCommands(
                MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon().remove(Player.COMMAND_GET_TIMELINE).build()
            )
            .build()
    }

    override fun onMediaButtonEvent(
        session: MediaSession,
        controllerInfo: MediaSession.ControllerInfo,
        intent: Intent,
    ): Boolean {
        val event = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            ?: return false
        if (!PlaybackRules.isToggleKey(event.keyCode)) return false
        // The press acts once, on the down event; the key-up and repeats are swallowed
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val player = session.player
            if (player.playWhenReady) player.pause() else player.play()
        }
        return true
    }
}
