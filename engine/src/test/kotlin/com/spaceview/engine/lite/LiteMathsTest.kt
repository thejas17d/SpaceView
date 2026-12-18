package com.spaceview.engine.lite

import com.spaceview.engine.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

class LiteMathsTest {
    private fun rad(d: Double) = Math.toRadians(d)

    /** "Up" in device axes for a phone lying flat, tilted [ax]° along x and [ay]° along y. */
    private fun flat(ax: Double, ay: Double) = Vec3(sin(rad(ax)), sin(rad(ay)), sqrt(1 - sin(rad(ax)) * sin(rad(ax)) - sin(rad(ay)) * sin(rad(ay))))

    // ---- ErrorPropagation ----

    @Test fun propagationOfALinearFunctionIsExact() {
        val s = ErrorPropagation.sigma(doubleArrayOf(1.0, 2.0, 5.0), doubleArrayOf(0.1, 0.2, 0.0)) { 3 * it[0] - 4 * it[1] + it[2] }
        assertEquals(sqrt(0.09 + 0.64), s, 1e-9)
        assertTrue(ErrorPropagation.sigma(doubleArrayOf(0.0), doubleArrayOf(1.0)) { 1 / it[0] * 0 + Double.NaN }.isNaN())
    }

    // ---- Inclinometer ----

    @Test fun levelPhoneReadsZeroWithTheUncalibratedPlusMinus() {
        val r = Inclinometer.reading(List(25) { Vec3(0.0, 0.0, 9.81) }, LevelCalibration.NONE)!!
        assertEquals(LevelMode.FLAT, r.mode)
        assertEquals(0.0, r.angleDeg, 1e-9)
        assertTrue(r.isLevel)
        assertTrue(r.steady)
        assertEquals(1.96 * Inclinometer.UNCALIBRATED_SIGMA_DEG, r.plusMinusDeg, 1e-9)
        assertEquals(0.0, r.mmPerMetre, 1e-9)
    }

    @Test fun flatTiltsAreRecoveredPerAxis() {
        val r = Inclinometer.reading(listOf(flat(2.0, -1.0)), LevelCalibration.NONE)!!
        assertEquals(2.0, r.angleXDeg, 1e-6)
        assertEquals(-1.0, r.angleYDeg, 1e-6)
        assertEquals(Math.toDegrees(kotlin.math.asin(sqrt(sin(rad(2.0)).let { it * it } + sin(rad(1.0)).let { it * it }))), r.angleDeg, 1e-6)
        assertFalse(r.isLevel)
        assertFalse("one sample is not steady", r.steady)
        assertEquals(tan(rad(r.angleDeg)) * 1000, r.mmPerMetre, 1e-6)
    }

    @Test fun flipCalibrationRemovesTheOffsetAndTightensThePlusMinus() {
        val bias = Vec3(0.01, -0.006, 0.0)
        // A surface tilted 1.5° along x, the phone then turned 180° on the same spot: the surface's tilt flips sign.
        val first = flat(1.5, 0.0) + bias
        val second = flat(-1.5, 0.0) + bias
        val cal = LevelCalibration.fromFlip(first, second)!!
        assertEquals(0.01, cal.biasX, 2e-4)
        assertEquals(-0.006, cal.biasY, 2e-4)
        val r = Inclinometer.reading(List(25) { flat(0.0, 0.0) + bias }, cal)!!
        assertEquals(0.0, r.angleDeg, 0.02)
        assertEquals(1.96 * Inclinometer.CALIBRATED_SIGMA_DEG, r.plusMinusDeg, 1e-6)
        // Not flat, or an absurd offset: refused.
        assertNull(LevelCalibration.fromFlip(Vec3(0.0, 1.0, 0.0), second))
        assertNull(LevelCalibration.fromFlip(flat(10.0, 0.0), flat(10.0, 0.0)))
        assertNull(LevelCalibration.fromFlip(Vec3(0.0, 0.0, 0.0), second))
    }

