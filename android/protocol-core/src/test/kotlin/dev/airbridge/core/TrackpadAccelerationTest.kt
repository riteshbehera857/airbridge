package dev.airbridge.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.hypot

class TrackpadAccelerationTest {

    @Test
    fun `zero delta returns exact zero`() {
        val result = TrackpadAcceleration.apply(
            dx = 0f,
            dy = 0f,
            dtMillis = 16L,
            sensitivityMultiplier = 1.25f
        )
        assertEquals(0f, result.dx)
        assertEquals(0f, result.dy)
    }

    @Test
    fun `slow micro-movement scales below 1x at precision floor`() {
        val dx = 1f
        val dy = 0.5f
        val result = TrackpadAcceleration.apply(
            dx = dx,
            dy = dy,
            dtMillis = 16L,
            sensitivityMultiplier = 1.0f
        )
        val ratio = hypot(result.dx.toDouble(), result.dy.toDouble()) /
            hypot(dx.toDouble(), dy.toDouble())
        assertTrue(ratio < 1.0, "Expected gain < 1.0 for micro-movement, got $ratio")
        assertEquals(TrackpadAcceleration.MIN_GAIN.toDouble(), ratio, 0.01)
    }

    @Test
    fun `fast flick accelerates monotonically and caps at max gain`() {
        val sensitivities = 1.0f
        val dt = 16L
        val magnitudes = listOf(1f, 8f, 16f, 24f, 32f, 48f, 80f, 160f)
        val gains = magnitudes.map { mag ->
            val out = TrackpadAcceleration.apply(mag, 0f, dt, sensitivities)
            out.dx / mag
        }

        for (i in 1 until gains.size) {
            assertTrue(
                gains[i] >= gains[i - 1],
                "Gain must be monotonically non-decreasing: ${gains[i - 1]} -> ${gains[i]}"
            )
        }

        val fastGain = gains.last()
        assertTrue(fastGain > 1.5f, "Expected fast flick gain > 1.5f, got $fastGain")
        assertTrue(fastGain <= 2.6f, "Expected fast flick gain <= 2.6f, got $fastGain")
        assertEquals(TrackpadAcceleration.MAX_GAIN, fastGain, 0.001f)
    }

    @Test
    fun `direction ratio is preserved across speeds`() {
        val dx = 12f
        val dy = -7.5f
        val expectedRatio = dx / dy

        for (multiplier in listOf(0.75f, 1.0f, 2.0f)) {
            for (scale in listOf(0.1f, 1.5f, 8.0f)) {
                val out = TrackpadAcceleration.apply(dx * scale, dy * scale, 16L, multiplier)
                val actualRatio = out.dx / out.dy
                assertEquals(expectedRatio, actualRatio, 1e-4f)
            }
        }
    }

    @Test
    fun `non-positive dtMillis handled safely without NaN or Infinity`() {
        for (badDt in listOf(0L, -1L, -16L, Long.MIN_VALUE)) {
            val out = TrackpadAcceleration.apply(
                dx = 10f,
                dy = -4f,
                dtMillis = badDt,
                sensitivityMultiplier = 1.25f
            )
            assertTrue(out.dx.isFinite(), "dx must be finite for dt=$badDt")
            assertTrue(out.dy.isFinite(), "dy must be finite for dt=$badDt")
            assertEquals(
                TrackpadAcceleration.apply(10f, -4f, TrackpadAcceleration.NOMINAL_DT_MILLIS, 1.25f),
                out
            )
        }
    }
}
