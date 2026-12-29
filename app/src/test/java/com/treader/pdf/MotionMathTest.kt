package com.treader.pdf

import com.treader.pdf.ui.MotionMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionMathTest {
    @Test
    fun springStartsAndEndsAtRequestedValues() {
        assertEquals(0f, MotionMath.spring(0f), 0.0001f)
        assertEquals(1f, MotionMath.spring(1f), 0.0001f)
        assertEquals(0f, MotionMath.spring(-1f), 0.0001f)
        assertEquals(1f, MotionMath.spring(2f), 0.0001f)
    }

    @Test
    fun springHasSmallBoundedOvershoot() {
        var maximum = 0f
        for (step in 0..1000) {
            val value = MotionMath.spring(step / 1000f)
            assertTrue(value.isFinite())
            assertTrue(value >= 0f)
            maximum = maxOf(maximum, value)
        }
        assertTrue("spring should settle with a subtle overshoot", maximum > 1f)
        assertTrue("spring overshoot should remain restrained", maximum <= 1.05f)
    }

    @Test
    fun malformedTimeCannotProduceNaN() {
        assertEquals(0f, MotionMath.spring(Float.NaN), 0.0001f)
        assertEquals(0f, MotionMath.spring(Float.NEGATIVE_INFINITY), 0.0001f)
        assertEquals(1f, MotionMath.spring(Float.POSITIVE_INFINITY), 0.0001f)
    }
}