    @Test fun edgeModeReadsTheRestingEdgeSlope() {
        // Portrait, standing on its bottom edge, rolled 3° in the screen plane.
        val upright = Vec3(sin(rad(3.0)), cos(rad(3.0)), 0.0)
        val r = Inclinometer.reading(listOf(upright), LevelCalibration.NONE)!!
        assertEquals(LevelMode.EDGE, r.mode)
        assertEquals(3.0, r.angleDeg, 1e-6)
        // Landscape, on a long edge.
        val side = Vec3(cos(rad(2.0)), sin(rad(2.0)), 0.0)
        assertEquals(2.0, kotlin.math.abs(Inclinometer.reading(listOf(side), LevelCalibration.NONE)!!.angleDeg), 1e-6)
        // Samples in the other mode are ignored; the latest decides the mode.
        val mixed = Inclinometer.reading(listOf(flat(0.0, 0.0), upright), LevelCalibration.NONE)!!
        assertEquals(LevelMode.EDGE, mixed.mode)
    }

    @Test fun holdNoiseWidensThePlusMinus() {
        val rnd = Random(7)
        val noisy = List(25) { flat(rnd.nextGaussian() * 0.5, rnd.nextGaussian() * 0.5) }
        val r = Inclinometer.reading(noisy, LevelCalibration.NONE)!!
        assertTrue(r.plusMinusDeg > 1.96 * Inclinometer.UNCALIBRATED_SIGMA_DEG)
        assertFalse(r.steady)
        assertNull(Inclinometer.reading(listOf(Vec3(0.0, 0.0, 0.0)), LevelCalibration.NONE))
    }

    @Test fun cameraElevation() {
        assertEquals(0.0, Inclinometer.cameraElevationDeg(Vec3(0.0, 1.0, 0.0)), 1e-9)
        // Phone tipped so the back camera looks 20° down: "up" gains +z.
        assertEquals(-20.0, Inclinometer.cameraElevationDeg(Vec3(0.0, cos(rad(20.0)), sin(rad(20.0)))), 1e-9)
    }

    // ---- TiltRange ----

    private val inputs = TiltRange.TiltInputs(1.5, TiltRange.MEASURED_HEIGHT_SIGMA_M, Inclinometer.UNCALIBRATED_SIGMA_DEG)

    @Test fun distanceIsHOverTanTheta() {
        val theta = Math.toDegrees(kotlin.math.atan(1.5 / 5.0))
        val r = TiltRange.distance(inputs, TiltRange.Aim(theta, 0.05))
        assertEquals(5.0, r.value!!.value, 1e-9)
        assertNull(r.refusal)
        assertTrue(r.value!!.relative95 in 0.03..TiltRange.MAX_REL95)
    }

    @Test fun shallowAndUpwardAimsAreRefused() {
        assertEquals(TiltRange.Refusal.SHALLOW_AIM, TiltRange.distance(inputs, TiltRange.Aim(3.0, 0.05)).refusal)
        assertEquals(TiltRange.Refusal.NOT_BELOW_HORIZON, TiltRange.distance(inputs, TiltRange.Aim(-3.0, 0.05)).refusal)
        assertEquals(TiltRange.Refusal.BAD_INPUT, TiltRange.distance(TiltRange.TiltInputs(0.0, 0.02, 0.5), TiltRange.Aim(30.0, 0.05)).refusal)
        // 6° is allowed geometrically, but a shaky aim there is too uncertain to show.
        assertEquals(TiltRange.Refusal.TOO_UNCERTAIN, TiltRange.distance(inputs, TiltRange.Aim(6.0, 1.0)).refusal)
    }

