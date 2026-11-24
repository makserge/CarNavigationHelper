package com.github.only52607.compose.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FadeOutRemovalTest {
    @Test
    fun removesViewWhenStillHidden() {
        assertTrue(CoreFloatingWindow.shouldRemoveAfterFadeOut(isShowing = false))
    }

    @Test
    fun keepsViewWhenShownAgainDuringFade() {
        assertFalse(CoreFloatingWindow.shouldRemoveAfterFadeOut(isShowing = true))
    }
}
