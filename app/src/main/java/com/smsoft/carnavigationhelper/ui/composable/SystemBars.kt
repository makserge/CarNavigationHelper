package com.smsoft.carnavigationhelper.ui.composable

import android.view.ViewTreeObserver
import android.view.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Hides the status and navigation bars: the screen is mirrored to the car and shows no system icons. A swipe from the
 * edge brings the bars back for a moment, over the content; the layout does not move.
 */
fun Window.hideSystemBars() {
    WindowCompat.getInsetsController(this, decorView).apply {
        systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        hide(WindowInsetsCompat.Type.systemBars())
    }
}

/** For the content of a dialog: it has a window of its own, which would show the bars again while it is open. */
@Composable
fun HideSystemBarsInDialog() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.parent as? DialogWindowProvider)?.window
        window?.hideSystemBars()
        // Once more when the dialog gets the focus, the request may be ignored before that
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused -> if (focused) window?.hideSystemBars() }
        view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
        onDispose { view.viewTreeObserver.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(listener) }
    }
}
