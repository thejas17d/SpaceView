package com.spaceview.ar

import com.spaceview.engine.Pose
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.min

/**
 * W10 close-range rules (docs/PLAN-v3.1-precision.md, research `close-range-and-rectangles.md` §2–§3). Pure; each
 * piece is wired into the AR sessions by the caller.
 */

/** What the range guide tells the user about the distance to the surface under the crosshair. */
enum class RangeAdvice {
    /** In the good band (or no range yet). */
    OK,

    /** 0.25–0.35 m: allowed, with "Move back a little" (research §3 rank 1). */
    MOVE_BACK_HINT,

    /** Under 0.25 m: no point may be placed ("Too close. Move back."). */
    TOO_CLOSE,

    /** The object (its projected outline or detected quad) does not fit in the view with a margin: step back. */
    STEP_BACK,
}

/**
 * Range guide and refusal (research C1, §3 rank 1; Apple's "0.5–3 m", Google's "0.5–5 m" advice). Below
 * [REFUSE_BELOW_M] depth is unsupported and blur and focus dominate, so nothing is committed; up to [HINT_BELOW_M] the
 * user is asked to move back. Rectangle and scan modes also need the whole object in view ([fitsView]).
 */
object RangeGuide {
    /** Hard minimum range (m). Tunable from the bench (research §6). */
    const val REFUSE_BELOW_M = 0.25

    /** Soft minimum range (m): "Move back a little". */
    const val HINT_BELOW_M = 0.35

    /** The projected object must stay this fraction of the view's size inside every edge. */
    const val FIT_MARGIN = 0.05

    /** Advice for the camera → surface range [rangeM] (NaN / ≤ 0: no range, OK). */
    fun advise(rangeM: Double): RangeAdvice = when {
        !(rangeM > 0) || !rangeM.isFinite() -> RangeAdvice.OK
        rangeM < REFUSE_BELOW_M -> RangeAdvice.TOO_CLOSE
        rangeM < HINT_BELOW_M -> RangeAdvice.MOVE_BACK_HINT
        else -> RangeAdvice.OK
    }

    /** True when a point at [rangeM] may be committed. */
    fun mayCommit(rangeM: Double): Boolean = advise(rangeM) != RangeAdvice.TOO_CLOSE

    /**
     * True when every projected point ([xs], [ys] in view pixels; NaN = behind the camera) lies inside a [viewW] ×
     * [viewH] view with [FIT_MARGIN] to spare.
     */
    fun fitsView(xs: DoubleArray, ys: DoubleArray, viewW: Int, viewH: Int): Boolean {
        if (viewW <= 0 || viewH <= 0) return false
        val mx = FIT_MARGIN * viewW
        val my = FIT_MARGIN * viewH
        for (i in xs.indices) {
            val x = xs[i]
            val y = ys[i]
            if (!x.isFinite() || !y.isFinite()) return false
            if (x < mx || x > viewW - mx || y < my || y > viewH - my) return false
        }
        return true
    }

    /** [advise] combined with the fit check: an object that does not fit is [RangeAdvice.STEP_BACK] (if not too close). */
    fun adviseForObject(rangeM: Double, fits: Boolean): RangeAdvice {
        val a = advise(rangeM)
        return if (a == RangeAdvice.TOO_CLOSE || fits) a else RangeAdvice.STEP_BACK
    }
}

/**
 * Camera optics of one frame, from ARCore `ImageMetadata` (research §2.1, C9–C11). Any key may be missing per device.
 *
 * @property exposureNs sensor exposure time, or null when the key is missing.
 * @property focalPx focal length (CPU-image pixels) of this very frame.
 * @property lensMoving the lens is moving (LENS_STATE MOVING) or autofocus is scanning.
 */
class OpticsSample(val exposureNs: Long?, val focalPx: Double, val lensMoving: Boolean)

/**
 * Motion-blur and focus gate (research §3 rank 7). Blur in pixels ≈ t_exp · f · (ω + v / Z): the linear part grows as
 * 1/Z, so it dominates up close. Frames over the limit, or taken while the lens moves, are not averaged.
 */
object BlurGate {
    /** Exposure assumed when the metadata has none (1/30 s, indoors). */
    const val FALLBACK_EXPOSURE_NS = 33_333_333L

    /** Reticle samples are averaged only up to this blur (px). Tunable. */
    const val MAX_BLUR_SAMPLE_PX = 2.5

    /** Rectangle detection uses only frames up to this blur (px). Tunable. */
    const val MAX_BLUR_DETECT_PX = 2.0 // gate v7: 1 px starved detection indoors; the refiner holds ≤ 1 px at σ = 2 px blur

