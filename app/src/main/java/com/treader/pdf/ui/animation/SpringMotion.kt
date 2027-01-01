package com.treader.pdf.ui.animation

import android.app.Activity
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.treader.pdf.R
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Physics-spring motion system (Material motion physics tokens, expressive-leaning).
 *
 * Hand-rolled on Choreographer: every animation step is driven by the real vsync
 * timestamps, so motion is automatically as smooth as the display (120 Hz panels
 * get twice the samples, each integrating the same physical spring). Springs are
 * interruptible — retargeting keeps the current velocity, so fingers can grab a
 * moving element mid-flight with no jump. Only render-node properties
 * (translation/scale/alpha) are touched: no layout passes, no allocations per
 * frame beyond the integrator's scalars. Zero dependencies.
 *
 * Spatial springs (position/size) overshoot slightly and settle; effects springs
 * (alpha) are critically damped and never overshoot, per Material's system.
 */
data class SpringSpec(val stiffness: Float, val dampingRatio: Float) {
    init {
        require(stiffness > 0f) { "stiffness must be positive" }
        require(dampingRatio >= 0f) { "dampingRatio must be non-negative" }
    }

    companion object {
        /** Small components (presses, pops): fast with a playful settle. ζ=0.6, k=800. */
        val FAST_SPATIAL = SpringSpec(800f, 0.6f)

        /** Panels, bars, sheets: the default premium spring. ζ=0.8, k=380. */
        val DEFAULT_SPATIAL = SpringSpec(380f, 0.8f)

        /** Small effects (alpha/color): critically damped, fastest. ζ=1, k=3800. */
        val FAST_EFFECTS = SpringSpec(3800f, 1f)

        /** Default effects. ζ=1, k=1600. */
        val DEFAULT_EFFECTS = SpringSpec(1600f, 1f)

    }
}

/**
 * One scalar spring: value/velocity integrate toward [target] under
 * F = -k(x - target) - c·v with c = 2ζ√k (unit mass). Sem-implicit Euler at
 * substeps of at most 4 ms keeps it stable and accurate from 60 Hz to 120 Hz+
 * and when the frame time varies (jank, background tab). Pure math: unit-testable.
 */
class SpringValue(initial: Float, var spec: SpringSpec) {
    var value: Float = initial
    var velocity: Float = 0f
    var target: Float = initial

    /** Rest tolerances in this spring's units (px for translations, 0..1 for alpha…). */
    var positionEpsilon: Float = 0.5f
    var velocityEpsilon: Float = 8f

    val atRest: Boolean
        get() = abs(value - target) <= positionEpsilon && abs(velocity) <= velocityEpsilon

    fun step(dtSeconds: Float) {
        if (dtSeconds <= 0f) return
        val steps = ceil(dtSeconds / MAX_STEP_SECONDS).toInt().coerceAtLeast(1)
        val h = dtSeconds / steps
        val damping = 2f * spec.dampingRatio * sqrt(spec.stiffness)
        val stiffness = spec.stiffness
        repeat(steps) {
            val acceleration = -stiffness * (value - target) - damping * velocity
            velocity += acceleration * h
            value += velocity * h
        }
        if (atRest) {
            value = target
            velocity = 0f
        }
    }

    /** Teleports value and target together, zeroing velocity (used on gesture grabs). */
    fun snapTo(newValue: Float) {
        value = newValue
        target = newValue
        velocity = 0f
    }

    companion object {
        private const val MAX_STEP_SECONDS = 0.004f
    }
}

