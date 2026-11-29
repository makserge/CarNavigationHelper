package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptAudioTest {

    // ---- Duck decision per burst ----

    @Test
    fun ownMusicPlaying_mixedInTheAppWithoutFocusOrLeadIn() {
        val p = AnnouncementPlanner.plan(ownMusicPlaying = true, otherMusicActive = false, rendered = true)
        assertEquals(AnnouncementRoute.MIX_WITH_MUSIC, p.route)
        assertFalse(p.requestFocus)
        assertEquals(0, p.leadInMs)
        // The music ramps down and has been down for a moment before the first word
        assertEquals(MusicDuck.PAD_MS, p.duckPadMs)
        assertEquals(270, p.duckPadMs)
    }

    @Test
    fun noMusicAnywhere_pathKeptAwake_shortLeadInNoWait() {
        val p = AnnouncementPlanner.plan(ownMusicPlaying = false, otherMusicActive = false, rendered = true, pathWarm = true)
        assertEquals(AnnouncementRoute.MIX_ALONE, p.route)
        assertFalse(p.requestFocus)
        assertEquals(150, p.leadInMs)
        assertEquals(AnnouncementPlanner.LEAD_IN_MS, p.leadInMs)
        assertEquals(0, p.duckPadMs)
        assertFalse(p.waitForReady)
    }

    @Test
    fun noMusicAnywhere_coldPath_waitsForReadinessWithLongerLeadIn() {
        val p = AnnouncementPlanner.plan(ownMusicPlaying = false, otherMusicActive = false, rendered = true, pathWarm = false)
        assertEquals(AnnouncementRoute.MIX_ALONE, p.route)
        assertEquals(AnnouncementPlanner.COLD_LEAD_IN_MS, p.leadInMs)
        assertTrue(p.waitForReady)
        // Never the old fixed second
        assertTrue(p.leadInMs < 1000)
        assertTrue(p.leadInMs > AnnouncementPlanner.LEAD_IN_MS)
    }

    @Test
    fun ownMusic_neverWaitsForThePath() {
        val p = AnnouncementPlanner.plan(ownMusicPlaying = true, otherMusicActive = false, rendered = true, pathWarm = false)
        assertFalse(p.waitForReady)
        assertEquals(0, p.leadInMs)
        val s = AnnouncementPlanner.plan(ownMusicPlaying = true, otherMusicActive = false, rendered = false, pathWarm = false)
        assertFalse(s.waitForReady)
        assertEquals(0, s.leadInMs)
    }

    @Test
    fun anotherAppPlaying_asksItToDuck() {
        val p = AnnouncementPlanner.plan(ownMusicPlaying = false, otherMusicActive = true, rendered = true, pathWarm = true)
        assertEquals(AnnouncementRoute.MIX_ALONE, p.route)
        assertTrue(p.requestFocus)
        assertEquals(AnnouncementPlanner.LEAD_IN_MS, p.leadInMs)
    }

    @Test
    fun aFailedRenderUsesTheSystemVoiceWithItsOldRules() {
        val failed = AnnouncementPlanner.plan(ownMusicPlaying = true, otherMusicActive = false, rendered = false)
        assertEquals(AnnouncementRoute.SYSTEM_VOICE, failed.route)
        assertFalse(failed.requestFocus)
        assertEquals(0, failed.leadInMs)

        val alone = AnnouncementPlanner.plan(ownMusicPlaying = false, otherMusicActive = false, rendered = false)
        assertEquals(AnnouncementRoute.SYSTEM_VOICE, alone.route)
        assertTrue(alone.requestFocus)
        assertEquals(AnnouncementPlanner.COLD_LEAD_IN_MS, alone.leadInMs)
        assertTrue(alone.waitForReady)

        val warm = AnnouncementPlanner.plan(ownMusicPlaying = false, otherMusicActive = false, rendered = false, pathWarm = true)
        // The engine plays on the guidance usage: the media keep-alive spares the readiness wait, not the cold primer
        assertEquals(AnnouncementPlanner.COLD_LEAD_IN_MS, warm.leadInMs)
        assertFalse(warm.waitForReady)
    }

    // ---- Queue with the render step ----

    @Test
    fun onlyTheHeadStartsAndOnlyWhenRendered() {
        val q = PromptQueue<String>()
        q.add(1, "a", PromptPriority.ROUTINE)
        q.add(2, "b", PromptPriority.ROUTINE)
        assertNull(q.startable())
        // The second one is ready first: it still waits for the first
        q.rendered(2, true)
        assertNull(q.startable())
        q.rendered(1, true)
        assertEquals(1L, q.startable()?.id)
        q.markPlaying(1)
        assertEquals(1L, q.playing?.id)
        assertTrue(q.finish(1))
        assertEquals(2L, q.startable()?.id)
    }

    @Test
    fun aFailedRenderStillStartsInTurn() {
        val q = PromptQueue<String>()
        q.add(1, "a", PromptPriority.ROUTINE)
        q.rendered(1, false)
        assertEquals(PromptQueue.State.FAILED, q.startable()?.state)
    }

    @Test
    fun aRoutinePromptNeverCutsTheOneBeingSpoken() {
        val q = PromptQueue<String>()
        q.add(1, "a", PromptPriority.ROUTINE, ready = true)
        q.markPlaying(1)
        assertTrue(q.add(2, "b", PromptPriority.ROUTINE).isEmpty())
        assertEquals(2, q.size)
        assertEquals(1L, q.playing?.id)
    }

    @Test
    fun anUrgentPromptDropsTheOpenOnesEvenWhileTheyRender() {
        val q = PromptQueue<String>()
        q.add(1, "a", PromptPriority.ROUTINE, ready = true)
        q.markPlaying(1)
        q.add(2, "b", PromptPriority.ROUTINE)
        val dropped = q.add(3, "now", PromptPriority.URGENT)
        assertEquals(listOf(1L, 2L), dropped.map { it.id })
        assertEquals(1, q.size)
        // The late render result of a dropped prompt changes nothing
        q.rendered(2, true)
        assertNull(q.startable())
        q.rendered(3, true)
        assertEquals(3L, q.startable()?.id)
    }

    @Test
    fun anUrgentPromptDoesNotCutAnotherUrgentOne() {
        val q = PromptQueue<String>()
        q.add(1, "now 1", PromptPriority.URGENT, ready = true)
        assertTrue(q.add(2, "now 2", PromptPriority.URGENT).isEmpty())
        assertEquals(listOf(PromptPriority.URGENT, PromptPriority.URGENT), q.priorities)
    }

    @Test
    fun clearEmptiesTheQueue() {
        val q = PromptQueue<String>()
        q.add(1, "a", PromptPriority.ROUTINE)
        assertEquals(1, q.clear().size)
        assertTrue(q.isEmpty)
        assertFalse(q.finish(1))
    }

    // ---- Cache ----

    @Test
    fun theCacheKeyChangesWithEverythingThatChangesTheSound() {
        val base = PromptCacheKey.of("com.google.android.tts", "de-de-x-deb-local", NavLanguage.GERMAN, "In 300 Metern rechts")
        assertEquals(40, base.length)
        assertEquals(base, PromptCacheKey.of("com.google.android.tts", "de-de-x-deb-local", NavLanguage.GERMAN, "  In 300  Metern rechts "))
        assertNotEquals(base, PromptCacheKey.of("com.google.android.tts", "de-de-x-deb-local", NavLanguage.GERMAN, "In 300 Metern links"))
        assertNotEquals(base, PromptCacheKey.of("com.google.android.tts", "de-de-x-nfh-local", NavLanguage.GERMAN, "In 300 Metern rechts"))
        assertNotEquals(base, PromptCacheKey.of("other.engine", "de-de-x-deb-local", NavLanguage.GERMAN, "In 300 Metern rechts"))
        assertNotEquals(base, PromptCacheKey.of("com.google.android.tts", "de-de-x-deb-local", NavLanguage.ENGLISH, "In 300 Metern rechts"))
        assertNotEquals(base, PromptCacheKey.of("com.google.android.tts", "de-de-x-deb-local", NavLanguage.GERMAN, "In 300 Metern rechts", chainVersion = 99))
    }

    @Test
    fun theCacheDropsTheLeastRecentlyUsedUntilItFits() {
        val entries = listOf(
            CacheEntry("new.wav", 400, 3000),
            CacheEntry("old.wav", 400, 1000),
            CacheEntry("mid.wav", 400, 2000),
        )
        assertEquals(emptyList<String>(), PromptCacheEviction.victims(entries, capBytes = 1200))
        assertEquals(listOf("old.wav"), PromptCacheEviction.victims(entries, capBytes = 1000))
        assertEquals(listOf("old.wav", "mid.wav"), PromptCacheEviction.victims(entries, capBytes = 500))
        assertEquals(listOf("old.wav", "mid.wav", "new.wav"), PromptCacheEviction.victims(entries, capBytes = 0))
    }

    // ---- Log line ----

    @Test
    fun theLogLineSaysRouteFocusMusicAndCache() {
        val hit = AnnounceLog.line(AnnouncementRoute.MIX_WITH_MUSIC, false, null, 0.8f, 0.64f, 0, true, 0, 2100, PromptPriority.ROUTINE, "In 300 meters turn right")
        assertTrue(hit, hit.contains("route=MIX_WITH_MUSIC"))
        assertTrue(hit, hit.contains("focus=no"))
        assertTrue(hit, hit.contains("music=0.80->0.64"))
        assertTrue(hit, hit.contains("cache=hit"))
        val miss = AnnounceLog.line(AnnouncementRoute.MIX_ALONE, true, true, null, null, 340, false, 500, 1800, PromptPriority.URGENT, "Now turn right")
        assertTrue(miss, miss.contains("focus=yes(granted)"))
        assertTrue(miss, miss.contains("music=off"))
        assertTrue(miss, miss.contains("cache=miss render=340ms"))
        assertTrue(miss, miss.contains("leadIn=500ms"))
    }

    @Test
    fun theLogLineNamesTheFallbackAndItsReason() {
        val line = AnnounceLog.line(
            AnnouncementRoute.SYSTEM_VOICE, false, null, 0.8f, 0.64f, null, null, 0, 0, PromptPriority.URGENT, "Turn right",
            fallbackReason = PromptDeadline.REASON,
        )
        assertTrue(line, line.contains("route=FALLBACK reason=render-deadline"))
        assertFalse(line, line.contains("route=SYSTEM_VOICE"))
    }

    // ---- Render deadline ----

    @Test
    fun urgentPromptsHaveTheShortDeadlineRoutineOnesTheLongOne() {
        assertEquals(1200L, PromptDeadline.limitMs(PromptPriority.URGENT))
        assertEquals(3000L, PromptDeadline.limitMs(PromptPriority.ROUTINE))
        assertFalse(PromptDeadline.expired(1199, PromptPriority.URGENT))
        assertTrue(PromptDeadline.expired(1200, PromptPriority.URGENT))
        assertFalse(PromptDeadline.expired(1200, PromptPriority.ROUTINE))
        assertFalse(PromptDeadline.expired(2999, PromptPriority.ROUTINE))
        assertTrue(PromptDeadline.expired(3000, PromptPriority.ROUTINE))
        assertEquals(700L, PromptDeadline.remainingMs(500, PromptPriority.URGENT))
        assertEquals(0L, PromptDeadline.remainingMs(5000, PromptPriority.URGENT))
    }

    @Test
    fun aMissedDeadlineStillDucksTheOwnMusicButTakesNoFocus() {
        // Not rendered in time: the system voice speaks; with own music nothing asks for the focus (the app ducks its
        // music itself, the speaker opens the burst for every route)
        val p = AnnouncementPlanner.plan(ownMusicPlaying = true, otherMusicActive = false, rendered = false)
        assertEquals(AnnouncementRoute.SYSTEM_VOICE, p.route)
        assertFalse(p.requestFocus)
    }

    // ---- Prefetch window ----

    @Test
    fun theNextThreeManeuversArePrefetched() {
        assertEquals(listOf(0, 1, 2), PromptPrefetch.indices(0, 10))
        // Two ahead of the next maneuver while driving
        assertEquals(listOf(4, 5, 6), PromptPrefetch.indices(4, 10))
        assertEquals(listOf(8, 9), PromptPrefetch.indices(8, 10))
        assertEquals(emptyList<Int>(), PromptPrefetch.indices(10, 10))
        assertEquals(emptyList<Int>(), PromptPrefetch.indices(-1, 10))
    }

    @Test
    fun theWarmUpPhraseIsShortAndPerLanguage() {
        assertEquals("Navigation ready.", WarmUpPhrase.text(NavLanguage.ENGLISH))
        assertTrue(WarmUpPhrase.text(NavLanguage.GERMAN).isNotBlank())
        assertNotEquals(WarmUpPhrase.text(NavLanguage.ENGLISH), WarmUpPhrase.text(NavLanguage.GERMAN))
    }
}