    /**
     * The sample blur limit applies only nearer than this (m) (gate v7): up close the linear blur term and the research
     * problem live; from 1 m on, the room-scale motion gate rules as before.
     */
    const val SAMPLE_BLUR_MAX_RANGE_M = 1.0

    /** Blur (px) for angular speed [angularRadS], linear speed [linearMS] at range [rangeM]. */
    fun blurPx(optics: OpticsSample, angularRadS: Double, linearMS: Double, rangeM: Double): Double {
        val t = (optics.exposureNs ?: FALLBACK_EXPOSURE_NS) / 1e9
        val z = if (rangeM > 0 && rangeM.isFinite()) rangeM else Double.POSITIVE_INFINITY
        return t * optics.focalPx * (angularRadS + linearMS / z)
    }

    /** True when a sample may be averaged: lens settled and blur within [maxPx]. */
    fun usable(optics: OpticsSample, angularRadS: Double, linearMS: Double, rangeM: Double, maxPx: Double = MAX_BLUR_SAMPLE_PX): Boolean =
        !optics.lensMoving && blurPx(optics, angularRadS, linearMS, rangeM) <= maxPx
}

/**
 * Scale warm-up (research C12, §3 rank 8): visual-inertial scale needs translation, not time. Until the camera has
 * travelled [MIN_PATH_M] in total and turned [MIN_TURN_DEG] in an AR session, hands-free drops and the rectangle finder
 * wait, and a point tapped on "+" is placed but its reading is provisional, with the wider warm-up ± ([TapRules]).
 * One [add] per distinct tracked frame. [reset] when a new AR session is attached (`MeasureSession.onSessionCreated`);
 * a short loss of tracking does **not** reset it, because ARCore keeps the map (and its scale) through a recovery.
 *
 * Path (gate v16): only motion of at least [MIN_STEP_M] from the last counted pose is added, so the per-frame tracking
 * jitter of a phone held still (≈ 1 mm a frame, which summed frame to frame reached 20 cm in a few seconds) adds
 * nothing. Slow real motion still counts in full, in [MIN_STEP_M] chunks: the steps are measured from that last counted
 * pose, not frame to frame. At most one chunk of real motion is left uncounted.
 */
class ScaleWarmUp {
    /** The last pose whose translation was counted (or skipped as a jump); jitter around it adds nothing. */
    private var last: Pose? = null
    private var first: Pose? = null
    private var path = 0.0
    private var maxTurn = 0.0

    /** Cumulative camera path (m) since the last reset. */
    val pathM: Double get() = path

    /** Largest rotation (deg) from the first pose since the last reset. */
    val turnDeg: Double get() = maxTurn

    /** True once both the path and the turn are enough. */
    val ready: Boolean get() = path >= MIN_PATH_M && maxTurn >= MIN_TURN_DEG

    /** 0..1 progress for a coaching ring (the weaker of the two conditions). */
    val progress: Double get() = min(min(1.0, path / MIN_PATH_M), min(1.0, maxTurn / MIN_TURN_DEG))

    fun add(pose: Pose) {
        if (!pose.translation.isFinite) return
        val l = last
        if (l == null) {
            last = pose
        } else {
            val step = l.translation.distanceTo(pose.translation)
            if (step >= MIN_STEP_M) {
                // A jump this large since the last counted pose is a relocalisation, not motion: it does not count.
                if (step < MAX_STEP_M) path += step
                last = pose
            }
        }
        if (first == null) first = pose
        maxTurn = maxOf(maxTurn, angleDeg(first!!, pose))
    }

    fun reset() {
        last = null
        first = null
        path = 0.0
        maxTurn = 0.0
    }

    private fun angleDeg(a: Pose, b: Pose): Double {
        val q1 = a.rotation
        val q2 = b.rotation
        val dot = abs(q1.x * q2.x + q1.y * q2.y + q1.z * q2.z + q1.w * q2.w).coerceAtMost(1.0)
        return Math.toDegrees(2 * acos(dot))
    }

    companion object {
        /** Cumulative camera translation needed before the first commit (m). Tunable. */
        const val MIN_PATH_M = 0.20

        /** Rotation change needed before the first commit (degrees). Tunable. */
        const val MIN_TURN_DEG = 10.0

        /**
         * Motion below this (m) from the last counted pose is tracking jitter, not travel (gate v16). Far above 1 mm
         * jitter (≈ 7σ of a frame-to-frame difference), far below the 20 cm needed.
         */
        const val MIN_STEP_M = 0.01

        private const val MAX_STEP_M = 0.25
    }
}

