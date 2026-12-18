package com.spaceview.ar

import com.spaceview.engine.PlaneFit
import com.spaceview.engine.PlaneFitter
import com.spaceview.engine.RansacConfig
import com.spaceview.engine.Ray
import com.spaceview.engine.Uncertainty
import com.spaceview.engine.Vec3
import kotlin.math.abs
import kotlin.math.max

/**
 * A surface fitted by `:engine`'s RANSAC [PlaneFitter] to the raw 3-D points (ARCore feature points
 * and, when enabled, raw depth) around the reticle. Used where ARCore has no plane, e.g. plain
 * walls and the face of a frame or a TV (docs/research/measurement-engine.md §2 item 3).
 *
 * @property fit the plane fit (residual feeds the uncertainty).
 * @property pointCount points the fit used as input.
 */
class LocalSurface(val fit: PlaneFit, val pointCount: Int, val timestampNs: Long)

/**
 * Evidence that something nearer than a surface lies on the reticle ray (2026-12-09 recording: a laptop over the floor).
 *
 * @property range robust (median) distance of the occluding points along the ray (m).
 * @property count occluding points behind that median (buffered samples; the same feature may count more than once).
 * @property sigmaM robust 1σ spread of their distances along the ray (m), never below [LocalSurfaceModel.OCCLUDER_SIGMA_FLOOR_M].
 */
class Occluder(val range: Double, val count: Int, val sigmaM: Double)

/** Result of intersecting the reticle ray with a [LocalSurface]. */
class SurfaceIntersection(
    val position: Vec3,
    /** Unit normal of the fitted plane, facing the camera. */
    val normal: Vec3,
    /** Distance along the ray (m). */
    val range: Double,
    /** Relative length error from the plane-offset uncertainty ([Uncertainty.planeBiasRel]). */
    val planeBiasRel: Double,
)

/**
 * Tunables for [LocalSurfaceModel]. Thresholds are placeholders for the bench test.
 *
 * @property maxPoints ring-buffer size. Points far from the reticle are filtered out before buffering
 *   (see [LocalSurfaceModel.addPoints]), so the buffer holds what the fit can use (M2 review minor 6).
 * @property maxAgeNanos points older than this are ignored (the map refines; old points drift).
 * @property coneRadiusMin / [coneRadiusRel] a point is "near the reticle" when its perpendicular
 *   distance from the reticle ray is below max(min, rel × distance along the ray).
 * @property minPoints points needed near the reticle before fitting.
 * @property maxRms fits with a larger RMS residual are not trusted (bumpy or two surfaces).
 * @property minInlierRatio fits whose inlier share is lower are not trusted.
 * @property minCosIncidence the reticle ray must hit the plane at least this steeply (cos of the
 *   angle to the normal; 0.26 ≈ 75°): grazing views amplify any plane error.
 * @property refitIntervalNanos at most one RANSAC fit per this interval.
 * @property bufferConeFactor points are buffered only within this multiple of the cone radius around the
 *   reticle ray of the frame they arrive with (the reticle moves, so the buffer cone is wider).
 * @property depthBandMin / [depthBandRel] with a raw hit distance h, only points whose distance along the
 *   ray is within max(min, rel × h) of h are fitted (M2 review M4: never fit a deeper layer, e.g. the floor
 *   around a box, and let it replace the nearer hit).
 */
class LocalSurfaceConfig(
    val maxPoints: Int = 2048,
    val maxAgeNanos: Long = 3_000_000_000L,
    val coneRadiusMin: Double = 0.04,
    val coneRadiusRel: Double = 0.07,
    val minPoints: Int = 24,
    val maxRms: Double = 0.008,
    val maxRmsMin: Double = 0.003,
    val maxRmsRel: Double = 0.008,
    val inlierMin: Double = 0.003,
    val inlierRel: Double = 0.01,
    val minInlierRatio: Double = 0.6,
    val minCosIncidence: Double = 0.26,
    val refitIntervalNanos: Long = 150_000_000L,
    val ransac: RansacConfig = RansacConfig(inlierThreshold = 0.01, maxIterations = 200, minInliers = 16),
    val bufferConeFactor: Double = 3.0,
    val depthBandMin: Double = 0.015,
    val depthBandRel: Double = 0.05,
) {
    /** RANSAC inlier band at [rangeM]: max([inlierMin], [inlierRel] × range), never above the room-scale band. */
    fun inlierThreshold(rangeM: Double): Double =
        kotlin.math.min(ransac.inlierThreshold, kotlin.math.max(inlierMin, inlierRel * rangeM))

    /** RMS limit at [rangeM]: max([maxRmsMin], [maxRmsRel] × range), never above [maxRms]. */
    fun rmsLimit(rangeM: Double): Double = kotlin.math.min(maxRms, kotlin.math.max(maxRmsMin, maxRmsRel * rangeM))
}

