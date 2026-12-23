package com.un4seen.bass

import android.media.AudioManager
import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException

class PlaybackRulesTest {

    // A queue whose songs at the readable indices open (handle 100 + index); the others fail with the given reason.
    // Records every index that was tried
    private class FakeQueue(private val readable: Set<Int> = emptySet(), private val failure: OpenFailure? = OpenFailure.NOT_FOUND) {
        val tried = mutableListOf<Int>()

        fun tryOpen(index: Int): OpenAttempt {
            tried.add(index)
            return if (index in readable) OpenAttempt(100 + index) else OpenAttempt(0, failure)
        }
    }

    // ---- PLAYER-3: an unreadable queue must not block the main thread or leave a dead player

    @Test
    fun readableSongOpensAtOnce() {
        val queue = FakeQueue(setOf(3))
        assertEquals(OpenScan.Opened(index = 3, handle = 103), PlaybackRules.scan(3, 10, queue::tryOpen))
        assertEquals(listOf(3), queue.tried)
    }

    @Test
    fun unreadableSongsAreSkippedToTheNextReadableOne() {
        val queue = FakeQueue(setOf(5, 6))
        assertEquals(OpenScan.Opened(index = 5, handle = 105), PlaybackRules.scan(2, 10, queue::tryOpen))
        assertEquals(listOf(2, 3, 4, 5), queue.tried)
    }

    @Test
    fun oneAttemptTriesOnlyTheLimitOfSongs() {
        // The old loop went through all 1000 songs on the main thread
        val queue = FakeQueue()
        val scan = PlaybackRules.scan(0, 1000, queue::tryOpen)

        assertEquals(PlaybackRules.MAX_OPEN_ATTEMPTS, queue.tried.size)
        assertEquals((0 until PlaybackRules.MAX_OPEN_ATTEMPTS).toList(), queue.tried)
        assertEquals(
            OpenScan.NothingPlayable(
                tried = PlaybackRules.MAX_OPEN_ATTEMPTS,
                nextIndex = PlaybackRules.MAX_OPEN_ATTEMPTS,
                failure = OpenFailure.NOT_FOUND,
                reachedEnd = false
            ),
            scan
        )
        // Stays a short run of work for the main thread
        assertTrue(PlaybackRules.MAX_OPEN_ATTEMPTS in 1..50)
    }

    @Test
    fun aSongBeyondTheLimitIsFoundByTheNextAttempt() {
        // Play after a failed attempt starts at nextIndex, so the queue is worked through and no part is left behind
        val queue = FakeQueue(setOf(25))
        val first = PlaybackRules.scan(0, 1000, queue::tryOpen) as OpenScan.NothingPlayable
        assertEquals(20, first.nextIndex)

        val second = PlaybackRules.scan(first.nextIndex, 1000, queue::tryOpen)
        assertEquals(OpenScan.Opened(index = 25, handle = 125), second)
    }

    @Test
    fun theEndOfTheQueueIsNotCrossedButTheNextAttemptStartsAtTheTop() {
        val queue = FakeQueue(setOf(1))
        val first = PlaybackRules.scan(3, 5, queue::tryOpen)
        assertEquals(listOf(3, 4), queue.tried)
        assertEquals(OpenScan.NothingPlayable(tried = 2, nextIndex = 0, failure = OpenFailure.NOT_FOUND, reachedEnd = true), first)

        // The song before the start of the first attempt is found by the next one
        val second = PlaybackRules.scan((first as OpenScan.NothingPlayable).nextIndex, 5, queue::tryOpen)
        assertEquals(OpenScan.Opened(index = 1, handle = 101), second)
    }

    @Test
    fun aShortQueueIsTriedCompletelyAndStartsOverAtTheTop() {
        val queue = FakeQueue()
        assertEquals(
            OpenScan.NothingPlayable(tried = 5, nextIndex = 0, failure = OpenFailure.NOT_FOUND, reachedEnd = true),
            PlaybackRules.scan(0, 5, queue::tryOpen)
        )
        assertEquals(listOf(0, 1, 2, 3, 4), queue.tried)
    }

