package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.audio.PathReadiness

/**
 * Lead-in, duck pad and readiness wait of ONE prompt (pure, unit-tested).
 *
 * The plan of a burst ([AnnouncementPlanner]) is made when the burst opens and fits its first prompt. A later prompt of
 * the same burst is not always spoken on a path that is awake: an URGENT prompt replaces a prompt that was cut while it
 * waited for the path or played its lead-in, and the keep-alive may be only a few hundred ms old then. Starting that
 * prompt with lead 0 loses its first words, the bug the keep-alive exists to fix, for the most important prompt. So the
 * decision is made again for every prompt from what is known at that moment.
 */
object PromptStartRule {
    /** A prompt that ended by itself this recently has just used the path: the next one follows without any lead-in. */
    const val RECENT_SOUND_MS = 1_500L

    data class Start(
        val leadMs: Int,
        val padMs: Int,
        /** The keep-alive is started now and the prompt waits for the position to advance ([ReadyWait]). */
        val waitForReady: Boolean,
        /** The time before the words is the wake pre-roll instead of silence (set by [PathWake.apply]). */
        val wake: Boolean = false,
    )

    /**
     * [plan]: the plan of the open burst (used as it is for its [firstOfBurst] prompt). [ownMusic]: the own player plays now.
     * [systemVoice]: the engine plays this prompt itself (its own track on the guidance usage). [keeperRunningMs]: age of
     * the keep-alive, null when it does not run. [msSinceOwnSoundEnded]: since the last prompt ended by itself, null
     * when none did. [followsCut]: the prompt before this one in the burst was cut, it did not end by itself.
     */
    fun decide(
        plan: AnnouncementPlan,
        firstOfBurst: Boolean,
        ownMusic: Boolean,
        systemVoice: Boolean,
        keeperRunningMs: Long?,
        msSinceOwnSoundEnded: Long?,
        followsCut: Boolean,
    ): Start {
        if (firstOfBurst) return Start(plan.leadInMs, plan.duckPadMs, plan.waitForReady)
        // The own music keeps the output running (and ducks by itself)
        if (ownMusic) return Start(0, 0, false)
        val recent = msSinceOwnSoundEnded != null && msSinceOwnSoundEnded in 0 until RECENT_SOUND_MS
        val warm = AudioPathPolicy.isWarm(false, keeperRunningMs) || (recent && !followsCut)
        if (!warm) return Start(AnnouncementPlanner.COLD_LEAD_IN_MS, 0, true)
        if (!followsCut) return Start(0, 0, false)
        // After a cut: a short safety margin, the cold primer for the system voice (its track is on another usage)
        val lead = if (systemVoice) AnnouncementPlanner.COLD_LEAD_IN_MS else AnnouncementPlanner.LEAD_IN_MS
        return Start(lead, 0, false)
    }
}

/**
 * The wait of a cold prompt for the path to run (pure, unit-tested): fed with the position of the keep-alive stream
 * every poll, it says when the prompt may start: the position advanced for [AudioPathPolicy.READY_MIN_MS], or the
 * timeout is over. A prompt that is cut meanwhile is not polled any more (the caller drops the poll), so this has no
 * state about the prompt: one instance per wait.
 */
class ReadyWait(
    private val readiness: PathReadiness,
    private val beginMs: Long,
    private val timeoutMs: Long = AudioPathPolicy.READY_TIMEOUT_MS,
    private val minMs: Long = AudioPathPolicy.READY_MIN_MS,
) {
    enum class Outcome { WAIT, READY, TIMEOUT }

    var waitedMs = 0L
        private set

    fun poll(nowMs: Long, positionBytes: Long): Outcome {
        readiness.add(nowMs, positionBytes)
        waitedMs = nowMs - beginMs
        val ok = readiness.isRunning(minMs)
        return when {
            ok -> Outcome.READY
            AudioPathPolicy.readyToStart(false, waitedMs, timeoutMs) -> Outcome.TIMEOUT
            else -> Outcome.WAIT
        }
    }
}
