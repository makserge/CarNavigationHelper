package com.un4seen.bass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ItemDurationRuleTest {
    @Test
    fun aStoredDurationIsTheSameBeforeAndAfterTheItemBecomesCurrent() {
        assertEquals(215_000L, PlaybackRules.itemDurationMs(215_000, null, isCurrent = false))
        assertEquals(215_000L, PlaybackRules.itemDurationMs(215_000, 214_870, isCurrent = true))
        assertEquals(PlaybackRules.itemDurationMs(215_000, null, false), PlaybackRules.itemDurationMs(215_000, 99_999, true))
    }

    @Test
    fun withoutAStoredDurationOnlyTheLoadedSongShowsItsStream() {
        assertNull(PlaybackRules.itemDurationMs(0, 180_000, isCurrent = false))
        assertEquals(180_000L, PlaybackRules.itemDurationMs(0, 180_000, isCurrent = true))
        assertNull(PlaybackRules.itemDurationMs(0, null, isCurrent = true))
        assertNull(PlaybackRules.itemDurationMs(0, 0, isCurrent = true))
    }
}