    @Test
    fun theMostTellingFailureOfTheTriedSongsIsReported() {
        val reasons = listOf(OpenFailure.UNPLAYABLE, OpenFailure.NOT_FOUND, OpenFailure.NO_PERMISSION, OpenFailure.IO)
        val scan = PlaybackRules.scan(0, 4) { index -> OpenAttempt(0, reasons[index]) }
        assertEquals(OpenFailure.NO_PERMISSION, (scan as OpenScan.NothingPlayable).failure)

        val withoutPermission = PlaybackRules.scan(0, 2) { index -> OpenAttempt(0, reasons[index]) }
        assertEquals(OpenFailure.NOT_FOUND, (withoutPermission as OpenScan.NothingPlayable).failure)

        // A failure without a reason counts as a song that can not be decoded
        val unknown = PlaybackRules.scan(0, 2, FakeQueue(failure = null)::tryOpen)
        assertEquals(OpenFailure.UNPLAYABLE, (unknown as OpenScan.NothingPlayable).failure)
    }

    @Test
    fun theLastSongOfTheQueueIsReportedAsTheEnd() {
        val tail = PlaybackRules.scan(2, 3, FakeQueue()::tryOpen) as OpenScan.NothingPlayable
        assertTrue(tail.reachedEnd)
        assertEquals(0, tail.nextIndex)

        // The unreadable tail of a long queue: only the last song is tried, and it is the end
        val longTail = FakeQueue()
        val last = PlaybackRules.scan(499, 500, longTail::tryOpen) as OpenScan.NothingPlayable
        assertEquals(listOf(499), longTail.tried)
        assertTrue(last.reachedEnd)
    }

    @Test
    fun aScanThatStopsInTheMiddleOfTheQueueIsNotTheEnd() {
        val scan = PlaybackRules.scan(0, 100, FakeQueue()::tryOpen) as OpenScan.NothingPlayable
        assertFalse(scan.reachedEnd)
        assertEquals(20, scan.nextIndex)
    }

    @Test
    fun aShortQueueThatIsTriedCompletelyReachesTheEnd() {
        val scan = PlaybackRules.scan(0, 3, FakeQueue()::tryOpen) as OpenScan.NothingPlayable
        assertTrue(scan.reachedEnd)
        assertEquals(3, scan.tried)
    }

    @Test
    fun aReadableSongInTheQueueOpensWhateverTheEnd() {
        assertEquals(OpenScan.Opened(index = 1, handle = 101), PlaybackRules.scan(0, 3, FakeQueue(setOf(1))::tryOpen))
    }

    @Test
    fun emptyQueueHasNothingToOpen() {
        val queue = FakeQueue(setOf(0))
        assertEquals(
            OpenScan.NothingPlayable(tried = 0, nextIndex = 0, failure = OpenFailure.UNPLAYABLE, reachedEnd = false),
            PlaybackRules.scan(0, 0, queue::tryOpen)
        )
        assertTrue(queue.tried.isEmpty())
    }

    @Test
    fun startIndexStaysInsideTheQueue() {
        val queue = FakeQueue()
        PlaybackRules.scan(99, 3, queue::tryOpen)
        assertEquals(listOf(2), queue.tried)
        queue.tried.clear()
        PlaybackRules.scan(-1, 3, queue::tryOpen)
        assertEquals(listOf(0, 1, 2), queue.tried)
    }

    @Test
    fun exceptionsOfOpeningAFileTellWhatToDoAboutIt() {
        assertEquals(OpenFailure.NO_PERMISSION, PlaybackRules.openFailureOf(SecurityException("grant lost")))
        assertEquals(OpenFailure.NOT_FOUND, PlaybackRules.openFailureOf(FileNotFoundException("gone")))
        assertEquals(OpenFailure.IO, PlaybackRules.openFailureOf(IOException("disk")))
        assertEquals(OpenFailure.IO, PlaybackRules.openFailureOf(NullPointerException()))
    }

    @Test
    fun failuresBecomeThePlayerErrorTheScreenShows() {
        assertEquals(PlaybackException.ERROR_CODE_IO_NO_PERMISSION, OpenFailure.NO_PERMISSION.errorCode)
        assertEquals(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND, OpenFailure.NOT_FOUND.errorCode)
        assertEquals(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, OpenFailure.IO.errorCode)
        assertEquals(PlaybackException.ERROR_CODE_DECODING_FAILED, OpenFailure.UNPLAYABLE.errorCode)
    }

