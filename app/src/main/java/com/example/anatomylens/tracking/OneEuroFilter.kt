package com.example.anatomylens.tracking

import androidx.compose.ui.geometry.Offset
import kotlin.math.PI
import kotlin.math.abs

/** One-Euro filter: heavy smoothing when still (no jitter), light when moving (no lag). */
class OneEuroFilter(
    private val minCutoff: Float = 1.2f,
    private val beta: Float = 0.015f,
    private val dCutoff: Float = 1f,
) {
    private var x = Float.NaN
    private var dx = 0f

    fun filter(value: Float, dt: Float): Float {
        if (x.isNaN() || dt <= 0f) {
            x = value
            return value
        }
        val rawDx = (value - x) / dt
        dx += alpha(dCutoff, dt) * (rawDx - dx)
        x += alpha(minCutoff + beta * abs(dx), dt) * (value - x)
        return x
    }

    private fun alpha(cutoff: Float, dt: Float): Float {
        val tau = 1f / (2f * PI.toFloat() * cutoff)
        return 1f / (1f + tau / dt)
    }
}

/** Smooths a fixed-size set of 2D points; resets after a tracking gap. */
class PointSetSmoother(private val size: Int) {
    private var fx = Array(size) { OneEuroFilter() }
    private var fy = Array(size) { OneEuroFilter() }
    private var lastMs = -1L

    fun smooth(points: List<Offset>, timeMs: Long): List<Offset> {
        if (lastMs < 0 || timeMs - lastMs > 500) {
            fx = Array(size) { OneEuroFilter() }
            fy = Array(size) { OneEuroFilter() }
        }
        val dt = if (lastMs < 0) 0f else (timeMs - lastMs) / 1000f
        lastMs = timeMs
        return points.mapIndexed { i, p -> Offset(fx[i].filter(p.x, dt), fy[i].filter(p.y, dt)) }
    }
}

/** Smooths a fixed-size set of scalars (landmark depths); resets after a tracking gap. */
class ScalarSetSmoother(private val size: Int) {
    // Depth estimates are much noisier than image positions, so smooth them harder.
    private fun fresh() = Array(size) { OneEuroFilter(minCutoff = 0.5f, beta = 0.6f) }
    private var f = fresh()
    private var lastMs = -1L

    fun smooth(values: FloatArray, timeMs: Long): FloatArray {
        if (lastMs < 0 || timeMs - lastMs > 500) f = fresh()
        val dt = if (lastMs < 0) 0f else (timeMs - lastMs) / 1000f
        lastMs = timeMs
        return FloatArray(values.size) { if (it < size) f[it].filter(values[it], dt) else values[it] }
    }
}
