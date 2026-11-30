package com.spaceview.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * W10 plane-first lifting for a flat object lying on (or hung against) a support surface (research
 * `close-range-and-rectangles.md` §3 rank 2, C4–C6; ARKit's raycast to an "existing plane, infinite").
 *
 * The object's corners are measured on a plane, not on sparse hits. Which plane, from the depth / feature points on
 * the object (at least [MIN_POINTS]; fewer is [Kind.NO_EVIDENCE] and the support plane is used as is):
 * - no plane when the points do not lie on **one** surface parallel to the support: their robust spread (1.4826 × MAD)
 *   exceeds [maxSpread] (clutter, a box seen across its edge, background showing through), or they sit more than
 *   [MAX_SHIFT_REL] × range off it. The caller must not lift onto it;
 * - the support plane itself when the median offset is within [agreeTolerance] plus 2 standard errors of that median
 *   (a thin sheet: statistically indistinguishable from the plane);
 * - otherwise the support plane shifted by the object's **thickness** (the median offset): a padded menu, a book, a TV
 *   standing proud of the wall on its bracket.
 *
 * **Sensor noise (PLAN v3.1 RC).** The research's 2 mm MAD limit is the right bound for a *bench* point set but far
 * below phone depth noise (ARCore raw depth ≈ 1–2 % of range), so taken literally every real depth sample "disagreed"
 * and a wired finder refused good rectangles. The spread limit is therefore max([MAX_MAD_M], [MAX_SPREAD_REL] × range),
 * and the agreement test allows for the median's own standard error (1.25 σ / √n).
 *
 * **σ (honest in every branch, RC review M1/M2).** Every lift carries a plane σ of max([PLANE_SIGMA_ABS_M],
 * [PLANE_SIGMA_REL] × range) (ARCore planes used to carry none), plus:
 * - [Kind.AGREES]: the offset it just measured and that offset's standard error, since the object is lifted onto the
 *   support although its median sits up to the band away from it;
 * - [Kind.SHIFTED]: the thickness estimate's standard error and [DEPTH_OFFSET_SIGMA_REL] × range (depth and tracking may
 *   disagree by a small range-proportional offset, which enters the thickness directly);
 * - [Kind.NO_EVIDENCE]: [unverifiedSigma], because nothing confirmed the object lies on the support: 1 % of range on a
 *   table or floor, 3 % on a wall, where mounted objects (a TV on its bracket, a whiteboard) commonly stand off it and a
 *   black screen or a blank board gives neither depth nor texture.
 *
 * **Hysteresis (RC review M3).** With the previous verdict passed in, a [Kind.SHIFTED] object goes back to
 * [Kind.AGREES] only once its median is inside the bare [agreeTolerance] (no standard-error allowance), so a thickness
 * near the band edge does not flip the lift plane every frame. [SupportTracker] pools the evidence across frames and
 * carries the previous verdict.
 */
object SupportPlane {
    enum class Kind {
        /** Not enough points on the object to check: the support plane is used, with a widened (unverified) σ. */
        NO_EVIDENCE,

        /** The points agree with the support plane. */
        AGREES,

        /** The plane is shifted by the object's thickness. */
        SHIFTED,

        /** The points do not lie on one parallel plane: do not lift onto it. */
        DISAGREES,
    }

    /**
     * @property plane the plane to lift onto (null when [kind] is [Kind.DISAGREES]).
     * @property thicknessM median offset of the object's points from the support plane (towards the camera > 0).
     * @property sigmaM 1σ of the plane's position along its normal.
     */
    class Result(val kind: Kind, val plane: Plane?, val thicknessM: Double, val sigmaM: Double) {
        /** The plane σ as a relative length error at [rangeM] (`planeBiasRel` of the measuring code). */
        fun biasRel(rangeM: Double): Double = if (rangeM > 0) sigmaM / rangeM else 0.0
    }

    /** Plane σ at [rangeM] (m). */
    fun planeSigma(rangeM: Double): Double = max(PLANE_SIGMA_ABS_M, PLANE_SIGMA_REL * rangeM.coerceAtLeast(0.0))

    /** Relative length error of a plane at [rangeM] (`planeBiasRel` for an ARCore plane hit). */
    fun biasRel(rangeM: Double): Double = if (rangeM > 0 && rangeM.isFinite()) planeSigma(rangeM) / rangeM else 0.0