    @Test
    fun playAndPrepareTryAgainWhenThereAreSongsButNoStream() {
        // The old code did nothing here, so the player stayed dead
        assertTrue(PlaybackRules.shouldReload(hasStream = false, queueSize = 1))
        assertTrue(PlaybackRules.shouldReload(hasStream = false, queueSize = 3000))
    }

    @Test
    fun nothingToReloadWithAStreamOrWithoutSongs() {
        assertFalse(PlaybackRules.shouldReload(hasStream = true, queueSize = 10))
        assertFalse(PlaybackRules.shouldReload(hasStream = false, queueSize = 0))
        assertFalse(PlaybackRules.shouldReload(hasStream = true, queueSize = 0))
    }

    // ---- PLAYER-1: every start of the music holds the audio focus

    @Test
    fun musicThatWasPlayingGoesOnWithoutAskingForTheFocusAgain() {
        assertEquals(ItemChangeStart.CONTINUE, PlaybackRules.startAfterItemChange(wasPlaying = true, waitsForFocus = false, hasStream = true))
        assertEquals(ItemChangeStart.CONTINUE, PlaybackRules.startAfterItemChange(wasPlaying = true, waitsForFocus = true, hasStream = true))
    }

    @Test
    fun aSkipStartsPausedMusicThroughTheFocus() {
        // Previous used to start it without any focus
        assertEquals(ItemChangeStart.START, PlaybackRules.startAfterItemChange(wasPlaying = false, waitsForFocus = false, hasStream = true))
    }

    @Test
    fun aSkipDuringACallLeavesTheStartToTheFocusComingBack() {
        assertEquals(ItemChangeStart.NOTHING, PlaybackRules.startAfterItemChange(wasPlaying = false, waitsForFocus = true, hasStream = true))
    }

    @Test
    fun noStreamNothingToStart() {
        for (wasPlaying in listOf(true, false)) {
            for (waits in listOf(true, false)) {
                assertEquals(ItemChangeStart.NOTHING, PlaybackRules.startAfterItemChange(wasPlaying, waits, hasStream = false))
            }
        }
    }

    @Test
    fun theAnswerOfTheFocusRequestDecidesTheStart() {
        assertEquals(FocusAnswer.PLAY, PlaybackRules.focusAnswer(AudioManager.AUDIOFOCUS_REQUEST_GRANTED))
        assertEquals(FocusAnswer.WAIT_FOR_FOCUS, PlaybackRules.focusAnswer(AudioManager.AUDIOFOCUS_REQUEST_DELAYED))
        // Refused: the music stays paused
        assertEquals(FocusAnswer.STAY_PAUSED, PlaybackRules.focusAnswer(AudioManager.AUDIOFOCUS_REQUEST_FAILED))
        assertEquals(FocusAnswer.STAY_PAUSED, PlaybackRules.focusAnswer(42))
    }

    // ---- PLAYER-2: the becoming-noisy receiver exists only while the music plays

    private class Receiver {
        var registrations = 0
        var unregistrations = 0
        val guard = RegistrationGuard({ registrations++ }, { unregistrations++ })
    }

    @Test
    fun receiverIsRegisteredOnceWhilePlaying() {
        val receiver = Receiver()
        receiver.guard.update(true)
        receiver.guard.update(true)
        receiver.guard.update(true)
        assertEquals(1, receiver.registrations)
        assertEquals(0, receiver.unregistrations)
        assertTrue(receiver.guard.isRegistered)
    }

    @Test
    fun receiverIsUnregisteredOnPauseAndNotTwice() {
        val receiver = Receiver()
        receiver.guard.update(true)
        receiver.guard.update(false)
        receiver.guard.update(false)
        assertEquals(1, receiver.registrations)
        assertEquals(1, receiver.unregistrations)
        assertFalse(receiver.guard.isRegistered)
    }

    @Test
    fun nothingToUnregisterBeforeTheFirstPlay() {
        val receiver = Receiver()
        receiver.guard.update(false)
        assertEquals(0, receiver.registrations)
        assertEquals(0, receiver.unregistrations)
    }

    @Test
    fun playPauseAndPlayAgainRegistersAgain() {
        val receiver = Receiver()
        receiver.guard.update(true)
        receiver.guard.update(false)
        receiver.guard.update(true)
        assertEquals(2, receiver.registrations)
        assertEquals(1, receiver.unregistrations)
        assertTrue(receiver.guard.isRegistered)
    }

