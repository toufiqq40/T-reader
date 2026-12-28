package com.treader.pdf.ui.reader

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.FrameLayout

/**
 * Bulletproof pinch-to-zoom wrapper:
 * - Strictly requires TWO fingers (pointerCount >= 2) to zoom — NEVER triggers
 *   accidental auto-zoom while scrolling vertically with one thumb!
 * - At 1.0x zoom, every single-finger touch passes straight through untouched to
 *   RecyclerView for native 120Hz scrolling.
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

    var interactionLocked: Boolean = false
    var onZoomChanged: ((Float) -> Unit)? = null

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (interactionLocked) return false
                val next = (scaleFactor * detector.scaleFactor).coerceIn(1f, 3.5f)
                scaleFactor = if (next < 1.04f) 1f else next
                if (scaleFactor == 1f) dx = 0f
                applyTransform()
                onZoomChanged?.invoke(scaleFactor)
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

        // Allow two-finger pinch zoom anywhere without fighting RecyclerView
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

        // Only allow horizontal X-pan when already zoomed in (>1.05x);
        // vertical scrolling ALWAYS flows naturally through RecyclerView!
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
        // Never apply translationY to the RecyclerView — let it scroll natively!
        child.translationY = 0f
    }
}
