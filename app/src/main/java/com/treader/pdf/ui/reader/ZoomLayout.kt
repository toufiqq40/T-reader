package com.treader.pdf.ui.reader

import android.animation.ValueAnimator
import android.content.Context
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * Reliable 2-finger pinch zoom (1.0x–4.0x) + smooth animated double-tap zoom.
 * Always feeds ScaleGestureDetector every touch event so two-finger pinch works
 * immediately and smoothly around the fingers' midpoint.
 */
class ZoomLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    var scaleFactor = 1f
        private set

    private var dx = 0f
    private var lastPanX = 0f
    private var isPinching = false
    private var sentCancelForPinch = false
    private var isPanning = false
    private var downX = 0f
    private var downY = 0f
    private var zoomAnimator: ValueAnimator? = null

    var interactionLocked: Boolean = false
    var isRecyclerScrolling: () -> Boolean = { false }
    var onZoomChanged: ((Float) -> Unit)? = null

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                if (interactionLocked) return false
                zoomAnimator?.cancel()
                isPinching = true
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (interactionLocked) return false
                val prevScale = scaleFactor
                val next = (scaleFactor * detector.scaleFactor).coerceIn(1f, 4.0f)
                scaleFactor = if (next < 1.04f) 1f else next

                if (scaleFactor == 1f) {
                    dx = 0f
                } else {
                    val focusOffset = (width / 2f) - detector.focusX
                    val ratio = scaleFactor / prevScale.coerceAtLeast(0.1f)
                    dx = dx * ratio + focusOffset * (ratio - 1f) * 0.6f
                }
                applyTransform()
                onZoomChanged?.invoke(scaleFactor)
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isPinching = false
                sentCancelForPinch = false
            }
        }
    )

    private val doubleTapDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (interactionLocked || isPinching || isRecyclerScrolling()) return false
                if (abs(e.x - downX) > 48f || abs(e.y - downY) > 48f) return false

                if (scaleFactor > 1.25f) {
                    animateZoomTo(1f, 0f)
                } else {
                    val targetScale = 2.2f
                    val centerOffset = (width / 2f) - e.x
                    val targetDx = centerOffset * (targetScale - 1f) * 0.55f
                    animateZoomTo(targetScale, targetDx)
                }
                return true
            }
        }
    )

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (interactionLocked) return super.dispatchTouchEvent(ev)

        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            downX = ev.x
            downY = ev.y
            sentCancelForPinch = false
            isPinching = false
        }

        // ALWAYS feed ScaleGestureDetector so 2-finger pinch registers reliably!
        scaleDetector.onTouchEvent(ev)

        if (ev.pointerCount >= 2 || isPinching || scaleDetector.isInProgress) {
            if (!sentCancelForPinch) {
                sentCancelForPinch = true
                val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                super.dispatchTouchEvent(cancel)
                cancel.recycle()
            }
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                isPinching = false
                sentCancelForPinch = false
            }
            return true
        }

        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            sentCancelForPinch = false
            isPinching = false
            isPanning = false
        }

        doubleTapDetector.onTouchEvent(ev)

        if (scaleFactor > 1.05f && ev.pointerCount == 1) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastPanX = ev.x
                    isPanning = true
                }
                MotionEvent.ACTION_MOVE -> if (isPanning) {
                    dx += (ev.x - lastPanX)
                    lastPanX = ev.x
                    applyTransform()
                }
            }
        }

        return super.dispatchTouchEvent(ev)
    }

    fun resetZoom() {
        animateZoomTo(1f, 0f)
    }

    private fun animateZoomTo(targetScale: Float, targetDx: Float) {
        zoomAnimator?.cancel()
        val startScale = scaleFactor
        val startDx = dx
        val clampedTargetDx = clampDx(targetDx, targetScale)

        zoomAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                scaleFactor = startScale + (targetScale - startScale) * f
                dx = startDx + (clampedTargetDx - startDx) * f
                applyTransform()
                onZoomChanged?.invoke(scaleFactor)
            }
            start()
        }
    }

    private fun clampDx(value: Float, scale: Float): Float {
        val maxDx = (width * (scale - 1f)) / 2f
        return value.coerceIn(-maxDx, maxDx)
    }

    private fun applyTransform() {
        val child = getChildAt(0) ?: return
        dx = clampDx(dx, scaleFactor)
        child.scaleX = scaleFactor
        child.scaleY = scaleFactor
        child.translationX = dx
        child.translationY = 0f
    }
}
