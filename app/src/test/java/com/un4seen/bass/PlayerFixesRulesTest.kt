package com.un4seen.bass

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerFixesRulesTest {

    // ---- PLAYER-4: a replaced queue keeps the playing state and the position of the song that is still there

    @Test
    fun sameSongKeepsPositionAndPlaying() {
        val plan = PlaybackRules.planReplace("7", "7", wasPlaying = true, oldPositionMs = 5_000, startPositionMs = 42_000)
        assertEquals(ReplacePlan(42_000, true), plan)
    }

    @Test
    fun sameSongWithoutGivenPositionUsesTheOldOne() {
        val plan = PlaybackRules.planReplace("7", "7", wasPlaying = false, oldPositionMs = 5_000, startPositionMs = C.TIME_UNSET)
        assertEquals(ReplacePlan(5_000, false), plan)
    }

    @Test
    fun newSongStartsAtItsBeginningOnlyWhenMusicWasPlaying() {
        assertEquals(ReplacePlan(null, true), PlaybackRules.planReplace("7", "9", true, 5_000, 5_000))
        assertEquals(ReplacePlan(null, false), PlaybackRules.planReplace("7", "9", false, 5_000, 5_000))
    }

    @Test
    fun sameFileUnderNewIdKeepsGivenPosition() {
        val plan = PlaybackRules.planReplace("7", "12", true, 5_000, 95_000, "file:///a.mp3", "file:///a.mp3")
        assertEquals(ReplacePlan(95_000, true), plan)
    }

    @Test
    fun differentFileWithDifferentIdStartsAtBeginning() {
        val plan = PlaybackRules.planReplace("7", "12", true, 5_000, 95_000, "file:///a.mp3", "file:///b.mp3")
        assertEquals(ReplacePlan(null, true), plan)
    }

    @Test
    fun nothingLoadedPlaysNothing() {
        assertEquals(ReplacePlan(null, false), PlaybackRules.planReplace("7", null, true, 0, 0))
    }

    // ---- PLAYER-6: play/pause keys are a plain toggle

    @Test
    fun onlyPlayPauseKeysToggle() {
        assertTrue(PlaybackRules.isToggleKey(79)) // KEYCODE_HEADSETHOOK
        assertTrue(PlaybackRules.isToggleKey(85)) // KEYCODE_MEDIA_PLAY_PAUSE
        assertFalse(PlaybackRules.isToggleKey(87)) // KEYCODE_MEDIA_NEXT stays with Media3
        assertFalse(PlaybackRules.isToggleKey(126))
        assertFalse(PlaybackRules.isToggleKey(127))
    }

    // ---- PLAYER-7: the user volume belongs to every new stream

    @Test
    fun targetVolumeIsUserVolumeOrDucked() {
        assertEquals(0.8f, PlaybackRules.targetVolume(0.8f, false), 0.0001f)
        assertEquals(0.24f, PlaybackRules.targetVolume(0.8f, true), 0.0001f)
    }

    // ---- PLAYER-8: an end report of a replaced stream is ignored

    @Test
    fun staleEndIsDetected() {
        assertFalse(PlaybackRules.isStaleEnd(5, 5))
        assertTrue(PlaybackRules.isStaleEnd(5, 6))
        assertTrue(PlaybackRules.isStaleEnd(5, 0))
        assertTrue(PlaybackRules.isStaleEnd(0, 0))
    }

    @Test
    fun sameUriUnderNewIdKeepsGivenPositionAndPlayState() {
        val plan = PlaybackRules.planReplace("7", "12", false, 5_000, 61_000, "content://a", "content://a")
        assertEquals(ReplacePlan(61_000L, false), plan)
    }

    // ---- The queue has ended: Play starts it again instead of repeating the last song

    @Test
    fun playAfterTheEndStartsTheQueueAgain() {
        assertEquals(0, PlaybackRules.restartIndex(currentIndex = 4, queueSize = 5))
        assertEquals(0, PlaybackRules.restartIndex(currentIndex = 0, queueSize = 1))
        // songs were added after the end
        assertEquals(5, PlaybackRules.restartIndex(currentIndex = 4, queueSize = 7))
    }
}
