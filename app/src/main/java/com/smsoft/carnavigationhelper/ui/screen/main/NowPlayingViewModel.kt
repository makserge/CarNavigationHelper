package com.smsoft.carnavigationhelper.ui.screen.main

import android.content.ComponentName
import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.text.Html
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.net.toUri
import androidx.core.text.HtmlCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.smsoft.carnavigationhelper.nav.NowPlayingLogic
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import com.smsoft.carnavigationhelper.service.AudioPlaybackService
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** What the informer shows. No position: nothing here changes while a song plays. */
data class NowPlayingUi(
    val title: String = "",
    val artist: String = "",
    val cover: ImageBitmap? = null,
) {
    val loaded: Boolean get() = title.isNotEmpty()
}

/**
 * Read-only view of the music session for the informer over the map (own controller: the music keeps playing in the
 * service, the player screen has its own). It only reports the loaded song, it never changes the queue or play state.
 */
@HiltViewModel
class NowPlayingViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    preferences: UserPreferencesRepository,
) : ViewModel() {
    val enabled: Flow<Boolean> = preferences.showNowPlayingFlow

    private val stateInt = MutableStateFlow(NowPlayingUi())
    val state: StateFlow<NowPlayingUi> = stateInt.asStateFlow()

    private var controller: MediaController? = null
    private val future: ListenableFuture<MediaController>
    private var coverJob: Job? = null
    private var coverUri: String? = null

    private val listener = object : Player.Listener {
        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) = refresh()
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = refresh()
        override fun onTimelineChanged(timeline: Timeline, reason: Int) = refresh()
    }

    init {
        val token = SessionToken(context, ComponentName(context, AudioPlaybackService::class.java))
        future = MediaController.Builder(context, token)
            .setListener(object : MediaController.Listener {
                // The service went away (for example after its foreground timeout): no stale song on the map
                override fun onDisconnected(controller: MediaController) {
                    this@NowPlayingViewModel.controller = null
                    coverJob?.cancel()
                    coverUri = null
                    stateInt.value = NowPlayingUi()
                }
            })
            .buildAsync()
        future.addListener({
            try {
                val c = future.get()
                c.addListener(listener)
                controller = c
                refresh()
            } catch (_: Exception) {
                // No session: the informer stays hidden
            }
        }, MoreExecutors.directExecutor())
    }

    private fun decode(text: CharSequence?): String =
        if (text.isNullOrEmpty()) "" else Html.fromHtml(text.toString(), HtmlCompat.FROM_HTML_MODE_LEGACY).toString().trim()

    private fun refresh() {
        val c = controller ?: return
        val item = c.currentMediaItem
        if (c.mediaItemCount == 0 || item == null) {
            stateInt.value = NowPlayingUi()
            coverUri = null
            return
        }
        val md = c.mediaMetadata
        val artistRaw = decode(md.artist)
        val title = NowPlayingLogic.titleLine(decode(md.title), artistRaw, decode(md.displayTitle))
        val artist = NowPlayingLogic.artistLine(title, artistRaw)
        // The file of the song: the cover is its embedded picture. PlayerViewModel puts the uri into the request metadata
        // too, which survives the way through the session when the local configuration does not
        val uri = (item.localConfiguration?.uri ?: item.requestMetadata.mediaUri)?.toString()
        // Artwork the item already carries (bytes or a picture uri) is used before reading the file
        val artworkData = md.artworkData
        val artworkUri = md.artworkUri?.toString()
        val coverKey = uri ?: artworkUri
        val keepCover = if (coverKey == coverUri) stateInt.value.cover else null
        val next = NowPlayingUi(title, artist, keepCover)
        if (next != stateInt.value) stateInt.value = next
        if (coverKey != null && coverKey != coverUri) {
            coverUri = coverKey
            coverJob?.cancel()
            coverJob = viewModelScope.launch {
                val bitmap = withContext(Dispatchers.IO) { loadCover(artworkData, artworkUri, uri) }
                if (coverUri == coverKey) stateInt.value = stateInt.value.copy(cover = bitmap)
            }
        }
    }

    // The cover as a thumbnail: artwork bytes of the item, else its artwork picture uri, else the picture embedded in
    // the song file; null when there is none or it can not be read
    private fun loadCover(artworkData: ByteArray?, artworkUri: String?, songUri: String?): ImageBitmap? {
        if (artworkData != null) thumbnail(artworkData)?.let { return it }
        if (artworkUri != null) {
            try {
                context.contentResolver.openInputStream(artworkUri.toUri())?.use { it.readBytes() }
                    ?.let { thumbnail(it) }?.let { return it }
            } catch (_: Exception) {
            }
        }
        if (songUri == null) return null
        return try {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, songUri.toUri())
                retriever.embeddedPicture?.let { thumbnail(it) }
            } finally {
                retriever.release()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun thumbnail(bytes: ByteArray): ImageBitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 160) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
    } catch (_: Exception) {
        null
    }

    override fun onCleared() {
        // Only unbinds from the service, the music goes on
        MediaController.releaseFuture(future)
        super.onCleared()
    }
}
