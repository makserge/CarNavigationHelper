package com.smsoft.carnavigationhelper.ui.map

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface

/** Draws a [MapIcons.IconSpec] with Canvas shapes and paths (no font icons, no resources). */
class MapIconBitmaps {
    fun draw(spec: MapIcons.IconSpec): Bitmap {
        val bmp = Bitmap.createBitmap(spec.widthPx, spec.heightPx, Bitmap.Config.ARGB_8888)
        bmp.density = MapIcons.DENSITY_DPI
        val c = Canvas(bmp)
        when (spec.kind) {
            MapIcons.Kind.SHIELD -> shield(c, spec)
            MapIcons.Kind.POI -> poi(c, spec)
        }
        return bmp
    }

    private fun paint(color: Int, style: Paint.Style = Paint.Style.FILL, stroke: Float = 0f) =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            this.style = style
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

    private fun shield(c: Canvas, s: MapIcons.IconSpec) {
        val border = 3f
        val r = RectF(border / 2, border / 2, s.widthPx - border / 2, s.heightPx - border / 2)
        c.drawRoundRect(r, 8f, 8f, paint(s.fill))
        c.drawRoundRect(r, 8f, 8f, paint(s.border, Paint.Style.STROKE, border))
    }

    private fun poi(c: Canvas, s: MapIcons.IconSpec) {
        val cx = s.widthPx / 2f
        val cy = s.heightPx / 2f
        val rad = s.widthPx / 2f - 2f
        c.drawCircle(cx, cy, rad, paint(s.fill))
        c.drawCircle(cx, cy, rad, paint(s.border, Paint.Style.STROKE, 3f))
        val g = s.glyphColor
        val fill = paint(g)
        val line = paint(g, Paint.Style.STROKE, 3f)
        when (s.glyph) {
            MapIcons.Glyph.FUEL -> {
                c.drawRoundRect(RectF(cx - 9, cy - 11, cx + 3, cy + 11), 2f, 2f, fill)
                val hose = Path().apply {
                    moveTo(cx + 3, cy - 4); lineTo(cx + 9, cy - 4); lineTo(cx + 9, cy + 6); lineTo(cx + 12, cy + 6)
                }
                c.drawPath(hose, line)
                c.drawRect(cx - 6, cy - 8, cx, cy - 2, paint(s.fill))
            }
            MapIcons.Glyph.CHARGER -> {
                val bolt = Path().apply {
                    moveTo(cx + 2, cy - 12); lineTo(cx - 8, cy + 2); lineTo(cx - 1, cy + 2)
                    lineTo(cx - 3, cy + 12); lineTo(cx + 8, cy - 3); lineTo(cx + 1, cy - 3); close()
                }
                c.drawPath(bolt, fill)
            }
            MapIcons.Glyph.PARKING -> text(c, s.text ?: "P", cx, cy, g, 26f)
            MapIcons.Glyph.HOSPITAL -> {
                c.drawRect(cx - 3.5f, cy - 11, cx + 3.5f, cy + 11, fill)
                c.drawRect(cx - 11, cy - 3.5f, cx + 11, cy + 3.5f, fill)
            }
            MapIcons.Glyph.PHARMACY -> {
                c.save()
                c.rotate(-45f, cx, cy)
                c.drawRoundRect(RectF(cx - 12, cy - 6, cx + 12, cy + 6), 6f, 6f, fill)
                c.drawLine(cx, cy - 6, cx, cy + 6, paint(s.fill, Paint.Style.STROKE, 2.5f))
                c.restore()
            }
            MapIcons.Glyph.RESTAURANT -> {
                c.drawLine(cx - 6, cy - 11, cx - 6, cy + 11, line)
                c.drawLine(cx - 10, cy - 11, cx - 10, cy - 3, line)
                c.drawLine(cx - 2, cy - 11, cx - 2, cy - 3, line)
                c.drawLine(cx - 10, cy - 3, cx - 2, cy - 3, line)
                val knife = Path().apply {
                    moveTo(cx + 7, cy - 11); lineTo(cx + 11, cy - 5); lineTo(cx + 11, cy + 11); lineTo(cx + 7, cy + 11); close()
                }
                c.drawPath(knife, fill)
            }
            MapIcons.Glyph.CAFE -> {
                val cup = Path().apply {
                    moveTo(cx - 9, cy - 5); lineTo(cx + 5, cy - 5); lineTo(cx + 3, cy + 8); lineTo(cx - 7, cy + 8); close()
                }
                c.drawPath(cup, fill)
                c.drawArc(RectF(cx + 1, cy - 3, cx + 11, cy + 5), -90f, 180f, false, line)
                c.drawLine(cx - 8, cy + 12, cx + 4, cy + 12, line)
            }
            MapIcons.Glyph.SUPERMARKET -> {
                val cart = Path().apply {
                    moveTo(cx - 12, cy - 9); lineTo(cx - 7, cy - 9); lineTo(cx - 4, cy + 4); lineTo(cx + 8, cy + 4)
                }
                c.drawPath(cart, line)
                val basket = Path().apply {
                    moveTo(cx - 6, cy - 5); lineTo(cx + 11, cy - 5); lineTo(cx + 8, cy + 2); lineTo(cx - 5, cy + 2); close()
                }
                c.drawPath(basket, fill)
                c.drawCircle(cx - 3, cy + 9, 2f, fill)
                c.drawCircle(cx + 7, cy + 9, 2f, fill)
            }
            MapIcons.Glyph.NONE -> {}
        }
    }

    private fun text(c: Canvas, t: String, cx: Float, cy: Float, color: Int, size: Float) {
        val p = paint(color).apply {
            textSize = size
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        c.drawText(t, cx, cy - (p.ascent() + p.descent()) / 2, p)
    }
}
