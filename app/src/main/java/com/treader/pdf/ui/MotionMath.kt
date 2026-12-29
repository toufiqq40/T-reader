package com.treader.pdf.ui

/** Android-free motion math so the spring response can be regression-tested on the JVM. */
object MotionMath {
    private const val DAMPING_RATIO = 0.78f
    private const val FREQUENCY = 1.15f
    private val OMEGA = 2f * Math.PI.toFloat() * FREQUENCY
    private val DAMPED_OMEGA = OMEGA * kotlin.math.sqrt(1f - DAMPING_RATIO * DAMPING_RATIO)

    private fun response(time: Float): Float {
        val decay = kotlin.math.exp(-DAMPING_RATIO * OMEGA * time)
        return 1f - decay * (
            kotlin.math.cos(DAMPED_OMEGA * time) +
                (DAMPING_RATIO * OMEGA / DAMPED_OMEGA) * kotlin.math.sin(DAMPED_OMEGA * time)
            )
    }

    private val END_RESPONSE = response(1f)

    /**
     * Normalized step response of a lightly damped spring. The small overshoot gives controls
     * a natural settle without the large bounce that makes reading chrome feel unstable.
     */
    fun spring(t: Float): Float {
        if (t.isNaN() || t <= 0f) return 0f
        if (t >= 1f) return 1f
        // Normalize the tail as well as the endpoints, so an animator never ends a few
        // thousandths away from its requested value.
        return (response(t) / END_RESPONSE).coerceIn(0f, 1.05f)
    }
}
