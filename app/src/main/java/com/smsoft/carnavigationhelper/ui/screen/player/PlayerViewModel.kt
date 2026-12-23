package com.smsoft.carnavigationhelper.ui.screen.player

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.text.Html
import androidx.annotation.OptIn
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.net.toUri
import androidx.core.text.HtmlCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.navigation.toRoute
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.Player as PlayerRoute
import com.smsoft.carnavigationhelper.data.TrackInfo
import com.smsoft.carnavigationhelper.data.database.entity.Song
import com.smsoft.carnavigationhelper.data.database.repository.PlayerRepository
import com.smsoft.carnavigationhelper.service.AudioPlaybackService
import com.un4seen.bass.BassPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import javax.inject.Inject
import kotlin.random.Random

@OptIn(UnstableApi::class)
@HiltViewModel
class PlayerViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    savedStateHandle: SavedStateHandle,
    private val playerRepository: PlayerRepository,
    bassPlayer: BassPlayer
) : ViewModel() {
    // Player(true) is the one that starts the music for the trip
    private val isForceNavigation = savedStateHandle.toRoute<PlayerRoute>().isForceNavigation

    private val uiStateInt = MutableStateFlow<UIState>(UIState.Initial)
    val uiState = uiStateInt.asStateFlow()

    // Set once the player is connected and playing, PlayerScreen turns it into a single onPlay call
    private val playbackStartedInt = MutableStateFlow(false)
    val playbackStarted = playbackStartedInt.asStateFlow()

    // Why the player has nothing to play (no song can be opened), null when all is well. The text is the player's own,
    // the one the car display shows too. PlayerScreen shows it
    private val playbackErrorInt = MutableStateFlow<String?>(null)
    val playbackError = playbackErrorInt.asStateFlow()

    private fun messageOf(error: PlaybackException?): String? = error?.let {
        it.message?.takeIf { message -> message.isNotBlank() } ?: context.getString(R.string.player_error_cannot_play)
    }

    var trackCurrentMediaId = mutableLongStateOf(0L)
    var trackTitle = mutableStateOf("")
    var trackDuration = mutableLongStateOf(0L)
    var trackProgress = mutableFloatStateOf(0F)
    var trackCurrentPosition = mutableLongStateOf(0L)

    // Shuffle as the player reports it; the button follows this, not its own taps
    var shuffleEnabled = mutableStateOf(false)

    val playerPlaylist = playerRepository.playlist

    // Codec and bitrate of the playing song, straight from the player (same process)
    val trackInfo: StateFlow<TrackInfo?> = bassPlayer.trackInfo

    private var job: Job? = null

    // Kept in the ViewModel so coming back from the settings screen reuses the running player
    // instead of building a new one (which would reshuffle and trigger the auto navigation again)
    var player by mutableStateOf<Player?>(null)
        private set
    private var isStarting = false
    private var controllerFuture: ListenableFuture<MediaController>? = null

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if ((mediaItem != null) && (mediaItem.mediaId != null) && (mediaItem.mediaId.isNotEmpty())) {
                trackCurrentMediaId.longValue = mediaItem.mediaId.toLong()
            }
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            trackDuration.longValue = if (mediaMetadata.durationMs != null) mediaMetadata.durationMs!! else 0
            trackTitle.value = convertCharset(mediaMetadata)
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            shuffleEnabled.value = shuffleModeEnabled
        }

        // Also null again once a later try finds a readable song
        override fun onPlayerErrorChanged(error: PlaybackException?) {
            playbackErrorInt.value = messageOf(error)
        }

        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_BUFFERING -> {
                }
                Player.STATE_READY -> {
                    uiStateInt.value = UIState.Ready
                }
                Player.STATE_ENDED -> {
                    uiStateInt.value = UIState.Ready
                }
                Player.STATE_IDLE -> {
                    uiStateInt.value = UIState.Ready
                }
            }
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            stopProgressUpdate()
            if (isPlaying) {
                job = viewModelScope.launch {
                    while (true) {
                        updateProgress()
                        delay(500)
                    }
                }
            }
        }
    }

    fun onStart() {
        if (isStarting) return
        isStarting = true
        viewModelScope.launch {
            val mediaItems = playerPlaylist.first().map { toMediaItem(it) }
            val controller = player
            if (controller == null) {
                setupPlayer(mediaItems)
            } else {
                // Shown again (e.g. back from the player settings): the queue follows the playlist table without a
                // reshuffle (songs taken off the blacklist or synced are appended), and play/pause stays as it was
                syncPlaylist(controller, mediaItems, connected = false)
                isStarting = false
            }
        }
    }

    // The stored loudness lets the player apply the normalisation gain from the first second of the song.
    // The uri is also put in the request metadata, which always reaches the controller, so the playing song can be
    // found by its file when the rows were replaced (SessionUpdate.Replace)
    private fun toMediaItem(song: Song): MediaItem {
        val extras = Bundle().apply {
            song.loudness?.let { putDouble(BassPlayer.EXTRA_LOUDNESS, it) }
            song.peak?.let { putDouble(BassPlayer.EXTRA_PEAK, it) }
        }
        // A file without tags is stored with its file name as the title: read the artist and title out of the name
        val shown = com.smsoft.carnavigationhelper.data.database.TrackNames.resolve(song.title, song.artist, song.fileName)
        return MediaItem.Builder()
            .setMediaId(song.id.toString())
            .setUri(song.contentUri)
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(song.contentUri.toUri()).build())
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setDisplayTitle(song.fileName)
                    .setArtist(shown.artist)
                    .setTitle(shown.title)
                    .setDurationMs(song.duration)
                    .setExtras(extras)
                    .build()
            )
            .build()
    }

    private fun uriOf(item: MediaItem): String? =
        (item.localConfiguration?.uri ?: item.requestMetadata.mediaUri)?.toString()

    private fun setupPlayer(items: List<MediaItem>) {
        val sessionToken = SessionToken(context, ComponentName(context, AudioPlaybackService::class.java))
        val future = MediaController.Builder(context, sessionToken).buildAsync()
        controllerFuture = future
        future.addListener({
            try {
                val controller = future.get()
                controller.addListener(playerListener)
                // The error may be there already: the listener only hears about changes
                playbackErrorInt.value = messageOf(controller.playerError)
                shuffleEnabled.value = controller.shuffleModeEnabled
                player = controller
                syncPlaylist(controller, items, connected = true)
                watchRescan(controller)
                playbackStartedInt.value = true
            } catch (_: ExecutionException) {
                // No music, but the auto navigation must still go on
                playbackStartedInt.value = true
            } catch (_: CancellationException) {
            } finally {
                isStarting = false
            }
        }, MoreExecutors.directExecutor())
    }

    // The session outlives this ViewModel (e.g. the player is opened again from the music icon while music plays).
    // Only a ViewModel that has just connected (connected = true) sets a new shuffled playlist and starts it: when the
    // session has none, or for Player(true) when the music is paused or over (e.g. paused at the end of the last
    // trip). In every other case, a rescan or a sync included, the queue only follows the playlist table and
    // play/pause is left as it is, so the music never starts or jumps to another song by itself
    private fun syncPlaylist(controller: Player, items: List<MediaItem>, connected: Boolean) {
        if (connected && (controller.mediaItemCount == 0 || (isForceNavigation && !controller.playWhenReady))) {
            controller.setMediaItems(items.shuffled(Random(System.currentTimeMillis())))
            controller.prepare()
            controller.playWhenReady = true
            return
        }
        followPlaylist(controller, items)
        // No callback fires for the item that is already playing, so show it directly
        playerListener.onMediaItemTransition(controller.currentMediaItem, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
        playerListener.onMediaMetadataChanged(controller.mediaMetadata)
        playerListener.onIsPlayingChanged(controller.isPlaying)
        updateProgress()
        uiStateInt.value = UIState.Ready
    }

    // Brings the queue in line with the playable songs of the table (SessionUpdate), keeping the playing song
    private fun followPlaylist(controller: Player, items: List<MediaItem>) {
        val sessionIds = (0 until controller.mediaItemCount).map { controller.getMediaItemAt(it).mediaId }
        val update = SessionUpdate.plan(
            sessionIds = sessionIds,
            currentIndex = if (sessionIds.isEmpty()) -1 else controller.currentMediaItemIndex,
            currentUri = controller.currentMediaItem?.let { uriOf(it) },
            stored = items.map { it.mediaId to uriOf(it) },
        )
        when (update) {
            SessionUpdate.None -> {}
            is SessionUpdate.Replace -> {
                val shuffled = items.shuffled(Random(System.currentTimeMillis()))
                val playing = shuffled.firstOrNull { it.mediaId == update.startId }
                if (playing != null) {
                    // The playing song goes on at its position, now under its new id
                    controller.setMediaItems(listOf(playing) + (shuffled - playing), 0, controller.currentPosition)
                } else {
                    controller.setMediaItems(shuffled)
                }
                controller.prepare()
            }
            is SessionUpdate.Patch -> {
                SessionUpdate.ranges(update.removeIndices).forEach { (from, to) -> controller.removeMediaItems(from, to) }
                val addIds = update.addIds.toSet()
                val added = items.filter { it.mediaId in addIds }
                if (added.isNotEmpty()) {
                    controller.addMediaItems(added.shuffled(Random(System.currentTimeMillis())))
                }
            }
        }
    }

    // A rescan goes on after Back from the player settings and may end while this screen is shown. Rows of files
    // that are still there keep their ids (PlayerPlaylistDao.replaceAll), but a scan of another folder brings new ids
    // only: a session that has none of them follows right away (as onStart would), otherwise dislike, Next and the
    // measurements would use ids that no longer exist. Play/pause stays as it was
    private fun watchRescan(controller: Player) {
        viewModelScope.launch {
            playerPlaylist.collect { songs ->
                val ids = songs.mapTo(HashSet()) { it.id.toString() }
                // Stops at the first song of the queue that is in the table (usually the first one asked)
                val count = controller.mediaItemCount
                if (count > 0 && (0 until count).none { controller.getMediaItemAt(it).mediaId in ids }) {
                    syncPlaylist(controller, songs.map { toMediaItem(it) }, connected = false)
                }
            }
        }
    }

    // Hidden and never played again until it is taken off the blacklist (a rescan keeps the flag). Removing the playing song moves on like Next
    fun dislike(song: Song) {
        viewModelScope.launch {
            playerRepository.setBlacklisted(song.id, true)
        }
        player?.let { controller ->
            val index = (0 until controller.mediaItemCount)
                .firstOrNull { controller.getMediaItemAt(it).mediaId == song.id.toString() }
            if (index != null) {
                controller.removeMediaItem(index)
            }
        }
    }

    // The shuffle button. The player keeps the mode (and stores it); the button shows what the player reports back
    fun toggleShuffle() {
        player?.let {
            if (it.isCommandAvailable(Player.COMMAND_SET_SHUFFLE_MODE)) {
                it.shuffleModeEnabled = !it.shuffleModeEnabled
            }
        }
    }

    // A tap on a row of the playlist starts that song, also when the music was paused (through the audio focus, as
    // Play does). The song is looked up in the queue by its id, else by its file, never by its place in the list:
    // the queue has its own order, and a rescan or sync changes ids. The loaded song is not started again
    fun playSong(song: Song) {
        val controller = player ?: return
        var index = queueIndexOf(controller, song)
        if (index < 0) {
            // Not in the queue yet (the table has just changed): bring the queue in line first
            viewModelScope.launch {
                followPlaylist(controller, playerPlaylist.first().map { toMediaItem(it) })
                index = queueIndexOf(controller, song)
                startAt(controller, index, song)
            }
        } else {
            startAt(controller, index, song)
        }
    }

    private fun queueIndexOf(controller: Player, song: Song): Int {
        val queue = (0 until controller.mediaItemCount).map {
            val item = controller.getMediaItemAt(it)
            item.mediaId to uriOf(item)
        }
        return com.smsoft.carnavigationhelper.nav.PlayerLayout.queueIndexOf(queue, song.id.toString(), song.contentUri)
    }

    private fun startAt(controller: Player, index: Int, song: Song) {
        val tap = com.smsoft.carnavigationhelper.nav.PlayerLayout.rowTap(
            index, controller.currentMediaItemIndex, controller.playWhenReady,
        )
        when (tap) {
            com.smsoft.carnavigationhelper.nav.PlayerLayout.RowTap.NOTHING -> return
            com.smsoft.carnavigationhelper.nav.PlayerLayout.RowTap.PLAY -> controller.play()
            com.smsoft.carnavigationhelper.nav.PlayerLayout.RowTap.START_SONG -> {
                if (!controller.isCommandAvailable(Player.COMMAND_SEEK_TO_MEDIA_ITEM)) return
                // The row is highlighted at once; the player confirms it with its item transition
                trackCurrentMediaId.longValue = song.id
                controller.seekToDefaultPosition(index)
                if (!controller.playWhenReady) controller.play()
                confirmCurrent(controller)
            }
        }
    }

    // Should the player not have changed the song after all, the highlight goes back to the one it has
    private fun confirmCurrent(controller: Player) {
        viewModelScope.launch {
            delay(1500)
            controller.currentMediaItem?.mediaId?.toLongOrNull()?.let { trackCurrentMediaId.longValue = it }
        }
    }

    // The progress bar was dragged to another place of the playing song
    fun seekTo(positionMs: Long) {
        player?.let {
            if (it.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) {
                it.seekTo(positionMs)
                updateProgress()
            }
        }
    }

    private fun updateProgress() {
        player?.let {
            trackProgress.floatValue = if (it.currentPosition > 0 && it.duration > 0) (it.currentPosition.toFloat() / it.duration) else 0F
            trackCurrentPosition.longValue = it.currentPosition
        }
    }

    private fun convertCharset(metaData: MediaMetadata): String {
        var value: CharSequence = metaData.displayTitle ?: ""
        if (!metaData.artist.isNullOrEmpty() && !metaData.title.isNullOrEmpty()) {
            value = "${metaData.artist} - ${metaData.title}"
        }
        return Html.fromHtml(value.toString(), HtmlCompat.FROM_HTML_MODE_LEGACY).toString()
    }

    private fun stopProgressUpdate() {
        job?.cancel()
    }

    override fun onCleared() {
        // The progress loop stops with viewModelScope. Releasing the controller only unbinds from the service,
        // the music keeps playing there and the next player screen connects again
        controllerFuture?.let { MediaController.releaseFuture(it) }
        super.onCleared()
    }
}

sealed class UIState {
    data object Initial : UIState()
    data object Ready : UIState()
}