    /** Agreement band at [rangeM] (m). */
    fun agreeTolerance(rangeM: Double): Double = max(AGREE_ABS_M, AGREE_REL * rangeM.coerceAtLeast(0.0))

    /** Largest robust spread (m) of the object's points that still counts as one surface at [rangeM]. */
    fun maxSpread(rangeM: Double): Double = max(MAX_MAD_M, MAX_SPREAD_REL * rangeM.coerceAtLeast(0.0))

    /**
     * Resolves the plane for an object whose depth / feature points are [objectPoints], lying on [support], seen from
     * [cameraPosition] at about [rangeM].
     */
    fun resolve(
        support: Plane,
        objectPoints: List<Vec3>,
        cameraPosition: Vec3,
        rangeM: Double,
        previous: Kind? = null,
        effectiveCount: Int? = null,
    ): Result {
        val facing = support.facing(cameraPosition)
        val range = rangeM.coerceAtLeast(0.0)
        val base = planeSigma(range)
        val offsets = objectPoints.filter { it.isFinite }.map { facing.signedDistance(it) }
        // The evidence count is the independent count: pooled frames repeat the same tracked points (the point cloud
        // returns its features every frame), so [effectiveCount] caps it (RC re-check R1).
        val n = min(offsets.size, effectiveCount ?: offsets.size)
        if (n < MIN_POINTS) return Result(Kind.NO_EVIDENCE, facing, 0.0, hypot(base, unverifiedSigma(facing, range)))
        val med = median(offsets)
        val spread = 1.4826 * median(offsets.map { abs(it - med) })
        if (spread > maxSpread(range) || abs(med) > MAX_SHIFT_REL * range) return Result(Kind.DISAGREES, null, med, base)
        // Standard error of a median ≈ 1.25 σ / √n, with the independent count n.
        val se = 1.25 * spread / sqrt(n.toDouble())
        val band = agreeTolerance(range) + if (previous == Kind.SHIFTED) 0.0 else 2 * se
        if (abs(med) <= band) return Result(Kind.AGREES, facing, med, sqrt(base * base + med * med + se * se))
        val offsetSigma = DEPTH_OFFSET_SIGMA_REL * range
        val shifted = Plane.fromPointNormal(facing.point + facing.normal * med, facing.normal)
        return Result(Kind.SHIFTED, shifted, med, sqrt(base * base + se * se + offsetSigma * offsetSigma))
    }

    private fun hypot(a: Double, b: Double) = sqrt(a * a + b * b)

    /**
     * Stand-off σ (m) of an unverified lift onto [support] at [rangeM]: [UNVERIFIED_SIGMA_REL_WALL] for a wall (normal
     * within 45° of horizontal), else [UNVERIFIED_SIGMA_REL].
     */
    fun unverifiedSigma(support: Plane, rangeM: Double): Double {
        val wall = abs(support.normal dot Vec3.UP) < WALL_MAX_UP_COS
        return (if (wall) UNVERIFIED_SIGMA_REL_WALL else UNVERIFIED_SIGMA_REL) * rangeM.coerceAtLeast(0.0)
    }

    private fun median(v: List<Double>): Double {
        val s = v.sorted()
        val n = s.size
        return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2
    }

    /** Points within this (or [AGREE_REL] × range) of the support plane agree with it (research: 2 mm / 0.5 %). */
    const val AGREE_ABS_M = 0.002
    const val AGREE_REL = 0.005

    /** A verdict (agree / shift / disagree) needs this many points on the object. */
    const val MIN_POINTS = 30

    /** The points are one surface while their robust spread is below this (m) … */
    const val MAX_MAD_M = 0.002

    /**
     * … or below this fraction of the range, whichever is larger: about 3× phone depth noise (≈ 1–2 % of range), so a
     * flat sheet at the noisy end is not refused half the time (RC review M3c). A background or a box edge in the quad
     * spreads far more. Tunable.
     */
    const val MAX_SPREAD_REL = 0.04

    /**
     * 1σ (fraction of range) of a lift that nothing confirmed ([Kind.NO_EVIDENCE]: no texture, no depth): the object
     * may stand off its support (RC review M1). Tunable on the bench.
     */
    const val UNVERIFIED_SIGMA_REL = 0.01

