package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.diag.AnnounceDiag
import com.smsoft.carnavigationhelper.diag.PromptDiag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuietPromptTestsTest {
    @Test fun defaultsAreToday() {
        val f = AudioTestFlags()
        assertFalse(f.skipColdNextToMusic)
        assertFalse(f.enhancerInSamples)
        assertFalse(f.keepAliveLoud)
        assertTrue(f.effectiveCold(true, ownMusic = true))
        assertEquals(0.0, f.sampleBoostDb(1f), 0.0)
        assertEquals(-72.0, f.keepAliveLevelDb, 0.0)
    }

    @Test fun skipColdOnlyNextToMusic() {
        val f = AudioTestFlags(skipColdNextToMusic = true)
        assertFalse(f.effectiveCold(true, ownMusic = true))
        assertTrue(f.effectiveCold(true, ownMusic = false))
        assertFalse(f.effectiveCold(false, ownMusic = false))
    }

    @Test fun boostInSamples() {
        val f = AudioTestFlags(enhancerInSamples = true, keepAliveLoud = true)
        assertEquals(2.0, f.sampleBoostDb(0.5f), 1e-9)
        assertEquals(0.0, f.sampleBoostDb(0f), 0.0)
        assertEquals(-50.0, f.keepAliveLevelDb, 0.0)
    }

    @Test fun keepAliveRetryRule() {
        assertEquals(1, KeepAliveRetry.failuresAfter(0, 100))
        assertEquals(3, KeepAliveRetry.failuresAfter(2, 100))
        assertEquals(1, KeepAliveRetry.failuresAfter(4, KeepAliveRetry.HEALTHY_MS))
        assertFalse(KeepAliveRetry.giveUp(KeepAliveRetry.MAX_FAILURES))
        assertTrue(KeepAliveRetry.giveUp(KeepAliveRetry.MAX_FAILURES + 1))
    }

    @Test fun promptLineCarriesTheNewFields() {
        val line = AnnounceDiag.line(
            PromptDiag(
                timeText = "t", route = "r", priority = "p",
                cold = true, coldRaw = true, idle = true, startLagMs = 120, musicVol = "0.16(full=0.80,duck=0.16)",
                enhancerLater = "enabled=true,control=true", underruns = 0, keepAliveGuidance = "alive",
                tests = "coldNextToMusic=on enh=effect kaLevel=-72",
            ),
        )
        assertTrue(line, line.contains(" cold=yes(raw=yes) idle=yes startLag=120ms musicVol=0.16(full=0.80,duck=0.16) enh2=enabled=true,control=true underruns=0 ka=alive tests=coldNextToMusic=on,enh=effect,kaLevel=-72"))
        val bare = AnnounceDiag.line(PromptDiag(timeText = "t", route = "r", priority = "p"))
        assertTrue(bare, bare.contains(" cold=-(raw=-) idle=- startLag=-ms musicVol=- enh2=- underruns=- ka=- tests=-"))
    }
}
