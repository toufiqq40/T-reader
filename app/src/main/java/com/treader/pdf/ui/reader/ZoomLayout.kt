package com.treader.pdf.ui.reader

import android.content.Context
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.ScaleGestureDetector
import android.widget.FrameLayout
import com.treader.pdf.ui.animation.SpringAnimator
import com.treader.pdf.ui.animation.SpringValue
import com.treader.pdf.ui.animation.SpringSpec
import com.treader.pdf.ui.animation.animationsDisabled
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
    // Raw 48f was 48 *pixels*: on a 420dpi phone that is only ~7mm, so ordinary double taps
    // slightly off the first tap were ignored. 24dp is the same physical size on any screen.
    private val doubleTapTolerancePx = 24f * resources.displayMetrics.density
    var onVerticalFling: ((Int) -> Unit)? = null

    private var downX = 0f
    private var downY = 0f

    // Double-tap zoom settles on physics springs (Choreographer-driven, so it runs at
    // the display's vsync rate — 120 steps/s on 120 Hz panels). Near-critically damped:
    // a fast, premium settle with no nauseating overshoot of the page content.
    private val zoomSpec = SpringSpec(320f, 0.9f)
    private val zoomScaleSpring = SpringValue(1f, zoomSpec).apply {
        positionEpsilon = 0.0012f
        velocityEpsilon = 0.004f
    }
    private val zoomDxSpring = SpringValue(0f, zoomSpec)
    private val zoomDySpring = SpringValue(0f, zoomSpec)
    private var zoomScaleAnimator: SpringAnimator? = null
    private var zoomDxAnimator: SpringAnimator? = null
    private var zoomDyAnimator: SpringAnimator? = null
    private val settledRunnable = Runnable { onZoomSettled?.invoke(scaleFactor) }

    var interactionLocked: Boolean = false
    var isRecyclerScrolling: () -> Boolean = { false }
    var onZoomChanged: ((Float) -> Unit)? = null
    /** Fired whenever the page transform is applied (pinch, pan, fling, settle). */
    var onUserInteracted: (() -> Unit)? = null
    var onZoomSettled: ((Float) -> Unit)? = null
    /** Called when zoomed vertical pan overflows bounds so RecyclerView can scroll seamlessly. */
    var onVerticalOverflow: ((Int) -> Unit)? = null

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                if (interactionLocked) return false
                cancelZoomAnimation()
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
                if (abs(e.x - downX) > doubleTapTolerancePx || abs(e.y - downY) > doubleTapTolerancePx) return false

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

    /**
     * Smoothly zooms in (never out) so the point at ([focusX], [focusY]) in this layout's
     * coordinates ends up at ([desiredXFraction] * width, [desiredYFraction] * height).
     * Used when a text-selection handle is grabbed: the page magnifies around the fingertip
     * so the word under the handle is readable. Returns true if an animation was started.
     */
    fun zoomToFocus(focusX: Float, focusY: Float, targetScale: Float, desiredXFraction: Float = 0.5f, desiredYFraction: Float = 0.42f): Boolean {
        if (interactionLocked || width <= 0 || height <= 0) return false
        val target = targetScale.coerceIn(1f, 4f)
        if (scaleFactor >= target - 0.02f) return false
        val ratio = target / scaleFactor.coerceAtLeast(0.01f)
        val newDx = targetTranslation(focusX, width / 2f, dx, ratio, width * desiredXFraction)
        val newDy = targetTranslation(focusY, height / 2f, dy, ratio, height * desiredYFraction)
        animateZoomTo(target, newDx, newDy)
        return true
    }

    companion object {
        /**
         * Translation that keeps a focus point at a chosen screen position while scaling.
         * Mapping is screen = pivot + (child - pivot) * scale + translation, so relative to
         * the pivot the focus sits at (focus - pivot - oldTranslation) * ratio after zooming;
         * placing that at (desired - pivot) gives the formula below.
         */
        fun targetTranslation(focus: Float, pivot: Float, oldTranslation: Float, ratio: Float, desired: Float): Float =
            (desired - pivot) - (focus - pivot - oldTranslation) * ratio
    }

    private fun scheduleZoomSettled() {
        removeCallbacks(settledRunnable)
        postDelayed(settledRunnable, 160L)
    }

    /** Stops any running zoom spring and re-syncs the springs to the live transform. */
    private fun cancelZoomAnimation() {
        zoomScaleAnimator?.cancel()
        zoomDxAnimator?.cancel()
        zoomDyAnimator?.cancel()
        zoomScaleSpring.snapTo(scaleFactor)
        zoomDxSpring.snapTo(dx)
        zoomDySpring.snapTo(dy)
    }

    private fun animateZoomTo(targetScale: Float, targetDx: Float, targetDy: Float) {
        if (width <= 0 || height <= 0) return
        removeCallbacks(settledRunnable)
        val clampedDx = clampDx(targetDx, targetScale)
        val clampedDy = clampDy(targetDy, targetScale)

        if (animationsDisabled(context)) {
            cancelZoomAnimation()
            scaleFactor = targetScale
            dx = clampedDx
            dy = clampedDy
            applyTransform()
            onZoomChanged?.invoke(scaleFactor)
            scheduleZoomSettled()
            return
        }

        // Start each spring from the live transform (a pinch may have moved it since).
        zoomScaleSpring.value = scaleFactor
        zoomScaleSpring.velocity = 0f
        zoomDxSpring.value = dx
        zoomDxSpring.velocity = 0f
        zoomDySpring.value = dy
        zoomDySpring.velocity = 0f
        zoomScaleAnimator?.cancel()
        zoomDxAnimator?.cancel()
        zoomDyAnimator?.cancel()

        zoomScaleAnimator = SpringAnimator(
            zoomScaleSpring,
            { value ->
                scaleFactor = value
                applyTransform()
                onZoomChanged?.invoke(value)
            },
            { scheduleZoomSettled() }
        )
        zoomScaleAnimator?.animateTo(targetScale)
        zoomDxAnimator = SpringAnimator(zoomDxSpring, { value ->
            dx = value
            applyTransform()
        })
        zoomDxAnimator?.animateTo(clampedDx)
        zoomDyAnimator = SpringAnimator(zoomDySpring, { value ->
            dy = value
            applyTransform()
        })
        zoomDyAnimator?.animateTo(clampedDy)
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
        // No per-frame invalidate loop here: assigning scale/translation already invalidates
        // the child, and the old loop additionally invalidated every visible page per frame.
        val child = getChildAt(0) ?: return
        dx = clampDx(dx, scaleFactor)
        dy = clampDy(dy, scaleFactor)
        child.scaleX = scaleFactor
        child.scaleY = scaleFactor
        child.translationX = dx
        child.translationY = dy
        onUserInteracted?.invoke()
    }
}
