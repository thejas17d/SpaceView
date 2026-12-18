package com.spaceview.engine.lite

import com.spaceview.engine.Homography
import com.spaceview.engine.Measurement
import com.spaceview.engine.Uncertainty
import com.spaceview.engine.Vec2
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/**
 * A flat rectangle of known size lying in the same plane as the object (PLAN v4 Lite photo measure).
 *
 * @property longM / [shortM] side lengths (m); the long side is matched to the longer pair of tapped edges.
 * @property tolerance95M ≈95% manufacturing tolerance of each side (m).
 * @property cornerSigmaM σ of where a tapped corner really is (m): a bank card's corners are rounded (r 3.18 mm), so
 *   the user taps the imagined intersection of the edges; a sheet of paper has sharp corners.
 */
class ReferenceRect(val longM: Double, val shortM: Double, val tolerance95M: Double, val cornerSigmaM: Double) {
    init {
        require(longM > 0 && shortM > 0 && longM >= shortM && longM.isFinite()) { "bad reference size" }
        require(tolerance95M >= 0 && cornerSigmaM >= 0)
    }

    /** σ of each side length: the manufacturing tolerance and both of its corners. */
    val sideSigmaM: Double get() {
        val tol = tolerance95M / Uncertainty.K95
        return sqrt(tol * tol + 2 * cornerSigmaM * cornerSigmaM)
    }

    companion object {
        /** ISO/IEC 7810 ID-1 (bank, ID and most loyalty cards): 85.60 × 53.98 mm; width 85.47–85.72, height 53.92–54.03. */
        val CARD = ReferenceRect(0.08560, 0.05398, tolerance95M = 0.000125, cornerSigmaM = 0.0005)

        /** ISO 216 A4: 297 × 210 mm, tolerance ±2 mm for sides of 150–600 mm. */
        val A4 = ReferenceRect(0.297, 0.210, tolerance95M = 0.002, cornerSigmaM = 0.0003)

        /** A rectangle the user measured with a ruler or tape (±1 mm assumed per side). */
        fun typed(aM: Double, bM: Double): ReferenceRect? {
            if (!(aM > 0.01 && bM > 0.01 && aM < 10 && bM < 10)) return null
            return ReferenceRect(maxOf(aM, bM), minOf(aM, bM), tolerance95M = 0.001, cornerSigmaM = 0.0003)
        }
    }
}

/**
 * Photo measure with a reference: the 4 tapped corners of a [ReferenceRect] give a homography from the photo to the
 * reference's plane (engine [Homography]); a segment between two tapped object points is then measured in that plane.
 *
 * Valid **only for points on the reference's plane**: anything standing out of it (a box's front with the card on
 * the table) is wrong by an unknown amount, which the UI says. The ± covers:
 * - tap error of every point, the 4 reference corners included (σ in photo pixels, from the screen zoom);
 * - the reference's tolerance and corner definition;
 * - a residual model term [MODEL_REL95] (lens distortion left after the camera's correction, paper not quite flat).
 * Far outside the reference the corner errors grow quickly: past [MAX_REL95] the result is refused.
 */
object PhotoMeasure {
    /** Residual relative error (95%) of the planar model itself. */
    const val MODEL_REL95 = 0.01

    /** Results with a larger relative ±95 are refused (the reference is too small or too far from the object). */
    const val MAX_REL95 = 0.20

    enum class Refusal { BAD_REFERENCE, BEHIND_HORIZON, TOO_UNCERTAIN, TOO_SHORT, AMBIGUOUS_ORIENTATION }

    /** A length (m) or a refusal; [value] is null exactly when [refusal] is set. */
    class Result(val value: Measurement?, val refusal: Refusal?)

    /** Which side of the reference the first tapped edge (corner 0 → 1) is. */
    enum class Orientation { FIRST_EDGE_LONG, FIRST_EDGE_SHORT, AMBIGUOUS }

    /** Corners in clockwise screen order, first tap kept first. Null if they don't form a convex quad. */
    fun orderedCorners(corners: List<Vec2>): List<Vec2>? {
        if (corners.size != 4 || !Homography.isConvexQuad(corners)) return null
        return if (Homography.isClockwiseOnScreen(corners)) corners else listOf(corners[0], corners[3], corners[2], corners[1])
    }

