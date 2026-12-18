package com.spaceview.engine.lite

import com.spaceview.engine.Measurement
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Distance and height by tilt (PLAN v4 Lite, no ARCore): the user stands on level ground holding the phone
 * [TiltInputs.phoneHeightM] above it, aims the camera's crosshair at the base of the target ([TiltInputs.baseDepressionDeg]
 * below the horizon), and reads the horizontal distance d = h / tan θ. Aiming at the top afterwards gives the height
 * H = h − d · tan θtop (θtop negative above the horizon).
 *
 * Error model (1σ, linearised by [ErrorPropagation]):
 * - h: the height setting's σ plus the hold variation;
 * - θ: one **shared** sensor offset (both aims carry it: it enters once), the camera-to-sensor alignment (shared), and
 *   each aim's own hold noise;
 * - level ground: the target's base may sit higher or lower than the user's feet. Modelled as a ground slope σ, i.e.
 *   a base-height error of d · tan(σslope).
 * The result is refused (null value, a [Refusal]) at a shallow aim, where d explodes, or when its ±95 is too large.
 */
object TiltRange {
    /** Below this depression (°) the distance is refused: tiny angle errors make huge distance errors. */
    const val MIN_DEPRESSION_DEG = 5.0

    /** A result whose ±95 exceeds this fraction of the value is refused, not shown. */
    const val MAX_REL95 = 0.25

    /** Hold variation of the phone's height between the setting and the actual aim (σ, m). */
    const val HOLD_SIGMA_M = 0.02

    /** σ of the phone height when the user measured it with a tape. */
    const val MEASURED_HEIGHT_SIGMA_M = 0.02

    /** σ of the phone height estimated from the user's body height (eye-height ratio varies between people). */
    const val ESTIMATED_HEIGHT_SIGMA_M = 0.04

    /** Camera axis vs. motion-sensor axes (module mounting), σ in degrees. */
    const val CAMERA_ALIGNMENT_SIGMA_DEG = 0.3

    /** Level-ground assumption: σ of the slope between the user's feet and the target's base (degrees). */
    const val GROUND_SLOPE_SIGMA_DEG = 0.5

    /** Eye height as a fraction of body height (adult anthropometric mean ≈ 0.936), less the hold drop below the eyes. */
    const val EYE_HEIGHT_RATIO = 0.936
    const val PHONE_BELOW_EYES_M = 0.08

    /**
     * Gate V2: σ of the sensor offset on the camera's elevation. The Level's flat "flip" calibration estimates only the
     * x/y offsets (in that pose the z offset vanishes in the normalisation), but an upright phone's elevation is set
     * almost entirely by the z offset, which it never sees. So Tilt always uses the uncalibrated σ.
     */
    const val ELEVATION_SENSOR_SIGMA_DEG = Inclinometer.UNCALIBRATED_SIGMA_DEG

    /** The inputs the app uses: the phone height setting and the elevation σ above (whatever the Level's calibration). */
    fun inputs(phoneHeightM: Double, heightMeasured: Boolean) = TiltInputs(
        phoneHeightM = phoneHeightM,
        phoneHeightSigmaM = if (heightMeasured) MEASURED_HEIGHT_SIGMA_M else ESTIMATED_HEIGHT_SIGMA_M,
        sensorSigmaDeg = ELEVATION_SENSOR_SIGMA_DEG,
    )

    /** Phone height when held up to aim, estimated from body height (m). */
    fun phoneHeightFromBodyHeight(bodyHeightM: Double): Double = bodyHeightM * EYE_HEIGHT_RATIO - PHONE_BELOW_EYES_M

    enum class Refusal { SHALLOW_AIM, NOT_BELOW_HORIZON, TOO_UNCERTAIN, TOP_BELOW_BASE, BAD_INPUT }

    /**
     * @property phoneHeightM height of the phone above the ground the user stands on.
     * @property phoneHeightSigmaM σ of that setting ([MEASURED_HEIGHT_SIGMA_M] or [ESTIMATED_HEIGHT_SIGMA_M]).
     * @property sensorSigmaDeg σ of the tilt sensor's offset on the elevation ([ELEVATION_SENSOR_SIGMA_DEG]: the flat Level
     *   calibration does not calibrate it).
     */
    class TiltInputs(
        val phoneHeightM: Double,
        val phoneHeightSigmaM: Double,
        val sensorSigmaDeg: Double,
    )

