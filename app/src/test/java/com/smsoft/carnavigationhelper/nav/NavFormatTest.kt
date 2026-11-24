package com.smsoft.carnavigationhelper.nav

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class NavFormatTest {
    @Test
    fun formatsMetersAndKilometers() {
        assertEquals("45 m", NavFormat.distanceText(45.4, Locale.US))
        assertEquals("230 m", NavFormat.distanceText(228.0, Locale.US))
        assertEquals("1.2 km", NavFormat.distanceText(1234.0, Locale.US))
        assertEquals("1.0 km", NavFormat.distanceText(997.0, Locale.US))
        assertEquals("990 m", NavFormat.distanceText(994.0, Locale.US))
    }
}
