package com.smsoft.carnavigationhelper.nav

/**
 * Width rule of the song informer (pure, unit-tested). Without a trip it is [NavLayout.INFORMER_WIDTH_FRACTION] (50 %)
 * of the screen width; while a trip is active it takes all the room the other trip elements leave. The caller passes
 * what the layout leaves ([availableTripDp] from [NavLayout.navSlots], [availableIdleDp] from [NavLayout.idleSlots]),
 * so the informer never overlaps the maneuver / ETA elements. 0 = no room (below [minDp]): the informer is hidden.
 */
object SongInformerWidth {
    fun compute(
        tripActive: Boolean,
        screenWidthDp: Float,
        availableTripDp: Float = screenWidthDp,
        availableIdleDp: Float = screenWidthDp,
        minDp: Float = 0f,
    ): Float {
        val width = if (tripActive) availableTripDp else minOf(screenWidthDp * NavLayout.INFORMER_WIDTH_FRACTION, availableIdleDp)
        return if (width.isNaN() || width <= 0f || width < minDp) 0f else width
    }
}
