package com.smsoft.carnavigationhelper.ui.screen.settings

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsThemeTest {

    // WCAG contrast ratio of two opaque colors: 1 (the same) to 21 (black on white)
    private fun contrast(a: Color, b: Color): Double {
        val la = a.luminance().toDouble()
        val lb = b.luminance().toDouble()
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    private fun check(name: String, front: Color, back: Color, min: Double) {
        val ratio = contrast(front, back)
        assertTrue("$name: contrast %.2f is below $min".format(ratio), ratio >= min)
    }

    // Every surface a settings row, a dialog, a menu or the tab rail can lie on
    private fun surfaces(c: ColorScheme) = listOf(
        "background" to c.background,
        "surface" to c.surface,
        "surfaceContainerLowest" to c.surfaceContainerLowest,
        "surfaceContainerLow" to c.surfaceContainerLow,
        "surfaceContainer" to c.surfaceContainer,
        "surfaceContainerHigh" to c.surfaceContainerHigh,
    )

    private fun checkPalette(tag: String, c: ColorScheme) {
        for ((name, surface) in surfaces(c)) {
            // Text: titles, descriptions, section headers and status in the accent, error text, the update badge
            check("$tag onSurface on $name", c.onSurface, surface, 4.5)
            check("$tag onSurfaceVariant on $name", c.onSurfaceVariant, surface, 4.5)
            check("$tag primary on $name", c.primary, surface, 4.5)
            check("$tag secondary on $name", c.secondary, surface, 4.5)
            check("$tag tertiary on $name", c.tertiary, surface, 4.5)
            check("$tag error on $name", c.error, surface, 4.5)
            // Controls: outlines of switches, radio buttons and text fields
            check("$tag outline on $name", c.outline, surface, 3.0)
        }
        // Text on the filled parts: the pill of the selected tab, buttons, tonal buttons and chips
        check("$tag onPrimary", c.onPrimary, c.primary, 4.5)
        check("$tag onSecondary", c.onSecondary, c.secondary, 4.5)
        check("$tag onTertiary", c.onTertiary, c.tertiary, 4.5)
        check("$tag onError", c.onError, c.error, 4.5)
        check("$tag onPrimaryContainer", c.onPrimaryContainer, c.primaryContainer, 4.5)
        check("$tag onSecondaryContainer", c.onSecondaryContainer, c.secondaryContainer, 4.5)
        check("$tag onBackground", c.onBackground, c.background, 4.5)
        check("$tag text on surfaceVariant", c.onSurfaceVariant, c.surfaceVariant, 4.5)
        check("$tag text on surfaceContainerHighest", c.onSurface, c.surfaceContainerHighest, 4.5)
        // The filled part of a slider and the thumb of the equaliser on the part of the track that is not filled
        check("$tag primary on slider track", c.primary, c.secondaryContainer, 3.0)
        check("$tag primary on equaliser track", c.primary, c.surfaceVariant, 3.0)
        // The selected tab against the rail around it
        check("$tag selected tab on the rail", c.primary, c.surfaceContainerLowest, 3.0)
        // A snackbar
        check("$tag inverse text", c.inverseOnSurface, c.inverseSurface, 4.5)
    }

    @Test
    fun theNightFlagPicksThePalette() {
        val night = settingsColors(night = true)
        val day = settingsColors(night = false)
        assertTrue(night.background.luminance() < 0.05f)
        assertTrue(day.background.luminance() > 0.9f)
        assertTrue(night.onSurface.luminance() > 0.9f)
        assertTrue(day.onSurface.luminance() < 0.05f)
    }

    @Test
    fun theNightColorsStayTheOnesOfTheDarkCards() {
        val night = settingsColors(night = true)
        assertEquals(Color(0xFF14181D), night.background)
        assertEquals(Color(0xFF0D1014), night.surfaceContainerLowest)
        assertEquals(Color(0xFF33CCFF), night.primary)
        assertEquals(Color(0xFFFF6B6B), night.error)
    }

    @Test
    fun theDayColorsAreTheOnesOfTheDayCards() {
        val day = settingsColors(night = false)
        assertEquals(Color.White, day.background)
        assertEquals(Color(0xFF10151A), day.onSurface)
        assertEquals(Color(0xFF4A5560), day.onSurfaceVariant)
        assertEquals(Color(0xFFE8EDF2), day.surfaceContainerLowest)
    }

    @Test
    fun theContrastFunctionGivesTheKnownValues() {
        assertEquals(21.0, contrast(Color.Black, Color.White), 0.01)
        assertEquals(1.0, contrast(Color.White, Color.White), 0.0001)
        assertEquals(contrast(Color.Black, Color.White), contrast(Color.White, Color.Black), 0.0)
    }

    @Test
    fun theDayPaletteIsReadable() = checkPalette("day", settingsColors(night = false))

    // On white the edge is all that gives an outlined button its shape (at night the light text carries it)
    @Test
    fun theEdgeOfAnOutlinedButtonShowsOnTheDaySurfaces() {
        val day = settingsColors(night = false)
        check("day outlineVariant on background", day.outlineVariant, day.background, 3.0)
        check("day outlineVariant on surfaceContainer", day.outlineVariant, day.surfaceContainer, 3.0)
    }

    @Test
    fun theNightPaletteIsReadable() = checkPalette("night", settingsColors(night = true))
}