    /** One aim: the depression of the crosshair (degrees below the horizon) and its hold noise σ (degrees). */
    class Aim(val depressionDeg: Double, val noiseSigmaDeg: Double)

    /** A result or a refusal. [value] is null exactly when [refusal] is set. */
    class Result(val value: Measurement?, val refusal: Refusal?)

    /** Horizontal distance to the base. */
    fun distance(inputs: TiltInputs, base: Aim): Result {
        if (!valid(inputs) || !base.depressionDeg.isFinite() || !(base.noiseSigmaDeg >= 0)) return Result(null, Refusal.BAD_INPUT)
        if (base.depressionDeg <= 0) return Result(null, Refusal.NOT_BELOW_HORIZON)
        if (base.depressionDeg < MIN_DEPRESSION_DEG) return Result(null, Refusal.SHALLOW_AIM)
        // x = [h, bias°, alignment°, noise°, slope°]
        val x = doubleArrayOf(inputs.phoneHeightM, 0.0, 0.0, 0.0, 0.0)
        val s = doubleArrayOf(heightSigma(inputs), inputs.sensorSigmaDeg, CAMERA_ALIGNMENT_SIGMA_DEG, base.noiseSigmaDeg, GROUND_SLOPE_SIGMA_DEG)
        val f = { p: DoubleArray -> distanceOf(p[0], base.depressionDeg + p[1] + p[2] + p[3], p[4]) }
        return gated(f(x), ErrorPropagation.sigma(x, s, f))
    }

    /** Height of the target: the base aim, then the top aim (above or below the horizon). */
    fun height(inputs: TiltInputs, base: Aim, top: Aim): Result {
        val d = distance(inputs, base)
        if (d.value == null) return d
        if (!top.depressionDeg.isFinite() || !(top.noiseSigmaDeg >= 0)) return Result(null, Refusal.BAD_INPUT)
        if (top.depressionDeg >= base.depressionDeg) return Result(null, Refusal.TOP_BELOW_BASE)
        // x = [h, shared bias°, shared alignment°, base noise°, top noise°, slope°]
        val x = doubleArrayOf(inputs.phoneHeightM, 0.0, 0.0, 0.0, 0.0, 0.0)
        val s = doubleArrayOf(
            heightSigma(inputs), inputs.sensorSigmaDeg, CAMERA_ALIGNMENT_SIGMA_DEG, base.noiseSigmaDeg, top.noiseSigmaDeg, GROUND_SLOPE_SIGMA_DEG,
        )
        val f = { p: DoubleArray ->
            val shared = p[1] + p[2]
            val dist = distanceOf(p[0], base.depressionDeg + shared + p[3], p[5])
            p[0] - dist * tan(Math.toRadians(top.depressionDeg + shared + p[4]))
        }
        return gated(f(x), ErrorPropagation.sigma(x, s, f))
    }

    /**
     * d for a camera h above the user's feet, with the base [slopeDeg] above the feet level by d · tan(slope):
     * d = (h − d tan α) / tan θ → d = h / (tan θ + tan α).
     */
    private fun distanceOf(h: Double, depressionDeg: Double, slopeDeg: Double): Double =
        h / (tan(Math.toRadians(depressionDeg)) + tan(Math.toRadians(slopeDeg)))

    private fun heightSigma(inputs: TiltInputs) = sqrt(inputs.phoneHeightSigmaM * inputs.phoneHeightSigmaM + HOLD_SIGMA_M * HOLD_SIGMA_M)

    private fun valid(i: TiltInputs) =
        i.phoneHeightM.isFinite() && i.phoneHeightM > 0.2 && i.phoneHeightM < 3.0 &&
            i.phoneHeightSigmaM >= 0 && i.phoneHeightSigmaM.isFinite() && i.sensorSigmaDeg >= 0 && i.sensorSigmaDeg.isFinite()

    private fun gated(value: Double, sigma: Double): Result {
        if (!value.isFinite() || !sigma.isFinite() || value <= 0) return Result(null, Refusal.TOO_UNCERTAIN)
        val m = Measurement(value, sigma)
        return if (m.relative95 > MAX_REL95) Result(null, Refusal.TOO_UNCERTAIN) else Result(m, null)
    }

    /** Noise σ (°) of an aim from the spread of its samples, with the same conservative effective count as the Level. */
    fun aimNoiseSigmaDeg(spreadDeg: Double, samples: Int): Double = abs(spreadDeg) / sqrt(max(1.0, samples / 5.0))
}