/**
 * Keeps recent world-space points and fits a local plane around the reticle ray on demand.
 * Not thread-safe; owned by the measurement worker.
 */
class LocalSurfaceModel(private val config: LocalSurfaceConfig = LocalSurfaceConfig()) {
    private val xs = DoubleArray(config.maxPoints)
    private val ys = DoubleArray(config.maxPoints)
    private val zs = DoubleArray(config.maxPoints)
    private val ts = LongArray(config.maxPoints)
    private var next = 0
    private var size = 0
    private var lastFitNs = Long.MIN_VALUE
    private var current: LocalSurface? = null
    private var lastHint: Double? = null
    private val near = ArrayList<Vec3>(256)
    private val occT = DoubleArray(config.maxPoints)
    private val occR = DoubleArray(config.maxPoints)
    private val occKey = LongArray(config.maxPoints)
    private val occIdx = IntArray(config.maxPoints)

    /** The latest accepted fit, if any. */
    val surface: LocalSurface? get() = current

    fun clear() {
        next = 0
        size = 0
        current = null
        lastFitNs = Long.MIN_VALUE
        lastHint = null
    }

    /**
     * Adds points given as packed x, y, z triplets (world, metres). With [ray] (the reticle ray of the
     * same frame) only points within [LocalSurfaceConfig.bufferConeFactor] × the cone radius are kept,
     * so a large cloud does not flush the points near the reticle out of the buffer.
     */
    fun addPoints(xyz: FloatArray, count: Int, timestampNs: Long, ray: Ray? = null) {
        val ox = ray?.origin?.x ?: 0.0; val oy = ray?.origin?.y ?: 0.0; val oz = ray?.origin?.z ?: 0.0
        val dx = ray?.direction?.x ?: 0.0; val dy = ray?.direction?.y ?: 0.0; val dz = ray?.direction?.z ?: 0.0
        for (i in 0 until count) {
            val x = xyz[i * 3].toDouble()
            val y = xyz[i * 3 + 1].toDouble()
            val z = xyz[i * 3 + 2].toDouble()
            if (!x.isFinite() || !y.isFinite() || !z.isFinite()) continue
            if (ray != null) {
                val rx = x - ox; val ry = y - oy; val rz = z - oz
                val t = rx * dx + ry * dy + rz * dz
                if (t < MIN_RANGE) continue
                val px = rx - dx * t; val py = ry - dy * t; val pz = rz - dz * t
                val r = config.bufferConeFactor * max(config.coneRadiusMin, config.coneRadiusRel * t)
                if (px * px + py * py + pz * pz > r * r) continue
            }
            xs[next] = x; ys[next] = y; zs[next] = z; ts[next] = timestampNs
            next = (next + 1) % config.maxPoints
            if (size < config.maxPoints) size++
        }
    }

    /**
     * Refits the plane around [ray] when the refit interval has passed. Returns the current surface
     * (possibly unchanged), or null when the points near the ray do not form a trustworthy plane.
     *
     * [rangeHint] is the distance of the raw (depth / feature) hit along the ray, when there is one:
     * only points in a depth band around it are fitted, so a deeper layer inside the cone (the floor
     * around a box top) cannot win the RANSAC vote (M2 review M4).
     */
    fun update(ray: Ray, nowNs: Long, rangeHint: Double? = null): LocalSurface? {
        val hint = rangeHint?.takeIf { it > 0 && it.isFinite() }
        val band = hint?.let { max(config.depthBandMin, config.depthBandRel * it) }
        val prev = lastHint
        // A hint that jumped to another depth layer forces a refit even inside the refit interval.
        val hintMoved = (hint == null) != (prev == null) || (hint != null && prev != null && kotlin.math.abs(hint - prev) > band!! / 2)
        if (lastFitNs != Long.MIN_VALUE && nowNs - lastFitNs < config.refitIntervalNanos && !hintMoved) return current
        lastFitNs = nowNs
        lastHint = hint
        near.clear()
        val o = ray.origin
        val d = ray.direction
        for (i in 0 until size) {
            if (nowNs - ts[i] > config.maxAgeNanos) continue
            val rx = xs[i] - o.x; val ry = ys[i] - o.y; val rz = zs[i] - o.z
            val t = rx * d.x + ry * d.y + rz * d.z
            if (t < MIN_RANGE) continue
            if (hint != null && kotlin.math.abs(t - hint) > band!!) continue
            val px = rx - d.x * t; val py = ry - d.y * t; val pz = rz - d.z * t
            val r = max(config.coneRadiusMin, config.coneRadiusRel * t)
            if (px * px + py * py + pz * pz <= r * r) near += Vec3(xs[i], ys[i], zs[i])
        }
        if (near.size < config.minPoints) {
            current = null
            return null
        }
        // W10 (research C7): inlier band and RMS limit scale with the range (tighter up close), capped at the room-scale
        // values so 1–3 m behaviour is unchanged.
        val range = hint ?: (near.sumOf { (it - o) dot d } / near.size)
        val tol = config.inlierThreshold(range)
        val ransac = RansacConfig(tol, config.ransac.maxIterations, config.ransac.confidence, config.ransac.minInliers)
        val fit = PlaneFitter.ransac(near, ransac)
        current = if (fit != null && fit.rmsResidual <= config.rmsLimit(range) && fit.inlierRatio >= config.minInlierRatio) {
            LocalSurface(fit, near.size, nowNs)
        } else {
            null
        }
        return current
    }