    /**
     * Gate V1 fix: which tapped edge is the reference's long side, from the **metric** rectification, not from the
     * apparent lengths (foreshortening inverts those at oblique views: the long side running away from the camera
     * looks shorter).
     *
     * The homography H from the unit square to the tapped quad is K·[W₁r₁, W₂r₂, t] up to scale, so with the camera
     * matrix K the rectified aspect is W₁/W₂ = |K⁻¹h₁| / |K⁻¹h₂|. K: principal point at the photo centre, square
     * pixels, and the focal length from the orthogonality of r₁ and r₂ (the two vanishing points); when that has no
     * plausible solution (a nearly straight-on view, where the aspect hardly depends on f) a typical phone main
     * camera's f = [PRIOR_FOCAL_OF_LONG_SIDE] × the long side is used.
     *
     * AMBIGUOUS when the rectified aspect is not clearly nearer one assignment than the other (it lies less than half
     * way from 1:1 towards the reference's long:short). A square reference has no orientation to get wrong.
     */
    fun orientation(corners: List<Vec2>, ref: ReferenceRect, photoWidth: Int, photoHeight: Int): Orientation? {
        val c = orderedCorners(corners) ?: return null
        val refLog = ln(ref.longM / ref.shortM)
        if (refLog < SQUARE_LOG) return Orientation.FIRST_EDGE_LONG
        val r = rectifiedLogAspect(c, photoWidth, photoHeight) ?: return null
        return when {
            abs(r) < refLog * AMBIGUITY_FRACTION -> Orientation.AMBIGUOUS
            r > 0 -> Orientation.FIRST_EDGE_LONG
            else -> Orientation.FIRST_EDGE_SHORT
        }
    }

    /** ln(W₁/W₂) of the quad's true shape (edge 0→1 over edge 0→3), see [orientation]. Null for a degenerate quad. */
    internal fun rectifiedLogAspect(c: List<Vec2>, photoWidth: Int, photoHeight: Int): Double? {
        val unit = listOf(Vec2(0.0, 0.0), Vec2(1.0, 0.0), Vec2(1.0, 1.0), Vec2(0.0, 1.0))
        val m = (Homography.fromCorrespondences(unit, c) ?: return null).matrix
        val cx = photoWidth / 2.0; val cy = photoHeight / 2.0
        val longSide = max(photoWidth, photoHeight).toDouble()
        // Columns h1 = (m0, m3, m6), h2 = (m1, m4, m7), shifted to the principal point.
        val a1 = m[0] - cx * m[6]; val b1 = m[3] - cy * m[6]
        val a2 = m[1] - cx * m[7]; val b2 = m[4] - cy * m[7]
        val zz = m[6] * m[7]
        val f2 = if (abs(zz) > 1e-18) -(a1 * a2 + b1 * b2) / zz else Double.NaN
        val f = sqrt(f2).takeIf { f2 > 0 && it in MIN_FOCAL_OF_LONG_SIDE * longSide..MAX_FOCAL_OF_LONG_SIDE * longSide }
            ?: (PRIOR_FOCAL_OF_LONG_SIDE * longSide)
        val n1 = sqrt((a1 / f) * (a1 / f) + (b1 / f) * (b1 / f) + m[6] * m[6])
        val n2 = sqrt((a2 / f) * (a2 / f) + (b2 / f) * (b2 / f) + m[7] * m[7])
        if (!(n1 > 0 && n2 > 0) || !n1.isFinite() || !n2.isFinite()) return null
        return ln(n1 / n2)
    }

    /** Photo → reference plane (metres, origin at the first corner). Null for a degenerate quad. */
    fun planeHomography(corners: List<Vec2>, firstIsLong: Boolean, longM: Double, shortM: Double): Homography? {
        val c = orderedCorners(corners) ?: return null
        val w = if (firstIsLong) longM else shortM
        val h = if (firstIsLong) shortM else longM
        val dst = listOf(Vec2(0.0, 0.0), Vec2(w, 0.0), Vec2(w, h), Vec2(0.0, h))
        return Homography.fromCorrespondences(c, dst)
    }

