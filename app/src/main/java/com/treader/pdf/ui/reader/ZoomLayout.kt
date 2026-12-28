package com.treader.pdf.ui.reader

import android.content.Context
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * Supports BOTH:
 * - Two-finger pinch zoom (1.0x to 4.0x)
 * - Safe double-tap zoom (only when NOT scrolling!)
 * Never triggers accidental zoom during vertical single-thumb scrolling.
 */
class ZoomLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    var scaleFactor = 1f
        private set

    private var dx = 0f
    private var lastPanX = 0f
    private var isTwoFingerZooming = false
    private var isHorizontalPanning = false
    private var downX = 0f
    private var downY = 0f

    var interactionLocked: Boolean = false
    var isRecyclerScrolling: () -> Boolean = { false }
    var onZoomChanged: ((Float) -> Unit)? = null

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (interactionLocked) return false
                val next = (scaleFactor * detector.scaleFactor).coerceIn(1f, 4.0f)
                scaleFactor = if (next < 1.05f) 1f else next
                if (scaleFactor == 1f) dx = 0f
                applyTransform()
                onZoomChanged?.invoke(scaleFactor)
                return true
            }
        }
    )

    private val doubleTapDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (interactionLocked || isRecyclerScrolling()) return false
                // Guard against fast scroll taps far apart
                if (abs(e.x - downX) > 48f || abs(e.y - downY) > 48f) return false
                if (scaleFactor > 1.25f) {
                    resetZoom()
                } else {
                    scaleFactor = 2.1f
                    // Shift X slightly toward tap point
                    val centerOffset = (width / 2f) - e.x
                    dx = centerOffset * (scaleFactor - 1f) * 0.5f
                    applyTransform()
                    onZoomChanged?.invoke(scaleFactor)
                }
                return true
            }
        }
    )

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (interactionLocked) return false
        if (ev.pointerCount >= 2) {
            isTwoFingerZooming = true
            return true
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (interactionLocked) return false
        scaleDetector.onTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            isTwoFingerZooming = false
        }
        return true
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (interactionLocked) return super.dispatchTouchEvent(ev)

        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            downX = ev.x
            downY = ev.y
        }

        // Two-finger pinch zoom works anytime
        if (ev.pointerCount >= 2) {
            scaleDetector.onTouchEvent(ev)
            isTwoFingerZooming = true
            val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
            return true
        }

        if (isTwoFingerZooming) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                isTwoFingerZooming = false
            }
            return true
        }

        // Safe double-tap detection
        doubleTapDetector.onTouchEvent(ev)

        // Smooth horizontal panning when zoomed in
        if (scaleFactor > 1.05f && ev.pointerCount == 1) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastPanX = ev.x
                    isHorizontalPanning = true
                }
                MotionEvent.ACTION_MOVE -> if (isHorizontalPanning) {
                    dx += (ev.x - lastPanX)
                    lastPanX = ev.x
                    applyTransform()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> isHorizontalPanning = false
            }
        }

        return super.dispatchTouchEvent(ev)
    }

    fun resetZoom() {
        scaleFactor = 1f
        dx = 0f
        isTwoFingerZooming = false
        applyTransform()
        onZoomChanged?.invoke(1f)
    }

    private fun applyTransform() {
        val child = getChildAt(0) ?: return
        val maxDx = (width * (scaleFactor - 1f)) / 2f
        dx = dx.coerceIn(-maxDx, maxDx)
        child.scaleX = scaleFactor
        child.scaleY = scaleFactor
        child.translationX = dx
        child.translationY = 0f
    }
}
