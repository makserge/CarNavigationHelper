package com.smsoft.carnavigationhelper.carscreen

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.content.Intent
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Plays the car screen's touches on the device screen. Only dispatches gestures: no events, no window content.
 * One gesture is in flight at a time (a new one would cancel it); what arrives meanwhile is collected.
 * Main thread only.
 */
class MirrorTouchService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())

    private var geometry: MirrorGeometry? = null
    private var busy = false
    private var generation = 0 // callbacks of older gestures are ignored

    // The dragging finger: stroke is non-null while it is down, end is where it is
    private var stroke: StrokeDescription? = null
    private var end = ScreenPoint(0f, 0f)

    private var moveX = 0f
    private var moveY = 0f
    private var flingSpeed: ScreenPoint? = null
    private var factor = 1f
    private var pinchAt: ScreenPoint? = null

    private val idleLift = Runnable { if (!busy) lift() }

    override fun onServiceConnected() {
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        reset()
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    fun tap(at: ScreenPoint) {
        reset() // a tap overrides whatever is still moving
        val path = Path().apply { moveTo(at.x.coerceAtLeast(0f), at.y.coerceAtLeast(0f)) }
        send(StrokeDescription(path, 0, TAP_MS))
    }

    /** [dx], [dy]: finger movement. The car gives no start point, so the finger goes down in the centre. */
    fun drag(g: MirrorGeometry, dx: Float, dy: Float) {
        if (!use(g)) return
        // More than a screen behind is of no use to anyone
        moveX = (moveX + dx).coerceIn(-g.screenWidth.toFloat(), g.screenWidth.toFloat())
        moveY = (moveY + dy).coerceIn(-g.screenHeight.toFloat(), g.screenHeight.toFloat())
        pump()
    }

    /** [vx], [vy]: finger speed in px/s when it left the car screen. */
    fun fling(g: MirrorGeometry, vx: Float, vy: Float) {
        if (!use(g)) return
        flingSpeed = ScreenPoint(vx, vy)
        pump()
    }

    fun pinch(g: MirrorGeometry, at: ScreenPoint?, factor: Float) {
        if (!factor.isFinite() || factor <= 0f || !use(g)) return
        this.factor = (this.factor * factor).coerceIn(MIN_FACTOR, MAX_FACTOR)
        pinchAt = at
        pump()
    }

    private fun use(g: MirrorGeometry): Boolean {
        if (!g.valid) return false
        if (geometry != g) reset() // rotated or resized: the old positions mean nothing
        geometry = g
        return true
    }

    private fun reset() {
        main.removeCallbacks(idleLift)
        generation++
        busy = false
        stroke = null
        moveX = 0f
        moveY = 0f
        flingSpeed = null
        factor = 1f
    }

    /** Sends the next gesture, if the last one is done. */
    private fun pump() {
        main.removeCallbacks(idleLift)
        if (busy) return
        val g = geometry ?: return
        val speed = flingSpeed
        when {
            factor != 1f -> if (stroke != null) lift() else sendPinch(g)
            abs(moveX) >= 1f || abs(moveY) >= 1f -> sendMove(g)
            speed != null -> sendFling(g, speed)
            stroke != null -> main.postDelayed(idleLift, IDLE_MS)
        }
    }

    private fun sendMove(g: MirrorGeometry) {
        val from = if (stroke != null) end else g.centre
        val to = g.clamp(ScreenPoint(from.x + moveX, from.y + moveY))
        val stepX = to.x - from.x
        val stepY = to.y - from.y
        if (abs(stepX) < 0.5f && abs(stepY) < 0.5f) {
            // Against the edge: lift and go on from the centre. From the centre nothing is left to try.
            if (stroke != null) {
                lift()
            } else {
                moveX = 0f
                moveY = 0f
            }
            return
        }
        moveX -= stepX
        moveY -= stepY
        sendFinger(from, to, STROKE_MS, keepDown = true)
    }

    private fun sendFling(g: MirrorGeometry, speed: ScreenPoint) {
        val from = if (stroke != null) end else g.centre
        val wantX = speed.x * STROKE_MS / 1000f
        val wantY = speed.y * STROKE_MS / 1000f
        val to = g.clamp(ScreenPoint(from.x + wantX, from.y + wantY))
        val want = abs(wantX) + abs(wantY)
        val room = if (want > 0f) (abs(to.x - from.x) + abs(to.y - from.y)) / want else 0f
        if (stroke != null && room < 0.25f) {
            lift() // too close to the edge to flick: start again from the centre
            return
        }
        flingSpeed = null
        if (want < 1f) {
            if (stroke != null) lift()
            return
        }
        // A shorter path gets less time, so the speed stays
        sendFinger(from, to, (STROKE_MS * room).toLong().coerceAtLeast(MIN_STROKE_MS), keepDown = false)
    }

    /** Lifts the finger after holding it still, so the app under it does not fling. */
    private fun lift() {
        if (stroke != null) sendFinger(end, end, LIFT_MS, keepDown = false)
    }

    private fun sendFinger(from: ScreenPoint, to: ScreenPoint, duration: Long, keepDown: Boolean) {
        val path = Path().apply {
            moveTo(from.x, from.y)
            if (to != from) lineTo(to.x, to.y)
        }
        val next = stroke?.continueStroke(path, 0, duration, keepDown)
            ?: StrokeDescription(path, 0, duration, keepDown)
        stroke = if (keepDown) next else null
        end = to
        send(next)
    }

    private fun sendPinch(g: MirrorGeometry) {
        val root = sqrt(factor)
        val base = minOf(g.screenWidth, g.screenHeight) * 0.25f
        val start = base / root
        val stop = base * root
        val reach = maxOf(start, stop)
        val at = g.clamp(pinchAt ?: g.centre)
        // Both fingers have to stay on the screen
        val inset = g.screenWidth / 20f + reach
        val x = if (inset * 2 < g.screenWidth) at.x.coerceIn(inset, g.screenWidth - inset) else g.centre.x
        factor = 1f
        val strokes = listOf(-1f, 1f).map { side ->
            val path = Path().apply {
                moveTo(x + side * start, at.y)
                lineTo(x + side * stop, at.y)
            }
            StrokeDescription(path, 0, PINCH_MS)
        }
        send(*strokes.toTypedArray())
    }

    private fun send(vararg strokes: StrokeDescription) {
        val gesture = GestureDescription.Builder().apply { strokes.forEach { addStroke(it) } }.build()
        val sent = generation
        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (sent != generation) return
                busy = false
                pump()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (sent == generation) reset()
            }
        }
        busy = true
        if (!dispatchGesture(gesture, callback, main)) reset()
    }

    companion object {
        private const val TAP_MS = 50L
        private const val STROKE_MS = 40L
        private const val MIN_STROKE_MS = 10L
        private const val LIFT_MS = 60L
        private const val IDLE_MS = 150L
        private const val PINCH_MS = 100L
        private const val MIN_FACTOR = 0.4f
        private const val MAX_FACTOR = 2.5f

        /** Non-null while the user has the service turned on. */
        var instance: MirrorTouchService? = null
            private set
    }
}
