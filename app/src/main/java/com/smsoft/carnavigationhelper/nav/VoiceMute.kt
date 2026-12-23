package com.smsoft.carnavigationhelper.nav

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The mute button of the navigation screen: while muted no prompt is spoken. The state lives as long as the app
 * process (it is not a saved setting), so a new start of the app speaks again.
 */
object VoiceMute {
    private val mutableMuted = MutableStateFlow(false)
    val muted: StateFlow<Boolean> = mutableMuted.asStateFlow()

    private val silencers = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /** [silence] runs each time the voice gets muted: it cuts the sentence that is spoken right now. */
    fun onMute(silence: () -> Unit) {
        silencers.add(silence)
    }

    fun set(muted: Boolean) {
        val changed = mutableMuted.value != muted
        mutableMuted.value = muted
        if (changed && muted) silencers.forEach { it() }
    }

    /** Switches the state and returns the new one. */
    fun toggle(): Boolean {
        val next = !mutableMuted.value
        set(next)
        return next
    }
}

/**
 * A [Speaker] that drops prompts while [isMuted] is true (pure, unit-tested). Everything else goes to [delegate].
 * A running sentence is cut by the listener of [VoiceMute.onMute].
 */
class MutingSpeaker(
    private val delegate: Speaker,
    private val isMuted: () -> Boolean = { VoiceMute.muted.value },
) : Speaker by delegate {
    override fun speak(text: String, language: NavLanguage) {
        if (isMuted()) return
        delegate.speak(text, language)
    }

    override fun speak(text: String, language: NavLanguage, priority: PromptPriority) {
        if (isMuted()) return
        delegate.speak(text, language, priority)
    }

    override fun playDing(priority: PromptPriority, key: String?) {
        if (isMuted()) return
        delegate.playDing(priority, key)
    }

    override fun speak(text: String, language: NavLanguage, priority: PromptPriority, key: String?, validForMs: Long?) {
        if (isMuted()) return
        delegate.speak(text, language, priority, key, validForMs)
    }
}
