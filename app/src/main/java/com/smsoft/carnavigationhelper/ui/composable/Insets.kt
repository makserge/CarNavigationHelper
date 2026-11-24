package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** For panels at the top of the map: below the status bar and the display cutout, clear of a side navigation bar. */
@Composable
fun Modifier.topOverlayInsets(): Modifier =
    windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))

/** For buttons at the bottom of the map: above the navigation bar (gesture bar or buttons), clear of the cutout. */
@Composable
fun Modifier.bottomOverlayInsets(): Modifier =
    windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