    /**
     * Intersects [ray] with the current surface, or null when there is none / the view is grazing.
     * [cameraPosition] gives the perpendicular camera distance for the plane-bias term.
     */
    fun intersect(ray: Ray, cameraPosition: Vec3): SurfaceIntersection? {
        val s = current ?: return null
        val plane = s.fit.plane.facing(ray.origin)
        val cos = abs(plane.normal dot ray.direction)
        if (cos < config.minCosIncidence) return null
        val t = plane.intersectDistance(ray, config.minCosIncidence) ?: return null
        val p = ray.pointAt(t)
        // The fit only describes the surface near its points; refuse far extrapolation.
        if (p.distanceTo(s.fit.centroid) > max(0.15, 0.15 * t)) return null
        val bias = runCatching { Uncertainty.planeBiasRel(s.fit, cameraPosition, p) }.getOrNull() ?: return null
        return SurfaceIntersection(p, plane.normal, t, bias)
    }

    /**
     * 2026-12-09 (PLAN v4): ARCore plane polygons ignore occlusion, so a plane hit can lie **behind** a nearer object
     * (the floor behind a laptop on the lap). Returns the nearer object when the buffered raw points (feature points and,
     * when on, raw depth) in a narrow cone around [ray] show one clearly in front of the surface at [surfacePoint]:
     * - nearer along the ray than [surfaceRange] by more than [occlusionMargin];
     * - off the surface towards the camera by more than that margin (so the surface's own points, which a slanted cone
     *   reaches at a shorter range, never count), when [surfaceNormal] is known;
     * - at least [OCCLUDER_MIN_POINTS] of them, clustered around their median, and at least [OCCLUDER_MIN_SHARE] of all
     *   the cone's points (a stray feature point repeated in the buffer is not an object).
     * Null when there is no such evidence (the surface stands).
     */
    fun occluderInFront(ray: Ray, nowNs: Long, surfacePoint: Vec3, surfaceNormal: Vec3?, surfaceRange: Double): Occluder? {
        if (!(surfaceRange > 0) || !surfaceRange.isFinite()) return null
        val margin = occlusionMargin(surfaceRange)
        val o = ray.origin
        val d = ray.direction
        // Normal facing the camera, so "in front" is positive.
        val n = surfaceNormal?.let { if ((it dot (o - surfacePoint)) < 0) it * -1.0 else it }
        var total = 0
        var k = 0
        for (i in 0 until size) {
            if (nowNs - ts[i] > config.maxAgeNanos) continue
            val rx = xs[i] - o.x; val ry = ys[i] - o.y; val rz = zs[i] - o.z
            val t = rx * d.x + ry * d.y + rz * d.z
            if (t < MIN_RANGE) continue
            val px = rx - d.x * t; val py = ry - d.y * t; val pz = rz - d.z * t
            val r = max(OCCLUDER_CONE_MIN_M, OCCLUDER_CONE_REL * t)
            if (px * px + py * py + pz * pz > r * r) continue
            total++
            if (t >= surfaceRange - margin) continue
            if (n != null) {
                val h = (xs[i] - surfacePoint.x) * n.x + (ys[i] - surfacePoint.y) * n.y + (zs[i] - surfacePoint.z) * n.z
                if (h <= margin) continue
            }
            occKey[k] = voxelKey(xs[i], ys[i], zs[i])
            occIdx[k] = i
            occT[k++] = t
        }
        if (k < OCCLUDER_MIN_POINTS || k < OCCLUDER_MIN_SHARE * total) return null
        // The same feature sits in the buffer once per point cloud: count distinct places, not samples.
        java.util.Arrays.sort(occKey, 0, k)
        var distinct = 1
        for (i in 1 until k) if (occKey[i] != occKey[i - 1]) distinct++
        if (distinct < OCCLUDER_MIN_DISTINCT) return null
        val med = median(occT, k)
        for (i in 0 until k) occR[i] = abs(occT[i] - med)
        val mad = 1.4826 * median(occR, k)
        val band = max(SurfaceChooser.tolerance(med), 3 * mad)
        var m = 0
        val inBand = ArrayList<Vec3>(k)
        for (i in 0 until k) if (abs(occT[i] - med) <= band) {
            occR[m++] = occT[i]
            val j = occIdx[i]
            inBand += Vec3(xs[j], ys[j], zs[j])
        }
        if (m < OCCLUDER_MIN_POINTS) return null
        val range = median(occR, m)
        // Gate v6: the points must be a surface that the ray itself crosses in front, not a slab beside the ray (the floor
        // in front of a wall when aiming just above the junction lies inside the cone, nearer, and off the wall plane).
        if (!crossesRay(inBand, ray, range, surfaceRange - margin, band)) return null
        for (i in 0 until m) occR[i] = abs(occR[i] - range)
        val sigma = max(OCCLUDER_SIGMA_FLOOR_M, 1.4826 * median(occR, m))
        return Occluder(range, m, sigma)
    }

