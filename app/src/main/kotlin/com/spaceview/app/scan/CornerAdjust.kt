package com.spaceview.app.scan

import com.spaceview.app.scan.imaging.CornerSnap
import com.spaceview.ar.AimModel
import com.spaceview.ar.FrontFace
import com.spaceview.ar.ImageIntrinsics
import com.spaceview.ar.ScanOutline
import com.spaceview.ar.ScanShape
import com.spaceview.engine.CaptureCamera
import com.spaceview.engine.DeviceTier
import com.spaceview.engine.FaceReprojection
import com.spaceview.engine.Measurement
import com.spaceview.engine.Quality
import kotlin.math.max
import kotlin.math.sqrt

/**
 * "Adjust corners" (PLAN v3.1 W8): the outline the Review uses when the user moved the corners of the front face on
 * the frozen photo. Width and height are **re-measured from geometry**: every corner pixel → a ray of the capture
 * camera → the measured face plane → metres ([FaceReprojection]), never scaled from pixel ratios. Depth (a box's
 * measured base, or a frame's preset) is unchanged. Pure (JVM-tested).
 */
object CornerAdjust {
    /**
     * Loupe magnification of the corner editor. It only helps the user **see** the spot: the finger still drags the
     * corner at the photo's fit scale, so it does not enter the placement error (gate v14; see [fingerSigmaPx]).
     */
    const val LOUPE_ZOOM = 3.0

    /**
     * 1σ placement error (photo pixels) of a corner dragged by a finger on a photo drawn at [viewPxPerImagePx] view
     * pixels per photo pixel (the editor's fit scale): `AimModel`'s freeze-frame error, i.e. one photo pixel, or one
     * view pixel scaled to photo pixels when the photo is shown shrunk, whichever is larger. A non-positive or unknown
     * scale gives the 1-photo-pixel floor.
     */
    fun fingerSigmaPx(viewPxPerImagePx: Double): Double =
        if (viewPxPerImagePx > 0 && viewPxPerImagePx.isFinite()) {
            max(AimModel.ADJUST_IMAGE_PIXELS, AimModel.ADJUST_VIEW_PIXELS / viewPxPerImagePx)
        } else {
            AimModel.ADJUST_IMAGE_PIXELS
        }

    /**
     * 1σ placement error of a corner with no per-corner σ, in pixels of the capture photo (`AimModel.adjust`): the
     * editor resolves every hand-placed corner to [fingerSigmaPx] at its real scale, so this is only the fallback for
     * callers without one (the TalkBack size preview, a Review restored from an older build).
     */
    fun pixelSigma(camera: CaptureCamera, viewPxPerImagePx: Double = 1.0): Double {
        val f = sqrt(camera.intrinsics.fx * camera.intrinsics.fy)
        val loc = AimModel.adjust(1.0, ImageIntrinsics(f, camera.widthPx, camera.heightPx), viewPxPerImagePx)
        return loc?.pixelErrorPx ?: fingerSigmaPx(viewPxPerImagePx)
    }

