package com.un4seen.bass

import android.media.AudioManager
import android.view.KeyEvent
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import java.io.FileNotFoundException

// Why a song could not be opened. Most telling first: when no song can be played, the most telling reason of the
// tried songs is the one reported (a lost folder grant beats a single corrupt file)
enum class OpenFailure(val errorCode: Int) {
    // The folder grant is gone, e.g. after a restore from backup
    NO_PERMISSION(PlaybackException.ERROR_CODE_IO_NO_PERMISSION),
    // The file is gone: deleted, renamed or the SD card removed
    NOT_FOUND(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND),
    // Any other trouble with opening the file
    IO(PlaybackException.ERROR_CODE_IO_UNSPECIFIED),
    // The file opens, but BASS can not decode it
    UNPLAYABLE(PlaybackException.ERROR_CODE_DECODING_FAILED),
}

// The result of opening one song: a BASS stream handle, or (handle 0) why there is none
data class OpenAttempt(val handle: Int, val failure: OpenFailure? = null)

// The result of looking for a readable song in the queue
sealed interface OpenScan {
    // The song at index is open
    data class Opened(val index: Int, val handle: Int) : OpenScan

    // None of the tried songs opened. nextIndex is where the next attempt starts. reachedEnd tells that the last song
    // tried is the last of the queue: for the auto-advance that is the normal end of the queue, not an error
    data class NothingPlayable(
        val tried: Int,
        val nextIndex: Int,
        val failure: OpenFailure,
        val reachedEnd: Boolean = false,
    ) : OpenScan
}

// What follows a change of the loaded song
enum class ItemChangeStart {
    // Nothing to start: no stream, or the start waits for the audio focus (a call, the assistant)
    NOTHING,
    // The music was playing, so the audio focus is held: just play the new stream
    CONTINUE,
    // The music was paused and a skip starts it again, which needs the audio focus
    START,
}

// What the answer of AudioManager.requestAudioFocus means for the stream that is about to start
enum class FocusAnswer {
    PLAY,
    // Delayed (e.g. during a call): the stream starts when the focus comes back
    WAIT_FOR_FOCUS,
    // Refused: no music without the focus
    STAY_PAUSED,
}

// What to do with the new stream after the queue was replaced: seekToMs = null means from its start
data class ReplacePlan(val seekToMs: Long?, val play: Boolean)

// Pure decisions of the player, kept apart so they can be unit-tested without BASS or Android
object PlaybackRules {
    // Whether another app's duck still applies after the player gave its own focus back: no (no AUDIOFOCUS_GAIN follows
    // an abandon, so the flag would stay set until the next prompt ended)
    @Suppress("UNUSED_PARAMETER")
    fun duckAfterAbandon(duckBefore: Boolean): Boolean = false

    // The duration the timeline shows for a queue item (ms, null = unknown). The stored one (the tag, read at the scan)
    // for every item, whether it is loaded or not: a duration that changed when an item became the loaded one made two
    // timeline changes per song change, and with a big queue each one pushes the whole queue to the platform session.
    // Only a song with no stored duration shows the one of its stream, and only while it is loaded
    fun itemDurationMs(storedMs: Long, streamMs: Long?, isCurrent: Boolean): Long? = when {
        storedMs > 0 -> storedMs
        isCurrent && streamMs != null && streamMs > 0 -> streamMs
        else -> null
    }

    // One attempt opens at most this many songs in a row, on the main thread. A failed open costs one binder call to
    // the documents provider plus a BASS probe, which we estimate at 1 to 25 ms even on a slow SD card. So 20 songs
    // keep the main thread busy for half a second at worst, far below the 5 s after which Android reports the app as
    // not responding (the old loop went through the whole queue, thousands of songs). The queue is shuffled, so 20
    // unreadable songs in a row mean that (nearly) the whole library is unreadable (folder grant lost, card removed)
    // and little is lost by stopping there: the next attempt goes on with the following 20, see scan
    const val MAX_OPEN_ATTEMPTS = 20

