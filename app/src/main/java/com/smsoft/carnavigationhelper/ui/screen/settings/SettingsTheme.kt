package com.smsoft.carnavigationhelper.ui.screen.settings

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.smsoft.carnavigationhelper.ui.theme.LocalNight

// Night: the dark, high contrast colors of the navigation cards (NavigationCards.kt) with a light blue accent
private val SettingsColors = darkColorScheme(
    primary = Color(0xFF33CCFF),
    onPrimary = Color(0xFF06222E),
    primaryContainer = Color(0xFF0B5C7A),
    onPrimaryContainer = Color.White,
    secondary = Color(0xFF33CCFF),
    onSecondary = Color(0xFF06222E),
    secondaryContainer = Color(0xFF0B5C7A),
    onSecondaryContainer = Color.White,
    tertiary = Color(0xFFFFB300),
    onTertiary = Color(0xFF10151A),
    background = Color(0xFF14181D),
    onBackground = Color.White,
    surface = Color(0xFF14181D),
    onSurface = Color.White,
    surfaceVariant = Color(0xFF262D36),
    onSurfaceVariant = Color(0xFFC3CBD5),
    surfaceContainerLowest = Color(0xFF0D1014),
    surfaceContainerLow = Color(0xFF181D23),
    surfaceContainer = Color(0xFF1C2229),
    surfaceContainerHigh = Color(0xFF262D36),
    surfaceContainerHighest = Color(0xFF303843),
    outline = Color(0xFF8A95A3),
    outlineVariant = Color(0xFF3A434E),
    error = Color(0xFFFF6B6B),
    onError = Color(0xFF10151A),
)

// Day: the sister of the dark colors in the look of the day cards (white surfaces, near black text). The same roles
// do the same jobs: surfaceContainerLowest is the tab rail (the light grey of the card strips here), primary is the
// pill of the selected tab and the accent. The light blue, the amber and the red are too pale on white, so each one
// is a deeper tone of the same hue that keeps 4.5:1 as text on the white and on the grey surfaces.
private val SettingsDayColors = lightColorScheme(
    primary = Color(0xFF0A6490),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFCDEBF7),
    onPrimaryContainer = Color(0xFF06222E),
    secondary = Color(0xFF0A6490),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCDEBF7),
    onSecondaryContainer = Color(0xFF06222E),
    tertiary = Color(0xFF7A4F00),
    onTertiary = Color.White,
    background = Color.White,
    onBackground = Color(0xFF10151A),
    surface = Color.White,
    onSurface = Color(0xFF10151A),
    surfaceVariant = Color(0xFFDDE3EA),
    onSurfaceVariant = Color(0xFF4A5560),
    surfaceContainerLowest = Color(0xFFE8EDF2),
    surfaceContainerLow = Color(0xFFF6F8FA),
    surfaceContainer = Color(0xFFF1F4F7),
    surfaceContainerHigh = Color(0xFFE8EDF2),
    surfaceContainerHighest = Color(0xFFDDE3EA),
    outline = Color(0xFF5F6A77),
    // The edge of the outlined buttons and the dividers: on white a pale grey would leave a button without a shape
    outlineVariant = Color(0xFF7F8B99),
    error = Color(0xFFB71C1C),
    onError = Color.White,
    inverseSurface = Color(0xFF14181D),
    inverseOnSurface = Color.White,
    inversePrimary = Color(0xFF33CCFF),
)

/** The colors of the settings for the day / night state of the app ([LocalNight]). */
internal fun settingsColors(night: Boolean): ColorScheme = if (night) SettingsColors else SettingsDayColors

/**
 * Look of the settings screen on the car display: high contrast in the day or night colors of the app (as the map
 * and the cards, [LocalNight]), and no text smaller than
 * [SettingsTabs.MIN_TEXT_SP]. The rows of all tabs (also the ones written for the old separate screens) take
 * their text sizes from here.
 */
@Composable
fun SettingsTheme(content: @Composable () -> Unit) {
    val base = MaterialTheme.typography
    val typography = base.copy(
        headlineSmall = base.headlineSmall.copy(fontSize = 26.sp, lineHeight = 32.sp),
        titleLarge = base.titleLarge.copy(fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold),
        titleMedium = base.titleMedium.copy(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
        titleSmall = base.titleSmall.copy(fontSize = 20.sp, lineHeight = 26.sp),
        bodyLarge = base.bodyLarge.copy(fontSize = 20.sp, lineHeight = 28.sp),
        bodyMedium = base.bodyMedium.copy(fontSize = 18.sp, lineHeight = 26.sp),
        bodySmall = base.bodySmall.copy(fontSize = 18.sp, lineHeight = 24.sp),
        labelLarge = base.labelLarge.copy(fontSize = 20.sp, lineHeight = 26.sp),
        labelMedium = base.labelMedium.copy(fontSize = 18.sp, lineHeight = 24.sp),
        labelSmall = base.labelSmall.copy(fontSize = 18.sp, lineHeight = 24.sp),
    )
    MaterialTheme(colorScheme = settingsColors(LocalNight.current), typography = typography, content = content)
}