    /**
     * The outline for [cornersPx] (x, y pairs in the capture photo: top-left, top-right, bottom-right, bottom-left as
     * seen from the front), or null when a corner misses or grazes the face plane or the quad is degenerate (the
     * editor then keeps the previous corners and says so).
     *
     * The plane is the one through the automatic outline's measured corners; its 1σ along the normal is taken as the
     * measured corners' own 1σ (each side's σ / √2), and never below how far those corners are from planar.
     *
     * Calibration (PLAN v3.1 gate V3): a calibrated Auto outline had its raw lengths multiplied by the session's scale
     * factor. The adjusted lengths get the **same** factor, recovered exactly as Auto W×H ÷ the raw geometry of the
     * automatic corners [autoCornersPx] (so unchanged corners give the Auto size). Without [autoCornersPx], or for an
     * implausible factor, the adjusted outline is honestly marked **not calibrated**.
     */
    fun outline(
        auto: ScanOutline,
        cornersPx: FloatArray,
        camera: CaptureCamera,
        tier: DeviceTier,
        snapSigmaPx: FloatArray? = null,
        autoCornersPx: FloatArray? = null,
    ): ScanOutline? {
        require(cornersPx.size == 8)
        if (!isConvexInOrder(cornersPx)) return null
        val plane = FaceReprojection.planeOf(auto.face.corners, auto.face.normal) ?: return null
        val planeSigma = max(
            max(auto.width.sigma, auto.height.sigma) / sqrt(2.0),
            FaceReprojection.planeResidual(auto.face.corners, plane),
        )
        val px = DoubleArray(8) { cornersPx[it].toDouble() }
        // Per corner: the sub-pixel refiner's σ for a snapped corner (never below its 0.5 px floor), or the finger's σ at
        // the editor's real fit scale (gate v14) for a hand-placed one; NaN falls back to [pixelSigma].
        val perCorner = snapSigmaPx?.takeIf { it.size == 4 }?.let { s ->
            DoubleArray(4) { k -> s[k].toDouble().takeIf { it.isFinite() }?.coerceAtLeast(CornerSnap.MIN_SIGMA_PX) ?: Double.NaN }
        }
        val face = FaceReprojection.measure(px, camera, plane, pixelSigma(camera), planeSigma, tier, perCorner) ?: return null
        val scale = if (auto.calibrated) calibrationScale(auto, autoCornersPx, camera, plane, tier) else null
        val calibrated = auto.calibrated && scale != null
        val k = scale ?: 1.0
        // The Auto outline's extra (warm-up) scale σ, re-applied in quadrature: the re-measured geometry only carries the tier's.
        val x = auto.extraScaleSigmaRel
        fun widen(value: Double, sigma: Double) = Measurement(value, kotlin.math.sqrt(sigma * sigma + (x * value) * (x * value)))
        val w = widen(face.width.value * k, face.width.sigma * k)
        val h = widen(face.height.value * k, face.height.sigma * k)
        val diagonal = if (auto.shape == ScanShape.FLAT) {
            val d = sqrt(w.value * w.value + h.value * h.value)
            // Fully correlated errors (an upper bound), as the Review and the Gallery state a diagonal's ±.
            Measurement(d, (w.value * w.sigma + h.value * h.sigma) / d)
        } else {
            null
        }
        val quality = Quality.worst(*listOfNotNull(w, h, auto.depth).map { Quality.of(it) }.toTypedArray())
        return ScanOutline(
            shape = auto.shape,
            width = w,
            height = h,
            depth = auto.depth,
            diagonal = diagonal,
            quality = if (auto.geometryConsistent) quality else Quality.ROUGH,
            calibrated = calibrated,
            geometryConsistent = auto.geometryConsistent,
            face = FrontFace(face.corners, auto.face.normal),
            choice = auto.choice,
            extraScaleSigmaRel = x,
        )
    }

    /**
     * The scale factor the calibrated Auto outline carries: Auto W ÷ raw W and Auto H ÷ raw H of the automatic corners'
     * geometry, averaged. Null when it cannot be recovered or is outside the calibration band (0.8–1.25).
     */
    internal fun calibrationScale(auto: ScanOutline, autoCornersPx: FloatArray?, camera: CaptureCamera, plane: com.spaceview.engine.Plane, tier: DeviceTier): Double? {
        val c = autoCornersPx?.takeIf { it.size == 8 } ?: return null
        val raw = FaceReprojection.measure(DoubleArray(8) { c[it].toDouble() }, camera, plane, 0.0, 0.0, tier) ?: return null
        val k = (auto.width.value / raw.width.value + auto.height.value / raw.height.value) / 2
        return k.takeIf { it.isFinite() && it in 0.8..1.25 }
    }

    /**
     * True when the corners make a convex quad in their order (no crossed sides, no corner folded inside): every turn
     * has the same sign. A crossed quad would still give numbers, but not the object's width and height.
     */
    fun isConvexInOrder(c: FloatArray): Boolean {
        if (c.size != 8 || c.any { !it.isFinite() }) return false
        var sign = 0
        for (k in 0 until 4) {
            val ax = c[2 * k]; val ay = c[2 * k + 1]
            val bx = c[(2 * k + 2) % 8]; val by = c[(2 * k + 3) % 8]
            val cx = c[(2 * k + 4) % 8]; val cy = c[(2 * k + 5) % 8]
            val cross = (bx - ax) * (cy - by) - (by - ay) * (cx - bx)
            if (kotlin.math.abs(cross) < 1e-3f) return false
            val s = if (cross > 0) 1 else -1
            if (sign == 0) sign = s else if (s != sign) return false
        }
        return true
    }
}
