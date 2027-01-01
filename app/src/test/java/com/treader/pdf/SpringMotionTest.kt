package com.treader.pdf

import com.treader.pdf.ui.animation.SpringSpec
import com.treader.pdf.ui.animation.SpringValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The spring integrator behind all UI motion: simulated at 120 Hz (1/120 steps),
 * exactly how the Choreographer driver feeds it on a 120 Hz panel.
 */
class SpringMotionTest {

    private fun spring(spec: SpringSpec, from: Float, to: Float): SpringValue =
        SpringValue(from, spec).apply {
            target = to
            positionEpsilon = 0.001f
            velocityEpsilon = 0.01f
        }

    /** Steps at 120 Hz until rest (or [maxSeconds]); returns every visited value. */
    private fun simulate(spring: SpringValue, maxSeconds: Float = 4f): List<Float> {
        val out = ArrayList<Float>()
        val dt = 1f / 120f
        var t = 0f
        while (t < maxSeconds && !spring.atRest) {
            spring.step(dt)
            out.add(spring.value)
            t += dt
        }
        return out
    }

    @Test
    fun criticallyDampedEffectsSpringNeverOvershoots() {
        val s = spring(SpringSpec.DEFAULT_EFFECTS, 0f, 1f)
        val path = simulate(s)
        assertTrue("settled", s.atRest)
        assertEquals(1f, s.value, 0f)
        assertTrue("no overshoot past target", path.max() <= 1.0001f)
    }

    @Test
    fun fastSpatialSpringOvershootsPlayfullyThenSettles() {
        val s = spring(SpringSpec.FAST_SPATIAL, 0f, 1f)
        val path = simulate(s)
        assertTrue("settled", s.atRest)
        assertEquals(1f, s.value, 0f)
        // ζ=0.6 overshoots ~10%: a visible but controlled pop.
        assertTrue("overshoot present: max=${path.max()}", path.max() in 1.03f..1.30f)
    }

    @Test
    fun defaultSpatialSpringHasSlightPremiumOvershoot() {
        val s = spring(SpringSpec.DEFAULT_SPATIAL, 0f, 100f)
        val path = simulate(s)
        assertTrue("settled", s.atRest)
        assertEquals(100f, s.value, 0f)
        // ζ=0.8 overshoots ~1.5%: the subtle premium settle, never bouncy.
        val max = path.max()
        assertTrue("slight overshoot: max=$max", max in 100.2f..104f)
    }

    @Test
    fun settlesQuicklyAt120Hz() {
        val s = spring(SpringSpec.DEFAULT_SPATIAL, 0f, 120f)
        simulate(s)
        assertTrue("resting well within the simulation window", s.atRest)
        assertEquals(120f, s.value, 0f)
        assertEquals(0f, s.velocity, 0f)
    }

    @Test
    fun retargetMidFlightKeepsVelocityAndContinuity() {
        val s = spring(SpringSpec.DEFAULT_SPATIAL, 0f, 100f)
        val dt = 1f / 120f
        repeat(15) { s.step(dt) } // ~0.125s in: moving fast toward 100
        val valueAtGrab = s.value
        val velocityAtGrab = s.velocity
        assertTrue("should be moving", velocityAtGrab > 0f)

        s.target = 0f // finger grabs the element mid-flight and throws it back
        s.step(dt)
        // No jump: the next position continues from the grab point in the original
        // direction (velocity is preserved across retargeting), then decel takes over.
        assertTrue(
            "continuous motion after retarget: ${s.value} vs $valueAtGrab",
            s.value > valueAtGrab
        )
        val path = simulate(s)
        assertTrue("eventually settles at the new target", s.atRest && s.value == 0f)
        assertTrue(path.isNotEmpty())
    }

    @Test
    fun snapToTeleportsWithoutVelocity() {
        val s = spring(SpringSpec.DEFAULT_SPATIAL, 0f, 100f)
        repeat(10) { s.step(1f / 120f) }
        s.snapTo(42f)
        assertEquals(42f, s.value, 0f)
        assertEquals(42f, s.target, 0f)
        assertEquals(0f, s.velocity, 0f)
        assertTrue(s.atRest)
    }

    @Test
    fun perViewSpringTagIsAnApplicationResourceId() {
        // View.setTag(int, Object) rejects any key whose package byte is 0 or 1 — which is
        // every value View.generateViewId() returns. Using a generated id there crashed the
        // app on the first applyPressSpring() of the home screen.
        assertTrue(
            "tag key must be an app resource id, package byte >= 2",
            (R.id.tag_view_spring ushr 24) >= 2
        )
    }

    @Test
    fun invalidSpecsAreRejected() {
        try {
            SpringSpec(0f, 0.8f)
            fail("zero stiffness must be rejected")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        try {
            SpringSpec(380f, -0.1f)
            fail("negative damping must be rejected")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }
}
