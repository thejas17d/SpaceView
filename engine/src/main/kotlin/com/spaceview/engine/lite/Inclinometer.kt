package com.spaceview.engine.lite

import com.spaceview.engine.Uncertainty
import com.spaceview.engine.Vec3
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * The phone's accelerometer offset, as a fraction of g along the device's x and y axes (PLAN v4 Level). A MEMS
 * offset is additive per axis and nearly independent of orientation, so one flat "flip" calibration corrects the
 * x/y readings in every pose. [calibrated] = false means no calibration (zero offsets, the larger ±).
 */
data class LevelCalibration(val biasX: Double, val biasY: Double, val calibrated: Boolean) {
    init { require(biasX.isFinite() && biasY.isFinite()) }

    companion object {
        val NONE = LevelCalibration(0.0, 0.0, calibrated = false)

        /** A real offset larger than this (≈ 3.4°) is a failed calibration (the phone moved), not a sensor offset. */
        const val MAX_BIAS = 0.06

        /**
         * Two-position ("flip") calibration: [first] lying on a surface, [second] on the same spot turned 180° about
         * the vertical. The surface's own tilt changes sign between them in device axes, the offset does not, so the
         * offset is the mean. Null when either pose is not flat (|z| < 0.9 of g) or the result is implausibly large.
         */
        fun fromFlip(first: Vec3, second: Vec3): LevelCalibration? {
            val a = first.normalizedOrNull() ?: return null
            val b = second.normalizedOrNull() ?: return null
            if (a.z < FLAT_MIN_Z || b.z < FLAT_MIN_Z) return null
            val bx = (a.x + b.x) / 2
            val by = (a.y + b.y) / 2
            if (abs(bx) > MAX_BIAS || abs(by) > MAX_BIAS) return null
            return LevelCalibration(bx, by, calibrated = true)
        }

        private const val FLAT_MIN_Z = 0.9
    }
}

/** How the phone rests: lying on its back (bubble level) or standing on one of its edges (edge level). */
enum class LevelMode { FLAT, EDGE }

/**
 * One level reading in degrees.
 *
 * @property angleXDeg / [angleYDeg] FLAT: the surface's tilt along the phone's width / length (bubble offsets).
 * @property angleDeg FLAT: the total tilt; EDGE: the resting edge's slope (signed).
 * @property plusMinusDeg ≈95% bound of [angleDeg]: sensor offset (smaller after calibration) + hold noise.
 * @property mmPerMetre the same slope as a rise per metre (shelf and tile work).
 */
class LevelReading(
    val mode: LevelMode,
    val angleXDeg: Double,
    val angleYDeg: Double,
    val angleDeg: Double,
    val plusMinusDeg: Double,
    val steady: Boolean,
) {
    val mmPerMetre: Double get() = abs(tan(Math.toRadians(angleDeg))) * 1000.0

    /** The reading shows as 0.0° (the ± is still shown: "level" only ever means "as far as this phone can tell"). */
    val isLevel: Boolean get() = abs(angleDeg) < LEVEL_DISPLAY_DEG

    companion object {
        /** Readings under this round to 0.0° (one decimal shown). */
        const val LEVEL_DISPLAY_DEG = 0.05
    }
}

/**
 * The Level (PLAN v4: a bubble level / inclinometer on every phone, the AR phones included). Input: the "up" vector
 * in device axes (x right, y to the top of the screen, z out of the screen): the third row of the rotation-vector
 * matrix, or the gravity / accelerometer reading at rest (both point up). Pure: the Android layer feeds samples.
 */
object Inclinometer {
    /** σ of the uncalibrated accelerometer offset as an angle (typical phones ±1° at 95%; documented, bench-tunable). */
    const val UNCALIBRATED_SIGMA_DEG = 0.5

    /** σ left after a flip calibration (cross-axis and scale errors, the flip's own noise). */
    const val CALIBRATED_SIGMA_DEG = 0.1

    /** The phone counts as lying flat while the screen is within this of horizontal (the bubble view). */
    const val FLAT_MAX_TILT_DEG = 45.0

    /** Samples per reading (≈ 0.5 s at the 50 Hz game rate). */
    const val WINDOW = 25

    /** A window with a spread under this is steady. */
    const val STEADY_STD_DEG = 0.15

    /** Device-axis "up" corrected for the offset and normalised; null for a zero vector. */
    fun corrected(up: Vec3, cal: LevelCalibration): Vec3? {
        val u = up.normalizedOrNull() ?: return null
        return Vec3(u.x - cal.biasX, u.y - cal.biasY, u.z).normalizedOrNull()
    }

