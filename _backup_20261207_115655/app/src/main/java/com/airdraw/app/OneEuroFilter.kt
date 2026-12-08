package com.airdraw.app

import kotlin.math.PI
import kotlin.math.abs

/**
 * One Euro Filter: heavy smoothing when the finger moves slowly (kills jitter),
 * light smoothing when it moves fast (keeps lag low).
 *
 * Tuning (values are in screen pixels):
 *  - minCutoff: lower = smoother but laggier at slow speeds.
 *  - beta: higher = less lag during fast movement (but more jitter).
 */
class OneEuroFilter(
    private val minCutoff: Float = 1.5f,
    private val beta: Float = 0.01f,
    private val dCutoff: Float = 1.0f
) {
    private var initialized = false
    private var xPrev = 0f
    private var dxPrev = 0f
    private var tPrev = 0L

    private fun alpha(cutoff: Float, dt: Float): Float {
        val tau = 1f / (2f * PI.toFloat() * cutoff)
        return 1f / (1f + tau / dt)
    }

    fun filter(x: Float, tNanos: Long): Float {
        if (!initialized) {
            initialized = true
            xPrev = x
            dxPrev = 0f
            tPrev = tNanos
            return x
        }
        val dt = ((tNanos - tPrev) / 1e9f).coerceAtLeast(1e-3f)
        tPrev = tNanos
        val dx = (x - xPrev) / dt
        val aD = alpha(dCutoff, dt)
        val dxHat = aD * dx + (1 - aD) * dxPrev
        val cutoff = minCutoff + beta * abs(dxHat)
        val a = alpha(cutoff, dt)
        val xHat = a * x + (1 - a) * xPrev
        xPrev = xHat
        dxPrev = dxHat
        return xHat
    }

    fun reset() {
        initialized = false
    }
}
