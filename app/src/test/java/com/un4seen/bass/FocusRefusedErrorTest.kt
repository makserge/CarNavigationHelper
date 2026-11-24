package com.un4seen.bass

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FocusRefusedErrorTest {
    @Test
    fun onlyARefusedFocusIsAnError() {
        assertEquals(PlaybackException.ERROR_CODE_UNSPECIFIED, PlaybackRules.focusErrorCode(FocusAnswer.STAY_PAUSED))
        assertNull(PlaybackRules.focusErrorCode(FocusAnswer.PLAY))
        assertNull(PlaybackRules.focusErrorCode(FocusAnswer.WAIT_FOR_FOCUS))
    }
}