    /**
     * True when [pts] (in-band occluder points) block [ray] itself: a plane fitted to them meets the ray in front of the
     * surface ([before]) and near their own range; with no trustworthy plane (too few or scattered points), they must
     * at least surround the ray (their mean perpendicular offset small against their spread), not sit on one side.
     */
    private fun crossesRay(pts: List<Vec3>, ray: Ray, range: Double, before: Double, band: Double): Boolean {
        val o = ray.origin
        val d = ray.direction
        val tol = config.inlierThreshold(range)
        val fit = if (pts.size >= 8) {
            PlaneFitter.ransac(pts, RansacConfig(tol, config.ransac.maxIterations, config.ransac.confidence, 6))
        } else {
            null
        }
        if (fit != null && fit.inlierRatio >= config.minInlierRatio && fit.rmsResidual <= config.rmsLimit(range)) {
            val t = fit.plane.intersectDistance(ray, 0.05) ?: return false
            return t > 0 && t < before && abs(t - range) <= max(band, 2 * tol)
        }
        var sx = 0.0; var sy = 0.0; var sz = 0.0; var spread = 0.0
        for (p in pts) {
            val r = p - o
            val t = r dot d
            val px = r.x - d.x * t; val py = r.y - d.y * t; val pz = r.z - d.z * t
            sx += px; sy += py; sz += pz
            spread += kotlin.math.sqrt(px * px + py * py + pz * pz)
        }
        val n = pts.size.toDouble()
        val skew = kotlin.math.sqrt(sx * sx + sy * sy + sz * sz) / n
        return skew <= OCCLUDER_MAX_SKEW * (spread / n)
    }

    /** A 3 mm voxel index of a point (21 bits per axis, ±3 km): repeated copies of one feature share it. */
    private fun voxelKey(x: Double, y: Double, z: Double): Long {
        fun q(v: Double) = (kotlin.math.floor(v / VOXEL_M).toLong() + (1L shl 20)) and 0x1FFFFF
        return (q(x) shl 42) or (q(y) shl 21) or q(z)
    }

    private fun median(v: DoubleArray, n: Int): Double {
        val s = v.copyOf(n)
        s.sort()
        return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2
    }

    companion object {
        private const val MIN_RANGE = 0.1

        /** Occlusion cone radius around the reticle ray (m), absolute part … (tunable on the bench). */
        const val OCCLUDER_CONE_MIN_M = 0.03

        /** … and relative to the distance along the ray: narrower than the fit cone, only what is under the crosshair. */
        const val OCCLUDER_CONE_REL = 0.05

        /** Fewest occluding samples before a surface is called occluded. */
        const val OCCLUDER_MIN_POINTS = 8

        /** … at no fewer than this many distinct 3 mm places (one feature repeated in the buffer is not an object). */
        const val OCCLUDER_MIN_DISTINCT = 4

        private const val VOXEL_M = 0.003

        /** Without a plane fit, occluder points must surround the ray: mean offset ≤ this × mean |offset|. */
        const val OCCLUDER_MAX_SKEW = 0.5

        /** Occluding samples must be at least this share of the cone's samples. */
        const val OCCLUDER_MIN_SHARE = 0.25

        /** Floor of an occluder's range σ (m). */
        const val OCCLUDER_SIGMA_FLOOR_M = 0.006

        /** A point is in front of a surface at [rangeM] when nearer (and off it) by more than this: max(1 cm, 3 %). */
        fun occlusionMargin(rangeM: Double): Double = max(0.01, 0.03 * rangeM)
    }
}
