package com.spaceview.engine.rect

import com.spaceview.engine.CaptureCamera
import com.spaceview.engine.FaceReprojection
import com.spaceview.engine.Plane
import com.spaceview.engine.Vec2
import com.spaceview.engine.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * What a detected rectangle's lift rests on (PLAN v3.1 RC: gate V4 full fix and v10). Pure.
 *
 * - [inside]: the depth / feature points that lie on the object itself, i.e. project inside the detected quad shrunk
 *   by [INSET] towards its centre (depth is smoothed across edges, and the border pixels may belong to the background).
 *   They are the evidence `SupportPlane.resolve` checks the lift plane against.
 * - [cornerSigma]: a detected corner's 1σ in metres, with every term the gate asked for.
 */
object QuadEvidence {
    /** The quad is shrunk by this fraction towards its centroid before points are tested against it. */
    const val INSET = 0.15

    /**
     * Inset for feature points (RC review M1): they are sharp, not smoothed across edges, so they may come from the band
     * just inside the edges, where a TV's bezel or a sheet's own corners give texture an empty interior lacks.
     */
    const val FEATURE_INSET = 0.05

    /** At most this many evidence points are kept (evenly thinned): the median needs far fewer. */
    const val MAX_POINTS = 2_000

    /**
     * The points of [xyz] (packed x, y, z; the first [count] points) that project inside [cornersPx] (pixels of
     * [camera]) shrunk by [inset]. Points behind the camera or non-finite are skipped.
     */
    fun inside(xyz: FloatArray, count: Int, camera: CaptureCamera, cornersPx: List<Vec2>, inset: Double = INSET): List<Vec3> {
        val n = count.coerceIn(0, xyz.size / 3)
        return select(n, camera, cornersPx, inset) { i -> Vec3(xyz[3 * i].toDouble(), xyz[3 * i + 1].toDouble(), xyz[3 * i + 2].toDouble()) }
    }

    /** The same for world [points] (re-selecting a pooled frame's points against the quad found now). */
    fun inside(points: List<Vec3>, camera: CaptureCamera, cornersPx: List<Vec2>, inset: Double = INSET): List<Vec3> =
        select(points.size, camera, cornersPx, inset) { points[it] }

    private inline fun select(n: Int, camera: CaptureCamera, cornersPx: List<Vec2>, inset: Double, point: (Int) -> Vec3): List<Vec3> {
        require(cornersPx.size == 4)
        if (n == 0) return emptyList()
        val cx = cornersPx.sumOf { it.x } / 4
        val cy = cornersPx.sumOf { it.y } / 4
        val k = 1 - inset.coerceIn(0.0, 0.9)
        val shrunk = cornersPx.map { Vec2(cx + (it.x - cx) * k, cy + (it.y - cy) * k) }
        val out = ArrayList<Vec3>()
        for (i in 0 until n) {
            val p = point(i)
            if (!p.isFinite) continue
            val uv = FaceReprojection.project(p, camera) ?: continue
            if (QuadLock.contains(shrunk, Vec2(uv[0], uv[1]))) out.add(p)
        }
        if (out.size <= MAX_POINTS) return out
        val step = out.size.toDouble() / MAX_POINTS
        return List(MAX_POINTS) { out[(it * step).toInt()] }
    }

    /**
     * 1σ (m) of a detected corner at [corner], lifted onto [plane] from a camera at [origin]; [pivot] is the point the
     * plane was measured at (the crosshair hit), [focalPx] the detection image's focal length.
     *
     * - **Placement:** the sub-pixel fit σ [fitSigmaPx] (never below [MIN_FIT_SIGMA_PX]) and the corner's own
     *   definition [CORNER_DEFINITION_PX] (paper edges and rounded corners are not mathematical points), in quadrature,
     *   at the corner's range, widened by the obliquity (1 / cos of the incidence, capped at 5).
     * - **Plane tilt (gate v10):** a normal wrong by δ rotates the plane about [pivot]; a corner r away from it slides
     *   along its ray, which moves it in the plane by about r · δ · tan(incidence). With [normalSigmaRad] as δ.
     */
    fun cornerSigma(
        corner: Vec3,
        origin: Vec3,
        pivot: Vec3,
        plane: Plane,
        focalPx: Double,
        fitSigmaPx: Double,
        normalSigmaRad: Double = Math.toRadians(NORMAL_SIGMA_DEG),
    ): Double {
        val ray = corner - origin
        val range = ray.length
        val cos = max(MIN_COS, abs(plane.normal dot ray.normalized()))
        val px = sqrt(max(fitSigmaPx, MIN_FIT_SIGMA_PX).let { it * it } + CORNER_DEFINITION_PX * CORNER_DEFINITION_PX)
        val placement = px * range / focalPx / cos
        val tan = sqrt(max(0.0, 1 - cos * cos)) / cos
        val tilt = corner.distanceTo(pivot) * normalSigmaRad * tan
        return sqrt(placement * placement + tilt * tilt)
    }

    /** Floor of the sub-pixel fit σ (px). Bench-tunable. */
    const val MIN_FIT_SIGMA_PX = 0.3

    /** 1σ "where exactly is the corner" of a real object (px), added in quadrature to the fit (gate v10). */
    const val CORNER_DEFINITION_PX = 0.5

    /** 1σ error of the lift plane's normal (deg): an ARCore plane, a fitted surface or a gravity-snapped normal. */
    const val NORMAL_SIGMA_DEG = 1.0

    /** Incidence cosines below this are treated as this (σ widening capped at 5×). */
    const val MIN_COS = 0.2
}
