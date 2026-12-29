package com.treader.pdf.ui.reader

import android.animation.ValueAnimator
import android.content.Context
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.ScaleGestureDetector
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Adobe Acrobat-style pinch zoom (1.0x–4.0x) with simultaneous 2-finger X/Y panning,
 * seamless 1-finger panning when zoomed, animated double-tap zoom, and settled callback
 * for crisp hi-res page re-rendering.
 */
class ZoomLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    var scaleFactor = 1f
        private set

    private var dx = 0f
    private var dy = 0f

    private var prevFocusX = 0f
    private var prevFocusY = 0f
    private var isPinching = false
    private var sentCancelForPinch = false

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var lastPanX = 0f
    private var lastPanY = 0f
    private var isPanning = false
    private var panStarted = false
    private var childOwnsGesture = false
    private var velocityTracker: VelocityTracker? = null
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    var onVerticalFling: ((Int) -> Unit)? = null
    var onTransform: (() -> Unit)? = null

    private var downX = 0f
    private var downY = 0f
    private var zoomAnimator: ValueAnimator? = null
    private val settledRunnable = Runnable { onZoomSettled?.invoke(scaleFactor) }

    var interactionLocked: Boolean = false
    var isRecyclerScrolling: () -> Boolean = { false }
    var onZoomChanged: ((Float) -> Unit)? = null
    var onZoomSettled: ((Float) -> Unit)? = null
    /** Called when zoomed vertical pan overflows bounds so RecyclerView can scroll seamlessly. */
    var onVerticalOverflow: ((Int) -> Unit)? = null

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                if (interactionLocked) return false
                zoomAnimator?.cancel()
                removeCallbacks(settledRunnable)
                isPinching = true
                prevFocusX = detector.focusX
                prevFocusY = detector.focusY
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (interactionLocked) return false
                val prevScale = scaleFactor
                val rawNext = scaleFactor * detector.scaleFactor
                val nextScale = when {
                    rawNext < 1.0f -> 1f
                    rawNext > 4.0f -> 4.0f
                    else -> rawNext
                }

                val fx = detector.focusX
                val fy = detector.focusY
                val panX = fx - prevFocusX
                val panY = fy - prevFocusY
                prevFocusX = fx
                prevFocusY = fy

                val cx = width / 2f
                val cy = height / 2f
                val ratio = nextScale / prevScale.coerceAtLeast(0.01f)

                scaleFactor = nextScale
                if (scaleFactor <= 1.01f) {
                    scaleFactor = 1f
                    dx = 0f
                    dy = 0f
                    // Still allow scrolling smoothly when near 1x with 2 fingers
                    if (abs(panY) > 0.5f) {
                        onVerticalOverflow?.invoke((-panY).roundToInt())
                    }
                } else {
                    // Scale around midpoint + simultaneous 2-finger pan in both X and Y
                    dx = (dx - (fx - cx)) * ratio + (fx - cx) + panX
                    val targetDy = (dy - (fy - cy)) * ratio + (fy - cy) + panY
                    val maxDy = maxOffsetY(scaleFactor)
                    val clampedDy = targetDy.coerceIn(-maxDy, maxDy)
                    val overflowY = targetDy - clampedDy
                    dy = clampedDy
                    if (abs(overflowY) > 0.5f) {
                        onVerticalOverflow?.invoke((-overflowY / scaleFactor).roundToInt())
                    }
                }

                applyTransform()
                onZoomChanged?.invoke(scaleFactor)
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isPinching = false
                if (scaleFactor < 1.05f) {
                    scaleFactor = 1f
                    dx = 0f
                    dy = 0f
                    applyTransform()
                    onZoomChanged?.invoke(1f)
                }
                scheduleZoomSettled()
            }
        }
    ).apply {
        // Keep double-tap free for our smooth animated zoom
        isQuickScaleEnabled = false
    }

    private val doubleTapDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (interactionLocked || isPinching || isRecyclerScrolling()) return false
                if (abs(e.x - downX) > 48f || abs(e.y - downY) > 48f) return false

                if (scaleFactor > 1.25f) {
                    animateZoomTo(1f, 0f, 0f)
                } else {
                    val targetScale = 2.25f
                    val targetDx = ((width / 2f) - e.x) * (targetScale - 1f) * 0.85f
                    val targetDy = ((height / 2f) - e.y) * (targetScale - 1f) * 0.65f
                    animateZoomTo(targetScale, targetDx, targetDy)
                }
                return true
            }
        }
    )

    // A page view dragging a selection handle or note asks us not to steal the gesture
    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        childOwnsGesture = disallowIntercept
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (interactionLocked) return super.dispatchTouchEvent(ev)

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                activePointerId = ev.getPointerId(0)
                lastPanX = ev.x
                lastPanY = ev.y
                sentCancelForPinch = false
                isPinching = false
                isPanning = scaleFactor > 1.03f
                panStarted = false
                childOwnsGesture = false
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // Immediately reset panning state so transitioning 1 -> 2 fingers never jumps
                isPanning = false
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val upIdx = ev.actionIndex
                val upId = ev.getPointerId(upIdx)
                val newIdx = if (upIdx == 0) 1 else 0
                if (newIdx < ev.pointerCount) {
                    activePointerId = ev.getPointerId(newIdx)
                    lastPanX = ev.getX(newIdx)
                    lastPanY = ev.getY(newIdx)
                    prevFocusX = ev.getX(newIdx)
                    prevFocusY = ev.getY(newIdx)
                }
                if (upId == activePointerId) {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                }
                isPanning = scaleFactor > 1.03f && ev.pointerCount - 1 == 1
            }
        }

        // Always feed ScaleGestureDetector unconditionally so 2-finger pinch always registers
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
                isPanning = false
                activePointerId = MotionEvent.INVALID_POINTER_ID
                scheduleZoomSettled()
            }
            return true
        }

        // Screen coordinates for velocity: this view itself is not transformed
        velocityTracker?.addMovement(ev)
        doubleTapDetector.onTouchEvent(ev)

        val ending = ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL

        // Smooth 1-finger panning when zoomed in. Once it starts, the child is cancelled so the
        // RecyclerView does not scroll the same movement a second time.
        if (scaleFactor > 1.03f && ev.pointerCount == 1 && isPanning && ev.actionMasked == MotionEvent.ACTION_MOVE) {
            val idx = ev.findPointerIndex(activePointerId).takeIf { it >= 0 } ?: 0
            val curX = ev.getX(idx)
            val curY = ev.getY(idx)
            if (!panStarted && !childOwnsGesture &&
                (abs(curX - lastPanX) > touchSlop || abs(curY - lastPanY) > touchSlop)
            ) {
                panStarted = true
                if (!sentCancelForPinch) {
                    sentCancelForPinch = true
                    val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                }
            }
            if (panStarted) {
                val moveX = curX - lastPanX
                val moveY = curY - lastPanY
                lastPanX = curX
                lastPanY = curY

                dx += moveX
                val targetDy = dy + moveY
                val maxDy = maxOffsetY(scaleFactor)
                val clampedDy = targetDy.coerceIn(-maxDy, maxDy)
                val overflowY = targetDy - clampedDy
                dy = clampedDy
                applyTransform()

                if (abs(overflowY) > 0.5f) {
                    onVerticalOverflow?.invoke((-overflowY / scaleFactor).roundToInt())
                }
                return true
            }
        }

        val wasPanning = panStarted
        if (ending) {
            if (wasPanning && ev.actionMasked == MotionEvent.ACTION_UP) {
                velocityTracker?.let {
                    it.computeCurrentVelocity(1000)
                    if (abs(dy) >= maxOffsetY(scaleFactor) - 1f) {
                        onVerticalFling?.invoke((-it.yVelocity / scaleFactor).roundToInt())
                    }
                }
            }
            velocityTracker?.recycle()
            velocityTracker = null
            sentCancelForPinch = false
            isPinching = false
            isPanning = false
            panStarted = false
            activePointerId = MotionEvent.INVALID_POINTER_ID
        }

        if (wasPanning) return true
        return super.dispatchTouchEvent(ev)
    }

    fun resetZoom() {
        animateZoomTo(1f, 0f, 0f)
    }

    private fun scheduleZoomSettled() {
        removeCallbacks(settledRunnable)
        postDelayed(settledRunnable, 160L)
    }

    private fun animateZoomTo(targetScale: Float, targetDx: Float, targetDy: Float) {
        zoomAnimator?.cancel()
        removeCallbacks(settledRunnable)
        val startScale = scaleFactor
        val startDx = dx
        val startDy = dy
        val clampedDx = clampDx(targetDx, targetScale)
        val clampedDy = clampDy(targetDy, targetScale)

        zoomAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                scaleFactor = startScale + (targetScale - startScale) * f
                dx = startDx + (clampedDx - startDx) * f
                dy = startDy + (clampedDy - startDy) * f
                applyTransform()
                onZoomChanged?.invoke(scaleFactor)
                if (f >= 1f) scheduleZoomSettled()
            }
            start()
        }
    }

    private fun maxOffsetX(scale: Float): Float = (width * (scale - 1f)).coerceAtLeast(0f) / 2f
    private fun maxOffsetY(scale: Float): Float = (height * (scale - 1f)).coerceAtLeast(0f) / 2f

    private fun clampDx(value: Float, scale: Float): Float {
        val m = maxOffsetX(scale)
        return value.coerceIn(-m, m)
    }

    private fun clampDy(value: Float, scale: Float): Float {
        val m = maxOffsetY(scale)
        return value.coerceIn(-m, m)
    }

    private fun applyTransform() {
        // Selection handles are redrawn so they keep the same size on screen
        onTransform?.invoke()
        val child = getChildAt(0) ?: return
        dx = clampDx(dx, scaleFactor)
        dy = clampDy(dy, scaleFactor)
        child.scaleX = scaleFactor
        child.scaleY = scaleFactor
        child.translationX = dx
        child.translationY = dy
    }
}
