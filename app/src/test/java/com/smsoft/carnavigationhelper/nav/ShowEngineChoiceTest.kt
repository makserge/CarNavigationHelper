package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShowEngineChoiceTest {
    private fun e(n: String) = TtsEngineEntry(n, n)

    @Test fun noEnginesHidden() = assertFalse(showEngineChoice(emptyList()))
    @Test fun oneEngineHidden() = assertFalse(showEngineChoice(listOf(e("a"))))
    @Test fun twoEnginesShown() = assertTrue(showEngineChoice(listOf(e("a"), e("b"))))
}
