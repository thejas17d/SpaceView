package com.spaceview.ar

import com.google.ar.core.Frame
import com.spaceview.engine.Plane
import com.spaceview.engine.Ray
import com.spaceview.engine.Vec2
import com.spaceview.engine.rect.EdgeSnapper
import com.spaceview.engine.rect.SnapKind
import kotlin.math.abs

/**
 * A snap applied to this frame's aim (PLAN v4, Apple-Measure-style edge / corner snapping of the "+" point).
 *
 * @property hit the surface point under the snapped pixel: the snapped ray meets the **aimed surface's** plane (the point
 *   never jumps to another depth layer).
 * @property ray the snapped ray (from the camera centre).
 * @property viewX / [viewY] the snapped view pixel; [dirX] / [dirY] the unit edge direction in view pixels (the guide).
 * @property sigmaPx the snapped feature's own image error (CPU-image px), added to the aim error in quadrature.
 */
internal class AppliedSnap(
    val hit: ArHit,
    val ray: Ray,
    val kind: SnapKind,
    val viewX: Float,
    val viewY: Float,
    val dirX: Float,
    val dirY: Float,
    val sigmaPx: Double,
)

/** One probe of the depth-discontinuity guard: ARCore's hit range along a probe ray and the aimed plane's range there. */
internal class SnapProbe(val hitRange: Double?, val planeRange: Double?)

/**
 * Snaps the crosshair to a strong image edge / corner (main thread, cheap: a ~40 × 40 luma window and up to 3 extra hit
 * tests when a candidate is found). "Never across a depth discontinuity" ([accept]).
 */
internal object ManualSnap {
    /** Snap radius as a fraction of the view width (≈ 32 px on a 1080-px-wide screen; bench-tunable). */
    const val RADIUS_VIEW_FRAC = 0.03

    /** A held snap is kept out to this multiple of the snap radius. */
    const val RELEASE_FACTOR = 1.4

    /** Depth probes sit this fraction of the view width on each side of the snapped edge / corner. */
    const val PROBE_VIEW_FRAC = 0.012

    /** The snapped ray must meet the aimed plane at least this steeply (cos to its normal, as [LocalSurfaceConfig]). */
    const val MIN_COS_INCIDENCE = 0.26

    /**
     * The depth-discontinuity rule. [snap] is the snapped pixel itself, [inner] a probe on the aim's side of the
     * feature, [outer] one on the far side. Refused when anything is **nearer** than the aimed plane there (the
     * edge belongs to an object in front, e.g. the silhouette of a table seen from the floor), or when the aim's side
     * itself does not lie on the aimed plane. A farther far side is fine: it is our own surface's outline (a table edge
     * with the floor behind it). No hit at a probe is no evidence either way.
     */
    fun accept(snap: SnapProbe, inner: SnapProbe, outer: SnapProbe): Boolean {
        if (snap.planeRange == null) return false
        if (nearer(snap) || nearer(outer)) return false
        val ih = inner.hitRange
        val ip = inner.planeRange
        if (ih != null && ip != null && abs(ih - ip) > SurfaceChooser.tolerance(ip)) return false
        return true
    }

    private fun nearer(p: SnapProbe): Boolean {
        val h = p.hitRange ?: return false
        val pl = p.planeRange ?: return false
        return h < pl - SurfaceChooser.tolerance(pl)
    }

    /** Range of [plane] along [ray] (from the camera), or null when grazing / behind. */
    fun planeRange(plane: Plane, ray: Ray): Double? {
        if (abs(plane.normal dot ray.direction) < MIN_COS_INCIDENCE) return null
        return plane.intersectDistance(ray, MIN_COS_INCIDENCE)?.takeIf { it > 0 }
    }

    /** Main thread: the snap for this frame's [hit] at view pixel ([cx], [cy]), or null (no feature, or refused). */
    fun trySnap(
        frame: Frame,
        vp: ViewProjection,
        hit: ArHit,
        cx: Float,
        cy: Float,
        viewPxPerImagePx: Double,
        wasSnapped: Boolean = false,
    ): AppliedSnap? {
        val normal = hit.normal ?: return null
        if (!(viewPxPerImagePx > 0) || !viewPxPerImagePx.isFinite()) return null
        // Hysteresis: a held snap lets go only past [RELEASE_FACTOR] × the radius (no on/off flicker at its edge, which
        // would restart the steadiness window every frame).
        val radiusImg = RADIUS_VIEW_FRAC * vp.widthPx / viewPxPerImagePx * (if (wasSnapped) RELEASE_FACTOR else 1.0)
        if (!(radiusImg >= 2.0)) return null
        val crop = FrameReaders.lumaCrop(frame, cx, cy, (radiusImg + EdgeSnapper.WINDOW_MARGIN_PX + 2).toInt()) ?: return null
        val r = EdgeSnapper.snap(crop.image, crop.aimInCrop, radiusImg) ?: return null
        val off = crop.viewOffset(r.point) ?: return null
        val sx = cx + off.x
        val sy = cy + off.y
        val dirV = crop.viewVector(r.direction.x, r.direction.y)?.unit() ?: return null
        val nrmV = crop.viewVector(r.normal.x, r.normal.y)?.unit() ?: return null
        val plane = Plane.fromPointNormal(hit.position, normal)
        val probe = PROBE_VIEW_FRAC * vp.widthPx
        val snapProbe = probe(frame, vp, plane, sx, sy)
        val inner = probe(frame, vp, plane, sx + nrmV.x * probe, sy + nrmV.y * probe)
        val outer = probe(frame, vp, plane, sx - nrmV.x * probe, sy - nrmV.y * probe)
        if (!accept(snapProbe, inner, outer)) return null
        val ray = vp.rayThrough(sx, sy) ?: return null
        val t = snapProbe.planeRange ?: return null
        val p = ray.pointAt(t)
        return AppliedSnap(
            ArHit(p, hit.normal, hit.kind, t, hit.trackable), ray, r.kind,
            sx.toFloat(), sy.toFloat(), dirV.x.toFloat(), dirV.y.toFloat(), r.sigmaPx,
        )
    }

    private fun probe(frame: Frame, vp: ViewProjection, plane: Plane, x: Double, y: Double): SnapProbe {
        val ray = vp.rayThrough(x, y) ?: return SnapProbe(null, null)
        val planeT = planeRange(plane, ray)
        val h = FrameReaders.centreHit(frame, x.toFloat(), y.toFloat())
        val hitT = h?.let { (it.position - ray.origin) dot ray.direction }
        return SnapProbe(hitT, planeT)
    }

    private fun Vec2.unit(): Vec2? = length.takeIf { it > 1e-9 }?.let { Vec2(x / it, y / it) }
}