    /** Gate V2: a flat-only Level calibration does not shrink the tilt ± (it never calibrates the elevation axis). */
    @Test fun aFlatLevelCalibrationDoesNotShrinkTheTiltPlusMinus() {
        assertEquals(Inclinometer.UNCALIBRATED_SIGMA_DEG, TiltRange.ELEVATION_SENSOR_SIGMA_DEG, 0.0)
        val app = TiltRange.inputs(1.5, heightMeasured = true)
        assertEquals(Inclinometer.UNCALIBRATED_SIGMA_DEG, app.sensorSigmaDeg, 0.0)
        assertEquals(TiltRange.MEASURED_HEIGHT_SIGMA_M, app.phoneHeightSigmaM, 0.0)
        assertEquals(TiltRange.ESTIMATED_HEIGHT_SIGMA_M, TiltRange.inputs(1.5, heightMeasured = false).phoneHeightSigmaM, 0.0)
        val a = TiltRange.distance(app, TiltRange.Aim(20.0, 0.05)).value!!
        assertEquals(TiltRange.distance(inputs, TiltRange.Aim(20.0, 0.05)).value!!.sigma, a.sigma, 0.0)
        // The sensor term is a real part of the ±: a (hypothetical) upright calibration would shrink it.
        val upright = TiltRange.TiltInputs(1.5, TiltRange.MEASURED_HEIGHT_SIGMA_M, Inclinometer.CALIBRATED_SIGMA_DEG)
        assertTrue(TiltRange.distance(upright, TiltRange.Aim(20.0, 0.05)).value!!.sigma < a.sigma)
    }

    @Test fun heightFromBaseAndTop() {
        // 5 m away, a 4 m tall target: the top is 2.5 m above the eye, 26.57° above the horizon.
        val base = Math.toDegrees(kotlin.math.atan(1.5 / 5.0))
        val top = -Math.toDegrees(kotlin.math.atan(2.5 / 5.0))
        val r = TiltRange.height(inputs, TiltRange.Aim(base, 0.05), TiltRange.Aim(top, 0.05))
        assertEquals(4.0, r.value!!.value, 1e-9)
        assertEquals(TiltRange.Refusal.TOP_BELOW_BASE, TiltRange.height(inputs, TiltRange.Aim(base, 0.05), TiltRange.Aim(base + 1, 0.05)).refusal)
        assertEquals(TiltRange.Refusal.SHALLOW_AIM, TiltRange.height(inputs, TiltRange.Aim(2.0, 0.05), TiltRange.Aim(-10.0, 0.05)).refusal)
    }

    /** The linear ± agrees with a Monte Carlo of the same error model (the model is honest, not just a formula). */
    @Test fun distanceSigmaMatchesMonteCarlo() {
        val theta = 15.0
        val r = TiltRange.distance(inputs, TiltRange.Aim(theta, 0.1)).value!!
        val rnd = Random(42)
        val hs = sqrt(TiltRange.MEASURED_HEIGHT_SIGMA_M * TiltRange.MEASURED_HEIGHT_SIGMA_M + TiltRange.HOLD_SIGMA_M * TiltRange.HOLD_SIGMA_M)
        val ts = sqrt(0.5 * 0.5 + TiltRange.CAMERA_ALIGNMENT_SIGMA_DEG * TiltRange.CAMERA_ALIGNMENT_SIGMA_DEG + 0.01)
        val samples = List(20_000) {
            val h = 1.5 + rnd.nextGaussian() * hs
            val t = rad(theta + rnd.nextGaussian() * ts)
            val a = rad(rnd.nextGaussian() * TiltRange.GROUND_SLOPE_SIGMA_DEG)
            h / (tan(t) + tan(a))
        }
        val mean = samples.average()
        val sd = sqrt(samples.sumOf { (it - mean) * (it - mean) } / (samples.size - 1))
        assertEquals(sd, r.sigma, sd * 0.15)
    }

    @Test fun phoneHeightFromBodyHeight() {
        assertEquals(1.70 * 0.936 - 0.08, TiltRange.phoneHeightFromBodyHeight(1.70), 1e-12)
        assertEquals(0.2, TiltRange.aimNoiseSigmaDeg(0.2, 5), 1e-12)
        assertNotNull(TiltRange.aimNoiseSigmaDeg(0.2, 0))
    }
}