    /** FLAT while the screen faces up (or down) within [FLAT_MAX_TILT_DEG]. */
    fun mode(u: Vec3): LevelMode = if (abs(u.z) >= kotlin.math.cos(Math.toRadians(FLAT_MAX_TILT_DEG))) LevelMode.FLAT else LevelMode.EDGE

    /**
     * Angles of one corrected sample: (x°, y°, main°). FLAT: x/y are the surface's tilts along the phone's axes,
     * main is the total tilt. EDGE: main is the slope of the edge the phone stands on (perpendicular to the axis that
     * points most nearly up); x/y are 0.
     */
    fun angles(u: Vec3, mode: LevelMode): Triple<Double, Double, Double> = when (mode) {
        LevelMode.FLAT -> {
            val s = if (u.z >= 0) 1.0 else -1.0
            val ax = deg(asin((s * u.x).coerceIn(-1.0, 1.0)))
            val ay = deg(asin((s * u.y).coerceIn(-1.0, 1.0)))
            val total = deg(asin(sqrt(u.x * u.x + u.y * u.y).coerceIn(0.0, 1.0)))
            Triple(ax, ay, total)
        }
        LevelMode.EDGE -> {
            // Standing on the bottom/top edge (y most nearly up): that edge runs along x. On a side edge: along y.
            val slope = if (abs(u.y) >= abs(u.x)) {
                asin((u.x * sign(u.y)).coerceIn(-1.0, 1.0))
            } else {
                asin((-u.y * sign(u.x)).coerceIn(-1.0, 1.0))
            }
            Triple(0.0, 0.0, deg(slope))
        }
    }

    /**
     * A reading from the last samples (raw "up" vectors, oldest first; at least 1). The mode is the latest sample's;
     * samples in the other mode are ignored. The ± combines the offset term and the hold noise (the window's spread
     * over √(n / 5), a conservative effective sample count for the low-passed sensor). Null without a usable sample.
     */
    fun reading(samples: List<Vec3>, cal: LevelCalibration): LevelReading? {
        val corrected = samples.mapNotNull { corrected(it, cal) }
        val last = corrected.lastOrNull() ?: return null
        val mode = mode(last)
        val inMode = corrected.filter { mode(it) == mode }.map { angles(it, mode) }
        val n = inMode.size
        val mx = inMode.sumOf { it.first } / n
        val my = inMode.sumOf { it.second } / n
        val main = if (mode == LevelMode.FLAT) {
            // The total tilt of the mean vector, not the mean of totals (which is biased away from 0 by noise).
            deg(asin(sqrt(sinD(mx) * sinD(mx) + sinD(my) * sinD(my)).coerceIn(0.0, 1.0)))
        } else {
            inMode.sumOf { it.third } / n
        }
        val spread = if (mode == LevelMode.FLAT) {
            max(std(inMode.map { it.first }), std(inMode.map { it.second }))
        } else {
            std(inMode.map { it.third })
        }
        val noiseSigma = spread / sqrt(max(1.0, n / 5.0))
        val biasSigma = if (cal.calibrated) CALIBRATED_SIGMA_DEG else UNCALIBRATED_SIGMA_DEG
        val pm = Uncertainty.K95 * sqrt(biasSigma * biasSigma + noiseSigma * noiseSigma)
        return LevelReading(mode, mx, my, main, pm, steady = n >= WINDOW / 2 && spread <= STEADY_STD_DEG)
    }

    /** Elevation of the back camera's optical axis (device −z) above the horizon, degrees, from a corrected "up". */
    fun cameraElevationDeg(u: Vec3): Double = deg(asin((-u.z).coerceIn(-1.0, 1.0)))

    private fun std(v: List<Double>): Double {
        if (v.size < 2) return 0.0
        val m = v.average()
        return sqrt(v.sumOf { (it - m) * (it - m) } / (v.size - 1))
    }

    private fun sign(v: Double) = if (v >= 0) 1.0 else -1.0
    private fun deg(rad: Double) = Math.toDegrees(rad)
    private fun sinD(d: Double) = kotlin.math.sin(Math.toRadians(d))
}

internal fun Vec3.normalizedOrNull(): Vec3? {
    val l = length
    return if (l > 1e-9 && l.isFinite()) Vec3(x / l, y / l, z / l) else null
}