    @Test
    fun failedRegistrationIsNeverUnregisteredAndIsTriedAgain() {
        var failing = true
        var registrations = 0
        var unregistrations = 0
        val guard = RegistrationGuard(
            register = {
                if (failing) throw IllegalStateException("no")
                registrations++
            },
            unregister = { unregistrations++ },
        )
        try {
            guard.update(true)
            fail("the failure must reach the caller")
        } catch (_: IllegalStateException) {
        }
        assertFalse(guard.isRegistered)
        // Pausing now must not unregister a receiver that was never registered (that would throw)
        guard.update(false)
        assertEquals(0, unregistrations)

        failing = false
        guard.update(true)
        assertEquals(1, registrations)
        assertTrue(guard.isRegistered)
    }

    @Test
    fun failedUnregistrationDoesNotLeaveTheGuardStuck() {
        var unregistrations = 0
        var registrations = 0
        val guard = RegistrationGuard(
            register = { registrations++ },
            unregister = {
                unregistrations++
                throw IllegalArgumentException("not registered")
            },
        )
        guard.update(true)
        try {
            guard.update(false)
            fail("the failure must reach the caller")
        } catch (_: IllegalArgumentException) {
        }
        assertFalse(guard.isRegistered)
        guard.update(false)
        assertEquals(1, unregistrations)
        guard.update(true)
        assertEquals(2, registrations)
    }

    @Test
    fun aDuckIsClearedWhenTheFocusIsGivenBack() {
        // No AUDIOFOCUS_GAIN follows an abandon: the flag must not stay set until the next prompt ends
        assertFalse(PlaybackRules.duckAfterAbandon(true))
        assertFalse(PlaybackRules.duckAfterAbandon(false))
    }

    // ---- Which songs are measured ahead

    @Test
    fun withoutShuffleTheLoadedSongAndTheNextOnesOfTheQueueAreMeasured() {
        assertEquals(listOf(5, 6, 7, 8), PlaybackRules.measureOrder(5, 100, shuffle = false, shuffleNextIndex = null, ahead = 3))
        // The shuffle index means nothing without shuffle
        assertEquals(listOf(5, 6, 7, 8), PlaybackRules.measureOrder(5, 100, shuffle = false, shuffleNextIndex = 42, ahead = 3))
        assertEquals(listOf(98, 99), PlaybackRules.measureOrder(98, 100, shuffle = false, shuffleNextIndex = null, ahead = 3))
        assertEquals(listOf(99), PlaybackRules.measureOrder(99, 100, shuffle = false, shuffleNextIndex = null, ahead = 3))
    }

    @Test
    fun withShuffleTheSongThatReallyPlaysNextComesRightAfterTheLoadedOne() {
        assertEquals(listOf(5, 42), PlaybackRules.measureOrder(5, 100, shuffle = true, shuffleNextIndex = 42, ahead = 3))
        assertEquals(listOf(5, 0), PlaybackRules.measureOrder(5, 100, shuffle = true, shuffleNextIndex = 0, ahead = 3))
        // The end of the play order, or an index that is not in the queue
        assertEquals(listOf(5), PlaybackRules.measureOrder(5, 100, shuffle = true, shuffleNextIndex = null, ahead = 3))
        assertEquals(listOf(5), PlaybackRules.measureOrder(5, 100, shuffle = true, shuffleNextIndex = 100, ahead = 3))
        assertEquals(listOf(5), PlaybackRules.measureOrder(5, 100, shuffle = true, shuffleNextIndex = 5, ahead = 3))
    }

    @Test
    fun nothingIsMeasuredWithoutALoadedSong() {
        assertEquals(emptyList<Int>(), PlaybackRules.measureOrder(0, 0, shuffle = false, shuffleNextIndex = null, ahead = 3))
        assertEquals(emptyList<Int>(), PlaybackRules.measureOrder(7, 3, shuffle = true, shuffleNextIndex = 1, ahead = 3))
        assertEquals(emptyList<Int>(), PlaybackRules.measureOrder(-1, 3, shuffle = false, shuffleNextIndex = null, ahead = 3))
    }
}
