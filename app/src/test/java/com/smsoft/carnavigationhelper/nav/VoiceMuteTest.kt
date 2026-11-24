package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceMuteTest {
    private class FakeSpeaker : Speaker {
        val spoken = mutableListOf<String>()
        var stops = 0
        var lastVolume = -1
        override fun speak(text: String, language: NavLanguage) { spoken += text }
        override fun stop() { stops++ }
        override fun isVoiceAvailable(language: NavLanguage): Boolean = true
        override fun release() {}
        override fun setVolume(percent: Int) { lastVolume = percent }
    }

    @Test
    fun mutedPromptsAreDropped() {
        val fake = FakeSpeaker()
        var muted = false
        val speaker = MutingSpeaker(fake) { muted }
        val language = NavLanguage.entries.first()
        speaker.speak("one", language)
        muted = true
        speaker.speak("two", language)
        muted = false
        speaker.speak("three", language)
        assertEquals(listOf("one", "three"), fake.spoken)
    }

    @Test
    fun everythingElseReachesTheRealSpeaker() {
        val fake = FakeSpeaker()
        val speaker = MutingSpeaker(fake) { true }
        speaker.stop()
        speaker.setVolume(40)
        assertEquals(1, fake.stops)
        assertEquals(40, fake.lastVolume)
        assertEquals(true, speaker.isVoiceAvailable(NavLanguage.entries.first()))
    }

    @Test
    fun toggleSwitchesTheSharedState() {
        VoiceMute.set(false)
        assertEquals(true, VoiceMute.toggle())
        assertEquals(true, VoiceMute.muted.value)
        val fake = FakeSpeaker()
        MutingSpeaker(fake).speak("x", NavLanguage.entries.first())
        assertEquals(0, fake.spoken.size)
        assertEquals(false, VoiceMute.toggle())
        MutingSpeaker(fake).speak("y", NavLanguage.entries.first())
        assertEquals(listOf("y"), fake.spoken)
    }

    @Test
    fun mutingCutsTheRunningSentenceOnce() {
        VoiceMute.set(false)
        var cuts = 0
        VoiceMute.onMute { cuts++ }
        VoiceMute.set(true)
        VoiceMute.set(true)
        assertEquals(1, cuts)
        VoiceMute.set(false)
        assertEquals(1, cuts)
        VoiceMute.toggle()
        assertEquals(2, cuts)
        VoiceMute.set(false)
    }
}