    fun openFailureOf(e: Exception): OpenFailure = when (e) {
        is SecurityException -> OpenFailure.NO_PERMISSION
        is FileNotFoundException -> OpenFailure.NOT_FOUND
        else -> OpenFailure.IO
    }

    // Opens the first readable song at or after startIndex, but tries at most MAX_OPEN_ATTEMPTS songs. tryOpen(index)
    // opens the song at index. When none opens, nextIndex is where the next attempt (Play, prepare, Previous) starts:
    // the song after the last one tried, or the start of the queue when that was its end. So repeated attempts move
    // through the whole queue, and a queue whose tail is gone is not left behind
    fun scan(startIndex: Int, queueSize: Int, tryOpen: (Int) -> OpenAttempt): OpenScan {
        if (queueSize <= 0) return OpenScan.NothingPlayable(tried = 0, nextIndex = 0, failure = OpenFailure.UNPLAYABLE)
        val first = startIndex.coerceIn(0, queueSize - 1)
        val last = minOf(first + MAX_OPEN_ATTEMPTS, queueSize) - 1
        var mostTelling: OpenFailure? = null
        for (index in first..last) {
            val attempt = tryOpen(index)
            if (attempt.handle != 0) return OpenScan.Opened(index, attempt.handle)
            val failure = attempt.failure ?: OpenFailure.UNPLAYABLE
            val best = mostTelling
            if (best == null || failure < best) mostTelling = failure
        }
        return OpenScan.NothingPlayable(
            tried = last - first + 1,
            nextIndex = if (last + 1 < queueSize) last + 1 else 0,
            failure = mostTelling ?: OpenFailure.UNPLAYABLE,
            reachedEnd = last == queueSize - 1,
        )
    }

    // The queue indices whose loudness is measured, in this order: the loaded song, then what plays after it. With
    // shuffle that is the next song of the play order (shuffleNextIndex, null at its end), else the next `ahead` songs
    // of the queue
    fun measureOrder(currentIndex: Int, queueSize: Int, shuffle: Boolean, shuffleNextIndex: Int?, ahead: Int): List<Int> {
        if (currentIndex !in 0 until queueSize) return emptyList()
        if (shuffle) {
            val next = shuffleNextIndex?.takeIf { it in 0 until queueSize && it != currentIndex }
            return listOfNotNull(currentIndex, next)
        }
        return (currentIndex..minOf(currentIndex + ahead.coerceAtLeast(0), queueSize - 1)).toList()
    }

    // Play and prepare try the queue again when no stream is open although there are songs: the last attempt found no
    // readable song, which may be readable by now (folder picked again, card back). Without this the player stays
    // dead, because nothing else ever loads a song again
    fun shouldReload(hasStream: Boolean, queueSize: Int): Boolean = !hasStream && queueSize > 0

    // Play after the queue has ended: the song after the last one played (songs were added meanwhile), else the first one.
    // Without this Play repeated only the last song
    fun restartIndex(currentIndex: Int, queueSize: Int): Int = if (currentIndex + 1 in 0 until queueSize) currentIndex + 1 else 0

    // A skip (Next, Previous) starts the music even when it was paused. Music that was playing just goes on: the focus
    // is held, and asking for it again would take it back from a navigation prompt that ducks the music
    fun startAfterItemChange(wasPlaying: Boolean, waitsForFocus: Boolean, hasStream: Boolean): ItemChangeStart = when {
        !hasStream -> ItemChangeStart.NOTHING
        wasPlaying -> ItemChangeStart.CONTINUE
        waitsForFocus -> ItemChangeStart.NOTHING
        else -> ItemChangeStart.START
    }

