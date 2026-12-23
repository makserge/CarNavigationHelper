package com.smsoft.carnavigationhelper.carscreen

/** A point in device screen pixels. */
data class ScreenPoint(val x: Float, val y: Float)

/** Where the screen lands on the car surface: scaled evenly and centred, with bars on the spare sides. */
data class MirrorGeometry(val surfaceWidth: Int, val surfaceHeight: Int, val screenWidth: Int, val screenHeight: Int) {
    val valid: Boolean get() = surfaceWidth > 0 && surfaceHeight > 0 && screenWidth > 0 && screenHeight > 0

    /** Surface pixels per screen pixel. */
    val scale: Float
        get() = if (valid) minOf(surfaceWidth.toFloat() / screenWidth, surfaceHeight.toFloat() / screenHeight) else 1f

    val centre: ScreenPoint get() = ScreenPoint(screenWidth / 2f, screenHeight / 2f)

    /** Surface point to screen point; null on a bar. */
    fun toScreen(x: Float, y: Float): ScreenPoint? {
        if (!valid) return null
        val sx = (x - (surfaceWidth - screenWidth * scale) / 2f) / scale
        val sy = (y - (surfaceHeight - screenHeight * scale) / 2f) / scale
        if (sx < 0f || sx > screenWidth || sy < 0f || sy > screenHeight) return null
        return ScreenPoint(sx, sy)
    }

    /** Keeps [p] 5% off every edge, so system edge gestures do not start. */
    fun clamp(p: ScreenPoint): ScreenPoint {
        val width = screenWidth.coerceAtLeast(0)
        val height = screenHeight.coerceAtLeast(0)
        return ScreenPoint(
            p.x.coerceIn(width / 20f, width - width / 20f),
            p.y.coerceIn(height / 20f, height - height / 20f),
        )
    }
}
