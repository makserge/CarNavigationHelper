// Written from SPEC.md and public standards (W3C Web Audio API AnalyserNode, ISO 266 / IEC 61260-1 third-octave
// bands, MIDI note tuning); no third-party code.
package com.smsoft.carnavigationhelper.ui.viz

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Choreographer
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import com.smsoft.carnavigationhelper.viz.PcmSource
import com.smsoft.carnavigationhelper.viz.Spectrum

/**
 * Draws the LED spectrum and runs the frame loop itself (Choreographer), so Compose never recomposes per frame.
 * Frames run only while the lifecycle is RESUMED and the view is attached and visible.
 */
internal class SpectrumView(context: Context, source: PcmSource) : View(context), LedSink {
    private val spectrum = Spectrum(source)
    private val paint = Paint().apply { style = Paint.Style.FILL }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.SANS_SERIF
        color = 0x99FFFFFF.toInt()
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10f, context.resources.displayMetrics)
    }
    private val labelCentres = FloatArray(LedGeometry.LABEL_TEXT.size)
    private val labelWidths = FloatArray(LedGeometry.LABEL_TEXT.size) { labelPaint.measureText(LedGeometry.LABEL_TEXT[it]) }
    private val labelX = FloatArray(LedGeometry.LABEL_TEXT.size)
    private val labelShown = BooleanArray(LedGeometry.LABEL_TEXT.size)
    private var labelsFor = -1L
    private val choreographer = Choreographer.getInstance()
    private var canvasRef: Canvas? = null

    private var playingState = false
    private var resumed = false
    private var visible = false
    private var scheduled = false
    private var lastNanos = -1L
    private val pacer = FramePacer(FRAME_NANOS)
    private var observedLifecycle: Lifecycle? = null

    private val frameCallback = Choreographer.FrameCallback { nanos -> onFrame(nanos) }
    private val pollRunnable = Runnable { choreographer.postFrameCallback(frameCallback) }
    private val observer = LifecycleEventObserver { _, _ ->
        resumed = observedLifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
        refresh()
    }

    fun setPlaying(value: Boolean) {
        playingState = value
        refresh()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val lc = findViewTreeLifecycleOwner()?.lifecycle
        observedLifecycle = lc
        lc?.addObserver(observer)
        resumed = lc?.currentState?.isAtLeast(Lifecycle.State.RESUMED) ?: true
        visible = isShown
        refresh()
    }

    override fun onDetachedFromWindow() {
        observedLifecycle?.removeObserver(observer)
        observedLifecycle = null
        visible = false
        stop()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visible = isVisible && isAttachedToWindow
        refresh()
    }

    private fun refresh() {
        if (resumed && visible && isAttachedToWindow) {
            if (!scheduled) {
                scheduled = true
                lastNanos = -1L
                choreographer.postFrameCallback(frameCallback)
            }
        } else {
            stop()
        }
    }

    private fun stop() {
        choreographer.removeFrameCallback(frameCallback)
        removeCallbacks(pollRunnable)
        scheduled = false
    }

    private fun onFrame(nanos: Long) {
        if (!scheduled) return
        // lastNanos < 0: the first frame after a start or an idle pause is drawn at once
        if (lastNanos < 0) pacer.reset()
        if (!pacer.due(nanos)) {
            choreographer.postFrameCallback(frameCallback)
            return
        }
        val dt = if (lastNanos < 0) 0f else minOf(0.1f, (nanos - lastNanos) / 1e9f)
        lastNanos = nanos
        val density = resources.displayMetrics.density
        spectrum.frame(dt, (height - labelRowPx()) / density)
        invalidate()
        if (!spectrum.isIdle()) {
            choreographer.postFrameCallback(frameCallback)
        } else if (playingState) {
            lastNanos = -1L
            postDelayed(pollRunnable, POLL_MS)
        } else {
            scheduled = false
        }
    }

    override fun rect(left: Float, top: Float, right: Float, bottom: Float, color: Int) {
        paint.color = color
        canvasRef?.drawRect(left, top, right, bottom, paint)
    }

    private fun labelRowPx(): Float {
        val px = LedGeometry.LABEL_ROW_DP * resources.displayMetrics.density
        return if (height > 2 * px) px else 0f
    }

    /** Positions the labels again only when the width or the band count changed. */
    private fun layoutLabels() {
        val key = width.toLong() * 1000L + spectrum.count
        if (key == labelsFor) return
        labelsFor = key
        for (j in labelCentres.indices) {
            labelCentres[j] = LedGeometry.labelCentreX(
                LedGeometry.LABEL_HZ[j], spectrum.bandLower, spectrum.bandUpper, spectrum.count, width.toFloat(),
            )
        }
        LedGeometry.layoutLabels(
            labelCentres, labelWidths, LedGeometry.LABEL_IMPORTANCE, width.toFloat(),
            resources.displayMetrics.density * 2f, labelX, labelShown,
        )
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(LedGeometry.BLACK)
        val density = resources.displayMetrics.density
        val row = labelRowPx()
        val barH = height - row
        canvasRef = canvas
        LedGeometry.render(width.toFloat(), barH, density, spectrum.count, spectrum.value, spectrum.peak, this)
        canvasRef = null
        if (row > 0f) {
            layoutLabels()
            val fm = labelPaint.fontMetrics
            val baseline = barH + row / 2f - (fm.ascent + fm.descent) / 2f
            for (j in labelShown.indices) {
                if (labelShown[j]) canvas.drawText(LedGeometry.LABEL_TEXT[j], labelX[j], baseline, labelPaint)
            }
        }
    }

    private companion object {
        const val POLL_MS = 250L
        const val FRAME_NANOS = 40_000_000L // 25 fps
    }
}