/** Gate V1: the W10 refusals also hold for a rectangle found by [RectangleFinder]. Pure. */
object DetectedRectangleRules {
    /** A detected rectangle may be committed only after the scale warm-up and with every corner beyond the hard minimum. */
    fun mayCommit(warmUpDone: Boolean, cornerRangesM: List<Double>): Boolean =
        warmUpDone && cornerRangesM.isNotEmpty() && cornerRangesM.all { RangeGuide.mayCommit(it) }

    /** The finder searches only while the crosshair is not too close and the warm-up is done. */
    fun maySearch(warmingUp: Boolean, crosshairRangeM: Double): Boolean = !warmingUp && RangeGuide.mayCommit(crosshairRangeM)
}

/**
 * Gate V2: while the rectangle finder searches for the first corner, the hands-free dwell is suspended so it cannot drop
 * a point at the object's centre first. The dwell comes back after [FALLBACK_MS] without a lock, or as soon as a point
 * exists (placed by "+" or by the finder). Pure; the clock is passed in.
 */
class FinderPriority {
    private var searchStartMs = -1L

    /** True while the dwell must wait for the finder. */
    fun dwellSuspended(nowMs: Long, finderActive: Boolean, points: Int, canSearch: Boolean = true): Boolean {
        if (!finderActive || points > 0) {
            searchStartMs = -1L
            return false
        }
        // Gate re-check N1: the head start only counts while the finder can actually search (not during the scale
        // warm-up or while too close); the dwell can't drop a point then either, so it simply keeps waiting.
        if (!canSearch) {
            searchStartMs = -1L
            return true
        }
        if (searchStartMs < 0) searchStartMs = nowMs
        return nowMs - searchStartMs < FALLBACK_MS
    }

    /** True once the finder had its chance and the dwell is back (show the fallback hint). */
    fun timedOut(nowMs: Long): Boolean = searchStartMs >= 0 && nowMs - searchStartMs >= FALLBACK_MS

    companion object {
        /** The finder's head start before the dwell returns (ms). Tunable from the device test. */
        const val FALLBACK_MS = 6_000L
    }
}

/**
 * "+" places the point **where it was tapped** (2026-12-01 user feedback: "the button should work when we click on it and
 * it should start measuring from there", "I don't want it to give false data"). Pure.
 *
 * - The tapped spot is the crosshair's surface point at the moment of the tap (the averaged estimate if one is ready,
 *   else the raw surface point). The point that is placed is the steady estimate **at that spot**: within [spotTolerance]
 *   of it. If the crosshair drifts away before the estimate is steady, nothing is placed ("hold steady"), rather than a
 *   point somewhere the user never tapped.
 * - A tap is never refused for the scale warm-up sweep any more; the reading is provisional instead ([extraScaleSigma]).
 */
object TapRules {
    /**
     * A tap with no surface under the crosshair takes the first surface point that appears within this (ms); later, the
     * phone may have panned anywhere, so the tap fails ("can't find a surface here") instead.
     */
    const val ADOPT_MS = 500L

    /** The placed estimate must be within max([SPOT_ABS_M], [SPOT_REL] × range) of the tapped spot. */
    const val SPOT_ABS_M = 0.005
    const val SPOT_REL = 0.01

    /**
     * 1σ relative scale error of a reading while the warm-up sweep is not done: visual-inertial scale is not settled
     * before the camera has translated (research C12). Tunable from TESTING §27.
     */
    const val WARMUP_SCALE_SIGMA_REL = 0.05

    /**
     * Residual 1σ relative scale error of a reading with a point tapped before the sweep, once it is done: ARCore refines
     * the anchored point, but how fully it removes the early scale error is a device-test question (TESTING §27).
     */
    const val WARMUP_RESIDUAL_SCALE_SIGMA_REL = 0.01

    /** How far (m) the placed estimate may be from the tapped spot at [rangeM]. */
    fun spotTolerance(rangeM: Double): Double =
        maxOf(SPOT_ABS_M, SPOT_REL * (if (rangeM.isFinite() && rangeM > 0) rangeM else 0.0))

    /** True when [estimate] (at [rangeM]) is the tapped spot [target]; a null target (no surface at the tap) accepts. */
    fun onSpot(target: com.spaceview.engine.Vec3?, estimate: com.spaceview.engine.Vec3, rangeM: Double): Boolean =
        target == null || target.distanceTo(estimate) <= spotTolerance(rangeM)

    /** The extra relative scale σ of a reading: while [warming], or once done if a point was tapped before the sweep. */
    fun extraScaleSigma(warming: Boolean, anyBeforeWarmUp: Boolean): Double = when {
        warming -> WARMUP_SCALE_SIGMA_REL
        anyBeforeWarmUp -> WARMUP_RESIDUAL_SCALE_SIGMA_REL
        else -> 0.0
    }
}