    /** The same on a wall, where mounted objects commonly stand 3–8 cm off it. Tunable on the bench. */
    const val UNVERIFIED_SIGMA_REL_WALL = 0.03

    /** A support whose normal is less than this cosine from straight up is a wall (45°). */
    const val WALL_MAX_UP_COS = 0.7071

    /** Points further off the support plane than this fraction of the range are not "on" it at all. */
    const val MAX_SHIFT_REL = 0.25

    /** 1σ range-proportional offset between depth and tracking, added to a shifted plane's σ. Tunable on the bench. */
    const val DEPTH_OFFSET_SIGMA_REL = 0.003

    /** Plane σ: max(1 mm, 0.5 % of range). Tunable on the bench. */
    const val PLANE_SIGMA_ABS_M = 0.001
    const val PLANE_SIGMA_REL = 0.005
}

/**
 * One detection frame's evidence, in world coordinates: [features] (point cloud) and [depth] (raw depth), each already
 * limited to the quad seen in that frame, taken at [timeMs].
 */
class EvidenceFrame(val timeMs: Long, val features: List<Vec3>, val depth: List<Vec3>) {
    val isEmpty: Boolean get() = features.isEmpty() && depth.isEmpty()
}

/**
 * The lift-plane verdict for the rectangle being locked (RC review M3, re-check R1/R2): [SupportPlane.resolve] on the
 * evidence of up to [maxFrames] recent detection frames, pooled, with the previous verdict for hysteresis.
 *
 * - **Always about the current quad (R2).** Every update re-selects each pooled frame's points with `onObject`, the
 *   caller's test against the quad found **now**, so points from an object the user panned away from do not count for
 *   the next one, even when the outline never cleared in between. Frames older than [maxAgeMs] are dropped.
 * - A frame without points (raw depth not ready, no texture) adds nothing and removes nothing, so once an object was seen
 *   SHIFTED, a few depth-less frames do not drop it back to the unverified support plane.
 * - Pooling steadies the median and the spread, so one noisy frame neither flips the plane nor refuses the object.
 * - **Independent count (R1).** Pooled frames repeat the same tracked features and the same smoothed surface, so both the
 *   minimum-evidence test and the median's standard error use the largest single frame's count, never the pooled count.
 * - The previous verdict is forgotten when the evidence runs out, so it cannot carry over to another object.
 *
 * [reset] when the search restarts or the rectangle is lost. Not thread-safe: one caller at a time (the finder's worker).
 */
class SupportTracker(private val maxFrames: Int = POOL_FRAMES, private val maxAgeMs: Long = MAX_AGE_MS) {
    private val frames = ArrayDeque<EvidenceFrame>()
    private var last: SupportPlane.Kind? = null

    /** The verdict of the last [update] that had evidence, null before (or after [reset], or once evidence ran out). */
    val lastKind: SupportPlane.Kind? get() = last

    fun reset() {
        frames.clear()
        last = null
    }

    /**
     * Adds [frame] and resolves [support] against the pool, each pooled frame's points re-selected by [onObject] (the
     * points of that frame on the quad found now).
     */
    fun update(
        support: Plane,
        frame: EvidenceFrame,
        cameraPosition: Vec3,
        rangeM: Double,
        onObject: (EvidenceFrame) -> List<Vec3>,
    ): SupportPlane.Result {
        if (!frame.isEmpty) frames.addLast(frame)
        while (frames.size > maxFrames) frames.removeFirst()
        while (frames.isNotEmpty() && frame.timeMs - frames.first().timeMs > maxAgeMs) frames.removeFirst()
        val selected = frames.map(onObject)
        val pooled = selected.flatten()
        val largest = selected.maxOfOrNull { it.size } ?: 0
        val r = SupportPlane.resolve(support, pooled, cameraPosition, rangeM, previous = last, effectiveCount = largest)
        last = if (r.kind == SupportPlane.Kind.NO_EVIDENCE) null else r.kind
        return r
    }

    companion object {
        /** Detection frames pooled (≈ 1 s at the finder's 10 Hz, about the lock's 8 steady frames). */
        const val POOL_FRAMES = 10

        /** Pooled frames older than this (ms) are dropped. */
        const val MAX_AGE_MS = 1_500L
    }
}
