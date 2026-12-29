package com.treader.pdf.ui

import android.os.Build
import android.view.View
import android.view.ViewPropertyAnimator
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator

/** Shared, deliberately restrained motion for reader chrome and home-screen controls. */
object UiMotion {
    const val CHROME_DURATION_MS = 360L
    const val ZOOM_DURATION_MS = 360L
    const val SLOW_ZOOM_DURATION_MS = 520L

    val springInterpolator = Interpolator { t -> MotionMath.spring(t) }
    val smoothInterpolator = DecelerateInterpolator(1.35f)

    fun View.springAnimate(durationMs: Long = CHROME_DURATION_MS): ViewPropertyAnimator =
        animate().setDuration(durationMs).setInterpolator(springInterpolator)

    /**
     * Requests the fastest useful frame rate on Android 15+, where View frame-rate voting was
     * introduced. The system still chooses the actual display mode and may keep 60 Hz for
     * power, accessibility, or rendering reasons.
     */
    fun View.requestHighFrameRate() {
        if (Build.VERSION.SDK_INT < 35) return
        try {
            requestedFrameRate = 120f
        } catch (_: LinkageError) {
            // Some vendor implementations expose an incomplete API-35 surface.
        } catch (_: RuntimeException) {
            // A refused frame-rate request must never interrupt reading.
        }
    }
}
