package com.smsoft.carnavigationhelper.ui.map

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import com.smsoft.carnavigationhelper.nav.events.EventMarkerIcon
import org.maplibre.android.maps.Style

/**
 * The pin images of the road event markers (Waze-like: a round badge with a glyph and a short tip that points at the
 * road). Day and night variants; they belong to the style, so [register] runs after every style load.
 */
object RoadEventMarkerIcons {
    /** The badge is this big at icon-size 1; the symbol layer scales it with icon-size (about 1.5 on the car screen). */
    const val BASE_DP = 30f

    /** Height of the tip under the badge, in dp. */
    const val TIP_DP = 8f

    // The shapes below are laid out for xhdpi like the other map images (one unit is 0.5 dp) ...
    private const val PX_PER_DP = 2f
    private const val MARGIN_PX = 3

    // ... and drawn with this many pixels per unit, so the markers stay sharp when the layer draws them bigger
    private const val SHARPNESS = 2f

    fun imageName(icon: EventMarkerIcon, dark: Boolean): String = "event-${icon.key}${MapIcons.suffix(dark)}"

    fun names(): List<String> = listOf(false, true).flatMap { dark -> EventMarkerIcon.entries.map { imageName(it, dark) } }

    /** Fill colour of the badge (ARGB). */
    fun fill(icon: EventMarkerIcon, dark: Boolean): Int = when (icon) {
        EventMarkerIcon.ROADWORKS -> if (dark) 0xFFE07B00.toInt() else 0xFFFB8C00.toInt()
        EventMarkerIcon.CLOSURE -> if (dark) 0xFFC62828.toInt() else 0xFFE53935.toInt()
        EventMarkerIcon.HAZARD -> if (dark) 0xFFE6B800.toInt() else 0xFFFDD835.toInt()
    }

    private fun glyphColor(icon: EventMarkerIcon): Int =
        if (icon == EventMarkerIcon.HAZARD) 0xFF1A1A1A.toInt() else 0xFFFFFFFF.toInt()

    fun register(style: Style) {
        for (dark in listOf(false, true)) {
            for (icon in EventMarkerIcon.entries) {
                style.addImage(imageName(icon, dark), draw(icon, dark))
            }
        }
    }

    fun draw(icon: EventMarkerIcon, dark: Boolean): Bitmap {
        val d = BASE_DP * PX_PER_DP
        val tip = TIP_DP * PX_PER_DP
        val w = (d + 2 * MARGIN_PX).toInt()
        val h = (d + tip + 2 * MARGIN_PX).toInt()
        val bmp = Bitmap.createBitmap((w * SHARPNESS).toInt(), (h * SHARPNESS).toInt(), Bitmap.Config.ARGB_8888)
        bmp.density = (MapIcons.DENSITY_DPI * SHARPNESS).toInt()
        val c = Canvas(bmp)
        c.scale(SHARPNESS, SHARPNESS)
        val cx = w / 2f
        val cy = MARGIN_PX + d / 2f
        val r = d / 2f
        val border = if (dark) 0xFFE6E9F0.toInt() else 0xFFFFFFFF.toInt()
        val outline = 0x66000000
        // Tip first, so the badge covers its top
        val tipPath = Path().apply {
            moveTo(cx - r * 0.45f, cy + r * 0.7f)
            lineTo(cx, cy + r + tip)
            lineTo(cx + r * 0.45f, cy + r * 0.7f)
            close()
        }
        c.drawPath(tipPath, paint(outline, Paint.Style.STROKE, 3f))
        c.drawPath(tipPath, paint(border))
        c.drawCircle(cx, cy, r - 0.5f, paint(outline, Paint.Style.STROKE, 3f))
        c.drawCircle(cx, cy, r - 2f, paint(border))
        c.drawCircle(cx, cy, r - 5.5f, paint(fill(icon, dark)))
        val g = glyphColor(icon)
        when (icon) {
            EventMarkerIcon.ROADWORKS -> {
                // A traffic cone with two stripes and a base
                val cone = Path().apply {
                    moveTo(cx, cy - 15f); lineTo(cx + 10f, cy + 11f); lineTo(cx - 10f, cy + 11f); close()
                }
                c.drawPath(cone, paint(g))
                val stripe = paint(fill(icon, dark))
                c.drawRect(cx - 7.5f, cy - 3f, cx + 7.5f, cy + 0.5f, stripe)
                c.drawRect(cx - 9.5f, cy + 5f, cx + 9.5f, cy + 8f, stripe)
                c.drawRoundRect(RectF(cx - 14f, cy + 10f, cx + 14f, cy + 14f), 2f, 2f, paint(g))
            }
            EventMarkerIcon.CLOSURE -> {
                // No entry: a white bar
                c.drawRoundRect(RectF(cx - 14f, cy - 4.5f, cx + 14f, cy + 4.5f), 3f, 3f, paint(g))
            }
            EventMarkerIcon.HAZARD -> {
                // An exclamation mark
                c.drawRoundRect(RectF(cx - 3.5f, cy - 15f, cx + 3.5f, cy + 5f), 3f, 3f, paint(g))
                c.drawCircle(cx, cy + 11f, 4f, paint(g))
            }
        }
        return bmp
    }

    private fun paint(color: Int, style: Paint.Style = Paint.Style.FILL, stroke: Float = 0f) =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            this.style = style
            strokeWidth = stroke
            strokeJoin = Paint.Join.ROUND
        }
}
