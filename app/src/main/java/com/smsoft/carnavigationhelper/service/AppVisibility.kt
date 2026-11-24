package com.smsoft.carnavigationhelper.service

/**
 * Whether the app's activity is started (set by MainActivity in onStart / onStop). The floating button uses it to see
 * that "back to the app" really brought the activity to the front.
 */
object AppVisibility {
    @Volatile
    var activityStarted: Boolean = false
}