    // The queue was replaced (a rescan, another folder). The playing state is kept in every case: the song that is still
    // in the new queue (same id) goes on at its position, a new current song starts at its beginning, but only when
    // the music was playing. startPositionMs is C.TIME_UNSET when the caller gave none: the old position is used then
    // A sync may delete and re-insert the playing file, which gives it a new id: the same file (same uri) is the same song
    fun planReplace(
        oldId: String?,
        newId: String?,
        wasPlaying: Boolean,
        oldPositionMs: Long,
        startPositionMs: Long,
        oldUri: String? = null,
        newUri: String? = null,
    ): ReplacePlan {
        if (newId == null) return ReplacePlan(null, false)
        val sameSong = oldId == newId || (oldUri != null && oldUri == newUri)
        if (!sameSong) return ReplacePlan(null, wasPlaying)
        val position = if (startPositionMs == C.TIME_UNSET) oldPositionMs else startPositionMs
        return ReplacePlan(position.coerceAtLeast(0L), wasPlaying)
    }

    // The volume of a stream that was just created (and after a focus gain): the user volume, lowered while a
    // navigation prompt or similar ducks the music. levelPercent is the setting "Music level during
    // announcements" (default 20 %: the music drops to 20 % of its current level)
    fun targetVolume(
        userVolume: Float,
        ducked: Boolean,
        levelPercent: Int = com.smsoft.carnavigationhelper.nav.MusicDuck.DEFAULT_PERCENT,
    ): Float =
        if (ducked) userVolume * com.smsoft.carnavigationhelper.nav.MusicDuck.factor(levelPercent) else userVolume

    // What Android and Media3 duck to by default (20 % of the level). Kept as the default of targetVolume only
    const val DUCK_FACTOR = 0.2f

    // A focus loss of the app's own announcement only lowers the music: a transient loss (it is not a call or the
    // assistant then) is turned into a duck instead of a pause. That holds while an own prompt is spoken and for
    // OWN_PROMPT_WINDOW_MS after one started or ended (msSinceOwnPrompt): the box or the car may react late to it
    fun focusLossDucksOnly(focusChange: Int, ownAnnouncementActive: Boolean, msSinceOwnPrompt: Long = Long.MAX_VALUE): Boolean =
        focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ||
            (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT &&
                (ownAnnouncementActive || msSinceOwnPrompt in 0..OWN_PROMPT_WINDOW_MS))

    // How long after an own prompt started or ended a transient focus loss is still taken for its echo
    const val OWN_PROMPT_WINDOW_MS = 1500L

    // How long the "focus refused" message stays. While an error is set the media notification and its Play button are
    // hidden, so the message must go away soon for the user to resume from the notification
    const val FOCUS_ERROR_SHOWN_MS = 10_000L

    // The end of a stream is reported from the BASS thread and handled later on the main looper. When another stream is
    // current by then (Next, a dislike, a queue change), the report is stale and must not advance again
    fun isStaleEnd(endedHandle: Int, currentHandle: Int): Boolean = endedHandle == 0 || endedHandle != currentHandle

    // A play/pause key of a headset or remote is a plain toggle. Media3 would otherwise turn a quick second press into
    // Next, which here also blacklists the song
    fun isToggleKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_HEADSETHOOK || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE

    fun focusAnswer(requestResult: Int): FocusAnswer = when (requestResult) {
        AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> FocusAnswer.PLAY
        AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> FocusAnswer.WAIT_FOR_FOCUS
        else -> FocusAnswer.STAY_PAUSED
    }

    // The player error that tells the user why Play did nothing: only a refused focus has one. Null for the others
    fun focusErrorCode(answer: FocusAnswer): Int? =
        if (answer == FocusAnswer.STAY_PAUSED) PlaybackException.ERROR_CODE_UNSPECIFIED else null
}

// Keeps something registered exactly while it is needed. Registering a receiver twice would deliver every
// broadcast twice, and unregistering one that is not registered throws
class RegistrationGuard(
    private val register: () -> Unit,
    private val unregister: () -> Unit,
) {
    var isRegistered = false
        private set

    fun update(needed: Boolean) {
        if (needed == isRegistered) return
        if (needed) {
            register()
            isRegistered = true
        } else {
            // Not registered any more even if unregistering fails
            isRegistered = false
            unregister()
        }
    }
}
