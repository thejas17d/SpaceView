package com.spaceview.engine.lite

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * First-order (linearised) propagation of independent 1σ input errors through a scalar function, with central
 * differences: σf² = Σ (∂f/∂xᵢ)² σᵢ². Used by the Lite tools (PLAN v4), whose models have up to ~14 inputs, so a
 * numerical Jacobian is simpler and less error-prone than hand-derived partials. Inputs that are correlated (e.g. one
 * sensor bias shared by two angles) must enter as **one** input that the function applies to both.
 */
object ErrorPropagation {
    /**
     * σ of [f] at [x] with the 1σ input errors [sigmas]. Each step is a small fraction of the input's own σ (or of
     * the input, for σ = 0 the input is skipped). Returns NaN if [f] is not finite around [x].
     */
    fun sigma(x: DoubleArray, sigmas: DoubleArray, f: (DoubleArray) -> Double): Double {
        require(x.size == sigmas.size) { "x and sigmas differ in size" }
        var variance = 0.0
        val p = x.copyOf()
        for (i in x.indices) {
            val s = sigmas[i]
            require(s >= 0 && s.isFinite()) { "sigma must be finite and >= 0" }
            if (s == 0.0) continue
            val h = max(s * STEP_OF_SIGMA, abs(x[i]) * 1e-9 + 1e-12)
            p[i] = x[i] + h
            val up = f(p)
            p[i] = x[i] - h
            val down = f(p)
            p[i] = x[i]
            val d = (up - down) / (2 * h)
            if (!d.isFinite()) return Double.NaN
            variance += d * d * s * s
        }
        return sqrt(variance)
    }

    /** Step as a fraction of the input σ: small enough for the linear model, large enough to avoid round-off. */
    private const val STEP_OF_SIGMA = 0.01
}