    /**
     * The length between [a] and [b] (photo pixels) on the reference's plane.
     *
     * @param photoWidth / [photoHeight] the photo's size in pixels (principal point and focal prior, see [orientation]).
     * @param tapSigmaPx σ of every tapped point in photo pixels (the UI derives it from its zoom).
     * @param pointSigmasPx optional per-point σ (6 values: the 4 corners, then [a] and [b]); overrides [tapSigmaPx].
     */
    fun length(
        corners: List<Vec2>, ref: ReferenceRect, a: Vec2, b: Vec2,
        photoWidth: Int, photoHeight: Int,
        tapSigmaPx: Double, pointSigmasPx: DoubleArray? = null,
    ): Result {
        require(tapSigmaPx > 0 && tapSigmaPx.isFinite())
        require(photoWidth > 0 && photoHeight > 0)
        require(pointSigmasPx == null || pointSigmasPx.size == 6 && pointSigmasPx.all { it > 0 && it.isFinite() })
        val firstIsLong = when (orientation(corners, ref, photoWidth, photoHeight)) {
            null -> return Result(null, Refusal.BAD_REFERENCE)
            Orientation.AMBIGUOUS -> return Result(null, Refusal.AMBIGUOUS_ORIENTATION)
            Orientation.FIRST_EDGE_LONG -> true
            Orientation.FIRST_EDGE_SHORT -> false
        }
        val hom = planeHomography(corners, firstIsLong, ref.longM, ref.shortM) ?: return Result(null, Refusal.BAD_REFERENCE)
        if (!sameSide(hom, corners, a, b)) return Result(null, Refusal.BEHIND_HORIZON)
        // x = [8 corner coords, a.x, a.y, b.x, b.y, long, short]. The orientation is fixed above (a discrete choice).
        val x = DoubleArray(14)
        corners.forEachIndexed { i, p -> x[2 * i] = p.x; x[2 * i + 1] = p.y }
        x[8] = a.x; x[9] = a.y; x[10] = b.x; x[11] = b.y; x[12] = ref.longM; x[13] = ref.shortM
        val s = DoubleArray(14) { if (it < 12) pointSigmasPx?.get(it / 2) ?: tapSigmaPx else ref.sideSigmaM }
        val f = { p: DoubleArray ->
            val cs = List(4) { Vec2(p[2 * it], p[2 * it + 1]) }
            val h = planeHomography(cs, firstIsLong, p[12], p[13])
            if (h == null) Double.NaN else h.map(p[8], p[9]).distanceTo(h.map(p[10], p[11]))
        }
        val value = f(x)
        if (!value.isFinite()) return Result(null, Refusal.BAD_REFERENCE)
        if (value < MIN_LENGTH_M) return Result(null, Refusal.TOO_SHORT)
        val tapSigma = ErrorPropagation.sigma(x, s, f)
        if (!tapSigma.isFinite()) return Result(null, Refusal.TOO_UNCERTAIN)
        val model = value * MODEL_REL95 / Uncertainty.K95
        val m = Measurement(value, sqrt(tapSigma * tapSigma + model * model))
        return if (m.relative95 > MAX_REL95) Result(null, Refusal.TOO_UNCERTAIN) else Result(m, null)
    }

    /** A reference with ln(long/short) below this is treated as square (orientation irrelevant). */
    private const val SQUARE_LOG = 0.01

    /** The rectified aspect must lie at least this fraction of the way from 1:1 to the reference's aspect. */
    const val AMBIGUITY_FRACTION = 0.5

    /** Typical phone main camera (≈ 26 mm equivalent): f ≈ 0.75 × the photo's long side. */
    const val PRIOR_FOCAL_OF_LONG_SIDE = 0.75
    private const val MIN_FOCAL_OF_LONG_SIDE = 0.3
    private const val MAX_FOCAL_OF_LONG_SIDE = 3.0

    /**
     * σ of a tap in photo pixels: the finger's placement error on screen ([SCREEN_TAP_SIGMA_PX] at the current zoom)
     * converted to photo pixels, never below 1 photo pixel (edge definition).
     *
     * @param screenPxPerPhotoPx how many screen pixels one photo pixel covers at the zoom the point was placed.
     */
    fun tapSigmaPx(screenPxPerPhotoPx: Double): Double =
        max(1.0, SCREEN_TAP_SIGMA_PX / screenPxPerPhotoPx.coerceAtLeast(1e-6))

    /** σ of a dragged point on screen (px): the handle is dragged with a magnifier, not placed by a bare tap. */
    const val SCREEN_TAP_SIGMA_PX = 4.0

    /** Shorter results are refused (below what a photo can resolve honestly). */
    const val MIN_LENGTH_M = 0.005

    /** All points must lie on the same side of the plane's horizon as the reference (w of one sign). */
    private fun sameSide(h: Homography, corners: List<Vec2>, a: Vec2, b: Vec2): Boolean {
        val m = h.matrix
        fun w(p: Vec2) = m[6] * p.x + m[7] * p.y + m[8]
        val ref = w(Vec2(corners.sumOf { it.x } / 4, corners.sumOf { it.y } / 4))
        return listOf(a, b).all { w(it) * ref > 0 }
    }
}
