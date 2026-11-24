package com.smsoft.carnavigationhelper.service

import com.smsoft.carnavigationhelper.nav.NavigationState

/**
 * The pure decisions of "collapse the app to the floating car button" (unit-tested).
 *
 * Lifecycle of the floating button (it is the existing [ButtonService] / [ServiceOverlay] / FloatingScreen):
 *  - Collapse button on the map: overlay permission granted -> show the button and move the task to the background;
 *    not granted -> explain and open the system overlay screen, collapse after the return when it was granted.
 *  - Activity onStart: the button is hidden (never two buttons, show() ignores an already shown window).
 *  - Activity onStop (home, another app, collapse): the button is shown if the permission is granted, but not
 *    while the activity is finishing (Close app).
 *  - Close app: the button stays only while a route runs and is removed when that ends; without a route it is
 *    removed at once.
 */
object CollapseRules {
    enum class Decision { COLLAPSE, ASK_PERMISSION }

    fun decide(overlayGranted: Boolean): Decision =
        if (overlayGranted) Decision.COLLAPSE else Decision.ASK_PERMISSION

    /** After the system overlay screen: collapse only if the user asked for it and the permission is now granted. */
    fun collapseAfterPermissionScreen(pendingCollapse: Boolean, overlayGranted: Boolean): Boolean =
        pendingCollapse && overlayGranted

    /** Activity stopped: show the floating button when allowed, and not for an activity that is being closed. */
    fun showOnStop(overlayGranted: Boolean, activityFinishing: Boolean): Boolean =
        overlayGranted && !activityFinishing

    fun navigationActive(nav: NavigationState): Boolean =
        nav is NavigationState.Routing || nav is NavigationState.Navigating

    /** The button of a closed app goes away when the own navigation is no longer active. */
    fun removeWhenNavigationEnded(removeWhenEnded: Boolean, nav: NavigationState): Boolean =
        removeWhenEnded && !navigationActive(nav)
}