/** Drives a [SpringValue] on [Choreographer] frames until it rests. */
class SpringAnimator(
    private val spring: SpringValue,
    private val onUpdate: (Float) -> Unit,
    private val onEnd: (() -> Unit)? = null
) {
    private var running = false
    private var lastFrameNanos = 0L

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            if (lastFrameNanos != 0L) {
                val dt = ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f)
                    .coerceIn(0f, MAX_DT_SECONDS)
                spring.step(dt)
                onUpdate(spring.value)
            }
            lastFrameNanos = frameTimeNanos
            if (spring.atRest) {
                running = false
                onEnd?.invoke()
            } else if (running) {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    fun start() {
        if (running) return
        running = true
        lastFrameNanos = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    fun cancel() {
        if (!running) return
        running = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    /** Retargets (keeping velocity) and runs; if already resting at [target], applies instantly. */
    fun animateTo(target: Float) {
        spring.target = target
        if (spring.atRest) {
            onUpdate(spring.value)
            onEnd?.invoke()
        } else {
            start()
        }
    }

    companion object {
        private const val MAX_DT_SECONDS = 0.05f
    }
}

/** True when the user has disabled animations system-wide (animator duration scale = 0). */
fun animationsDisabled(context: Context): Boolean = try {
    Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f
    ) == 0f
} catch (_: Exception) {
    false
}

/** Asks the window for the fastest available refresh rate (120 Hz on capable panels, API 30+). */
fun Activity.requestHighRefreshRate() {
    if (Build.VERSION.SDK_INT >= 30) {
        val params: WindowManager.LayoutParams = window.attributes
        params.preferredRefreshRate = 120f
        window.attributes = params
    }
}

/**
 * Per-view spring bundle: one [SpringValue] per render-node property, created lazily
 * from the view's current property values. Retargeting a property cancels only that
 * property's animator; [cancelAll] stops everything (recycle/grab paths).
 */
class ViewSpring(private val view: View) {

    private var txSpring: SpringValue? = null
    private var tySpring: SpringValue? = null
    private var alphaSpring: SpringValue? = null
    private var scaleSpring: SpringValue? = null

    private var txAnimator: SpringAnimator? = null
    private var tyAnimator: SpringAnimator? = null
    private var alphaAnimator: SpringAnimator? = null
    private var scaleAnimator: SpringAnimator? = null

    private fun obtain(
        existing: SpringValue?,
        initial: Float,
        spec: SpringSpec,
        positionEpsilon: Float,
        velocityEpsilon: Float
    ): SpringValue {
        val spring = existing ?: SpringValue(initial, spec).apply {
            this.positionEpsilon = positionEpsilon
            this.velocityEpsilon = velocityEpsilon
        }
        spring.spec = spec
        return spring
    }

    fun translationXTo(
        target: Float,
        spec: SpringSpec = SpringSpec.DEFAULT_SPATIAL,
        onEnd: (() -> Unit)? = null
    ) {
        val spring = obtain(txSpring, view.translationX, spec, 0.5f, 8f)
        txSpring = spring
        txAnimator?.cancel()
        if (animationsDisabled(view.context)) {
            spring.snapTo(target)
            view.translationX = target
            onEnd?.invoke()
            return
        }
        val animator = SpringAnimator(spring, { view.translationX = it }, onEnd)
        txAnimator = animator
        animator.animateTo(target)
    }

    fun translationYTo(
        target: Float,
        spec: SpringSpec = SpringSpec.DEFAULT_SPATIAL,
        onEnd: (() -> Unit)? = null
    ) {
        val spring = obtain(tySpring, view.translationY, spec, 0.5f, 8f)
        tySpring = spring
        tyAnimator?.cancel()
        if (animationsDisabled(view.context)) {
            spring.snapTo(target)
            view.translationY = target
            onEnd?.invoke()
            return
        }
        val animator = SpringAnimator(spring, { view.translationY = it }, onEnd)
        tyAnimator = animator
        animator.animateTo(target)
    }

    fun alphaTo(
        target: Float,
        spec: SpringSpec = SpringSpec.DEFAULT_EFFECTS,
        onEnd: (() -> Unit)? = null
    ) {
        val spring = obtain(alphaSpring, view.alpha, spec, 0.002f, 0.02f)
        alphaSpring = spring
        alphaAnimator?.cancel()
        if (animationsDisabled(view.context)) {
            spring.snapTo(target)
            view.alpha = target
            onEnd?.invoke()
            return
        }
        val animator = SpringAnimator(spring, { view.alpha = it }, onEnd)
        alphaAnimator = animator
        animator.animateTo(target)
    }

    fun scaleTo(
        target: Float,
        spec: SpringSpec = SpringSpec.FAST_SPATIAL,
        onEnd: (() -> Unit)? = null
    ) {
        val spring = obtain(scaleSpring, view.scaleX, spec, 0.0008f, 0.02f)
        scaleSpring = spring
        scaleAnimator?.cancel()
        if (animationsDisabled(view.context)) {
            spring.snapTo(target)
            view.scaleX = target
            view.scaleY = target
            onEnd?.invoke()
            return
        }
        val animator = SpringAnimator(spring, { value ->
            view.scaleX = value
            view.scaleY = value
        }, onEnd)
        scaleAnimator = animator
        animator.animateTo(target)
    }

    /** Scales/fades the view in from [fromScale] with the fast expressive spring. */
    fun popIn(fromScale: Float = 0.85f, spec: SpringSpec = SpringSpec.FAST_SPATIAL) {
        val scale = obtain(scaleSpring, fromScale, spec, 0.0008f, 0.02f)
        scaleSpring = scale
        val alpha = obtain(alphaSpring, 0f, SpringSpec.DEFAULT_EFFECTS, 0.002f, 0.02f)
        alphaSpring = alpha
        scaleAnimator?.cancel()
        alphaAnimator?.cancel()
        if (animationsDisabled(view.context)) {
            scale.snapTo(1f)
            alpha.snapTo(1f)
            view.scaleX = 1f
            view.scaleY = 1f
            view.alpha = 1f
            return
        }
        scale.snapTo(fromScale)
        alpha.snapTo(0f)
        view.scaleX = fromScale
        view.scaleY = fromScale
        view.alpha = 0f
        val scaleAnimator = SpringAnimator(scale, { value ->
            view.scaleX = value
            view.scaleY = value
        })
        this.scaleAnimator = scaleAnimator
        scaleAnimator.animateTo(1f)
        val alphaAnimator = SpringAnimator(alpha, { view.alpha = it })
        this.alphaAnimator = alphaAnimator
        alphaAnimator.animateTo(1f)
    }

    /** Scales/fades out, then hides the view (next [popIn] resets the transform). */
    fun popOutThenGone(toScale: Float = 0.88f) {
        if (view.visibility == View.GONE || animationsDisabled(view.context)) {
            cancelAll()
            view.visibility = View.GONE
            return
        }
        scaleTo(toScale, SpringSpec.FAST_SPATIAL)
        alphaTo(0f, SpringSpec.FAST_EFFECTS) { view.visibility = View.GONE }
    }

    fun cancelAll() {
        txAnimator?.cancel()
        tyAnimator?.cancel()
        alphaAnimator?.cancel()
        scaleAnimator?.cancel()
    }

    /**
     * Teleports a property (and its spring) to [value] — for entry choreography where
     * the start transform is set by hand before springing to rest (slide-ins, grabs).
     */
    fun resetTranslationX(value: Float) {
        txAnimator?.cancel()
        val spring = txSpring ?: SpringValue(value, SpringSpec.DEFAULT_SPATIAL).apply {
            positionEpsilon = 0.5f
            velocityEpsilon = 8f
        }
        spring.snapTo(value)
        txSpring = spring
        view.translationX = value
    }

    fun resetTranslationY(value: Float) {
        tyAnimator?.cancel()
        val spring = tySpring ?: SpringValue(value, SpringSpec.DEFAULT_SPATIAL).apply {
            positionEpsilon = 0.5f
            velocityEpsilon = 8f
        }
        spring.snapTo(value)
        tySpring = spring
        view.translationY = value
    }

    fun resetAlpha(value: Float) {
        alphaAnimator?.cancel()
        val spring = alphaSpring ?: SpringValue(value, SpringSpec.DEFAULT_EFFECTS).apply {
            positionEpsilon = 0.002f
            velocityEpsilon = 0.02f
        }
        spring.snapTo(value)
        alphaSpring = spring
        view.alpha = value
    }
}

/**
 * Tag key for the per-view [ViewSpring]. A view tag (rather than a
 * WeakHashMap<View, ViewSpring>) is used because ViewSpring strongly references
 * its view: as a map value it would keep the map's key alive forever, defeating
 * the weak keys. The tag lives and dies with the view itself.
 *
 * It has to be a *resource* id: `View.setTag(int, Object)` throws
 * "The key must be an application-specific resource id" for anything whose package byte
 * is 0 — which is every value `View.generateViewId()` returns. That failure used to kill
 * the app on the first springed press of the home screen.
 */
private val SpringTagId: Int by lazy { R.id.tag_view_spring }

/** The shared [ViewSpring] for this view (one per view, dies with it). Main-thread only. */
fun View.spring(): ViewSpring {
    (getTag(SpringTagId) as? ViewSpring)?.let { return it }
    val created = ViewSpring(this)
    setTag(SpringTagId, created)
    return created
}

/** Springy scale+fade entrance for this view (see [ViewSpring.popIn]). */
fun View.popIn(fromScale: Float = 0.85f) {
    spring().popIn(fromScale)
}

/**
 * Tactile press feedback: the view springs down to [downScale] on touch-down and
 * springs back with a slight overshoot on release. Non-consuming: clicks and
 * ripples behave exactly as before.
 */
fun View.applyPressSpring(downScale: Float = 0.93f) {
    val spring = spring()
    setOnTouchListener { _, ev ->
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> spring.scaleTo(downScale, SpringSpec.FAST_SPATIAL)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                spring.scaleTo(1f, SpringSpec.FAST_SPATIAL)
        }
        false
    }
}
