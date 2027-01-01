package dev.airbridge.core

import kotlin.math.hypot

/** Accelerated pointer movement delta in display-independent trackpad units. */
data class AcceleratedDelta(val dx: Float, val dy: Float)

/**
 * Pure velocity-based pointer acceleration curve for the Mac Remote trackpad.
 *
 * Slow micro-movements stay slightly below 1.0× for pixel precision, medium speeds ramp smoothly
 * through 1.0×..1.8×, and fast flicks cap at 2.6× while preserving exact movement direction.
 */
object TrackpadAcceleration {
    const val MIN_GAIN = 0.85f
    const val MAX_GAIN = 2.6f
    const val NOMINAL_DT_MILLIS = 16L

    private const val SPEED_LOW_PX_PER_MS = 0.15f
    private const val SPEED_HIGH_PX_PER_MS = 3.5f

    /** Returns the monotonic gain multiplier for an instantaneous speed in pixels per ms. */
    fun gainForSpeed(speedPxPerMs: Float): Float {
        if (!speedPxPerMs.isFinite() || speedPxPerMs <= SPEED_LOW_PX_PER_MS) return MIN_GAIN
        if (speedPxPerMs >= SPEED_HIGH_PX_PER_MS) return MAX_GAIN
        val t = (speedPxPerMs - SPEED_LOW_PX_PER_MS) / (SPEED_HIGH_PX_PER_MS - SPEED_LOW_PX_PER_MS)
        val smoothstep = t * t * (3f - 2f * t)
        return MIN_GAIN + (MAX_GAIN - MIN_GAIN) * smoothstep
    }

    /**
     * Applies velocity-based acceleration and [sensitivityMultiplier] to a raw `(dx, dy)` delta.
     * Non-positive [dtMillis] values are clamped to [NOMINAL_DT_MILLIS].
     */
    fun apply(
        dx: Float,
        dy: Float,
        dtMillis: Long,
        sensitivityMultiplier: Float
    ): AcceleratedDelta {
        if (dx == 0f && dy == 0f) return AcceleratedDelta(0f, 0f)
        val effectiveDtMillis = if (dtMillis <= 0L) NOMINAL_DT_MILLIS else dtMillis
        val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        val speedPxPerMs = distance / effectiveDtMillis.toFloat()
        val scale = gainForSpeed(speedPxPerMs) * sensitivityMultiplier
        return AcceleratedDelta(dx = dx * scale, dy = dy * scale)
    }
}
