package com.un4seen.bass

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnouncementDuckRulesTest {

    @Test
    fun aPromptLowersTheMusicOnlyByTheSetting() {
        assertEquals(0.16f, PlaybackRules.targetVolume(0.8f, true, 20), 1e-6f)
        assertEquals(0.24f, PlaybackRules.targetVolume(0.8f, true), 1e-6f)
        assertEquals(0.8f, PlaybackRules.targetVolume(0.8f, true, 100), 1e-6f)
        assertEquals(0.64f, PlaybackRules.targetVolume(0.8f, true, 80), 1e-6f)
        assertEquals(0.8f, PlaybackRules.targetVolume(0.8f, false, 50), 0f)
    }

    @Test
    fun aDuckableLossOnlyDucks() {
        assertTrue(PlaybackRules.focusLossDucksOnly(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, false))
        assertTrue(PlaybackRules.focusLossDucksOnly(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, true))
    }

    @Test
    fun aTransientLossDucksOnlyWhileTheAppItselfSpeaks() {
        // The own prompt never pauses the music
        assertTrue(PlaybackRules.focusLossDucksOnly(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, true))
        // A call or the assistant still pauses it
        assertFalse(PlaybackRules.focusLossDucksOnly(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, false))
        assertFalse(PlaybackRules.focusLossDucksOnly(AudioManager.AUDIOFOCUS_LOSS, true))
        assertFalse(PlaybackRules.focusLossDucksOnly(AudioManager.AUDIOFOCUS_GAIN, true))
    }

    @Test
    fun aTransientLossShortlyAfterAnOwnPromptOnlyDucks() {
        // The box or the car reacts late to the prompt: up to 1.5 s after it started or ended
        assertTrue(PlaybackRules.focusLossDucksOnly(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, false, 0))
        assertTrue(PlaybackRules.focusLossDucksOnly(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, false, 1500))
        assertFalse(PlaybackRules.focusLossDucksOnly(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, false, 1501))
        assertFalse(PlaybackRules.focusLossDucksOnly(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, false, Long.MAX_VALUE))
        // A permanent loss (another player took over) still stops the music
        assertFalse(PlaybackRules.focusLossDucksOnly(AudioManager.AUDIOFOCUS_LOSS, false, 100))
        assertTrue(PlaybackRules.focusLossDucksOnly(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, false, Long.MAX_VALUE))
    }
}
