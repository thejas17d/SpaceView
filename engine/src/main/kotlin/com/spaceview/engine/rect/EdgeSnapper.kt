package com.spaceview.engine.rect

import com.spaceview.engine.Vec2
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** What the crosshair snapped to. */
enum class SnapKind { EDGE, CORNER }

/**
 * A snap of the aim point to an image feature (PLAN v4, Apple-Measure-style snapping of manual "+" points).
 *
 * @property point the snapped image point (px, same frame as the input image).
 * @property sigmaPx 1σ image error of the snapped feature itself (px). For an [SnapKind.EDGE] it is the error **across**
 *   the edge only: along the edge the user's aim is kept, so the caller must never shrink the aim error because of a
 *   snap; it only adds this term (an honest σ).
 * @property direction unit direction of the (first) edge, for the on-screen guide.
 * @property normal unit normal of that edge pointing towards the original aim point (the aim's side of the edge); for a
 *   corner, the unit vector from the corner towards the aim (or the first edge's normal when the aim is on the corner).
 */
class SnapResult(val point: Vec2, val kind: SnapKind, val sigmaPx: Double, val direction: Vec2, val normal: Vec2)

/**
 * Finds a strong straight edge or a corner within [radiusPx] of an aim point in a small grey image (W9 item 4, never
 * built until PLAN v4). Pure; thread-safe.
 * - The two dominant gradient orientations of the window (magnitude-weighted histogram, 5° bins).
 * - For each, the strongest edge offset along that normal; the side is refined to sub-pixel with [CornerRefiner].
 * - Two refined, non-parallel edges whose intersection lies within the radius and is supported by both edges: a CORNER.
 * - Else the nearest supported edge within the radius: an EDGE (the aim moves straight onto it).
 * Weak, curved or unsupported edges give null (no snap is better than a wrong one).
 */
object EdgeSnapper {
    /** A profile peak below this (grey levels per px) is not a "strong" edge for snapping (tunable). */
    const val MIN_SNAP_STRENGTH = 8.0

    /** A refined edge with a larger RMS residual (px) is not straight enough to snap to. */
    const val MAX_EDGE_RMS_PX = 1.0

    /** Two edges closer than this angle (degrees) are not a corner. */
    const val MIN_CORNER_ANGLE_DEG = 30.0

    /** Extra window (px) around the snap radius, so the edge has length to be refined on. */
    const val WINDOW_MARGIN_PX = 10

    /** Corner support: each edge must show at this distance (px) from the corner, on at least one side. */
    const val SUPPORT_PX = 3.0

    private const val BINS = 36

    fun snap(img: GrayImage, aim: Vec2, radiusPx: Double): SnapResult? {
        if (radiusPx <= 0 || img.width < 8 || img.height < 8) return null
        val half = (radiusPx + WINDOW_MARGIN_PX).toInt()
        val x0 = max(1, (aim.x - half).toInt())
        val y0 = max(1, (aim.y - half).toInt())
        val x1 = minOf(img.width - 2, (aim.x + half).toInt())
        val y1 = minOf(img.height - 2, (aim.y + half).toInt())
        if (x1 - x0 < 6 || y1 - y0 < 6) return null

        // Gradients of the window, once (no per-pixel allocation: this runs on the AR frame thread).
        val g = Grad(x0, y0, x1 - x0 + 1, y1 - y0 + 1)
        for (y in y0..y1) for (x in x0..x1) g.set(img, x, y)
        // Gradient orientation histogram (mod 180°).
        val hist = DoubleArray(BINS)
        for (i in 0 until g.w * g.h) {
            val m = g.m[i]
            if (m < MIN_SNAP_STRENGTH) continue
            var a = atan2(g.gy[i], g.gx[i])
            if (a < 0) a += PI
            hist[((a / PI) * BINS).toInt().coerceIn(0, BINS - 1)] += m
        }
        val smooth = DoubleArray(BINS) { i -> hist[(i + BINS - 1) % BINS] * 0.5 + hist[i] + hist[(i + 1) % BINS] * 0.5 }
        val p1 = smooth.indices.maxByOrNull { smooth[it] } ?: return null
        if (smooth[p1] <= 0) return null
        val minSep = (MIN_CORNER_ANGLE_DEG / 180.0 * BINS).toInt()
        val p2 = smooth.indices
            .filter { circDist(it, p1) >= minSep && smooth[it] >= 0.25 * smooth[p1] }
            .maxByOrNull { smooth[it] }

        val e1 = edgeAt(img, g, aim, binAngle(p1), half, radiusPx)
        val e2 = p2?.let { edgeAt(img, g, aim, binAngle(it), half, radiusPx) }
        val edges = listOfNotNull(e1, e2)
        if (edges.isEmpty()) return null

        if (e1 != null && e2 != null && abs(e1.direction cross e2.direction) >= sin(MIN_CORNER_ANGLE_DEG * PI / 180)) {
            val c = CornerRefiner.corner(e1, e2)
            if (c != null && c.point.distanceTo(aim) <= radiusPx && supported(img, c.point, e1) && supported(img, c.point, e2)) {
                val towards = aim - c.point
                val l = towards.length
                val n = if (l > 1e-6) towards * (1.0 / l) else aimSide(e1, aim)
                return SnapResult(c.point, SnapKind.CORNER, c.sigmaPx, e1.direction, n)
            }
        }
        // The nearest edge, with support right where the aim lands on it.
        var best: SnapResult? = null
        var bestD = Double.MAX_VALUE
        for (e in edges) {
            val d = e.distance(aim)
            if (abs(d) > radiusPx || abs(d) >= bestD) continue
            val foot = aim - e.normal * d
            if (strengthAcross(img, foot, e.normal) < MIN_SNAP_STRENGTH) continue
            bestD = abs(d)
            best = SnapResult(foot, SnapKind.EDGE, e.endSigmaPx, e.direction, aimSide(e, aim))
        }
        return best
    }

    /** The edge with gradient direction [theta] nearest-strongest to [aim]: located, refined, checked; or null. */
    private fun edgeAt(img: GrayImage, g: Grad, aim: Vec2, theta: Double, half: Int, radiusPx: Double): EdgeLine? {
        val n = Vec2(cos(theta), sin(theta))
        val dir = Vec2(-n.y, n.x)
        // Strength of edge pixels (orientation within ±12°) by offset along n, 1 px bins.
        val span = half
        val acc = DoubleArray(2 * span + 1)
        val cosTol = cos(12 * PI / 180)
        for (r in 0 until g.h) for (c in 0 until g.w) {
            val i = r * g.w + c
            val m = g.m[i]
            if (m < MIN_SNAP_STRENGTH) continue
            if (abs((g.gx[i] * n.x + g.gy[i] * n.y) / m) < cosTol) continue
            val s = (g.x0 + c - aim.x) * n.x + (g.y0 + r - aim.y) * n.y
            val bin = (s + span).toInt()
            if (bin in acc.indices) acc[bin] += m
        }
        // Strongest offset within the snap radius (a tie goes to the nearer one).
        var bestBin = -1
        for (i in acc.indices) {
            val s = i - span + 0.5
            if (abs(s) > radiusPx + 1) continue
            if (acc[i] <= 0) continue
            if (bestBin < 0 || acc[i] > acc[bestBin] * 1.05 ||
                (acc[i] >= acc[bestBin] / 1.05 && abs(s) < abs(bestBin - span + 0.5))
            ) bestBin = i
        }
        if (bestBin < 0) return null
        val c = aim + n * (bestBin - span + 0.5)
        val a = c - dir * half.toDouble()
        val b = c + dir * half.toDouble()
        val line = refineLine(img, a, b) ?: return null
        if (line.rmsPx > MAX_EDGE_RMS_PX) return null
        return line
    }

    /**
     * [CornerRefiner.refineSide]'s sub-pixel edge profile, sampled every pixel along the whole segment (an edge that ends
     * at a corner near the aim fills only part of it), then the same Tukey-robust line. Null below
     * [CornerRefiner.MIN_SAMPLES] strong samples.
     */
    private fun refineLine(img: GrayImage, a: Vec2, b: Vec2, searchPx: Double = 3.0): EdgeLine? {
        val d = b - a
        val len = d.length
        if (len < 4.0) return null
        val dir = d * (1.0 / len)
        val nrm = Vec2(-dir.y, dir.x)
        val n = len.toInt()
        val xs = DoubleArray(n)
        val ys = DoubleArray(n)
        val prof = DoubleArray((2 * searchPx).toInt() + 3)
        var k = 0
        for (i in 0 until n) {
            val px = a.x + dir.x * (i + 0.5)
            val py = a.y + dir.y * (i + 0.5)
            for (j in prof.indices) {
                val t = -searchPx - 1 + j
                prof[j] = img.sample(px + nrm.x * t, py + nrm.y * t)
            }
            var best = -1
            var bestG = 0.0
            for (j in 1 until prof.size - 1) {
                val g = abs(prof[j + 1] - prof[j - 1]) / 2
                if (g > bestG) { bestG = g; best = j }
            }
            if (best < 2 || best > prof.size - 3 || bestG < MIN_SNAP_STRENGTH) continue
            val gm = abs(prof[best] - prof[best - 2]) / 2
            val gp = abs(prof[best + 2] - prof[best]) / 2
            val den = gm - 2 * bestG + gp
            val off = if (den < 0) (0.5 * (gm - gp) / den).coerceIn(-0.5, 0.5) else 0.0
            val t = -searchPx - 1 + best + off
            xs[k] = px + nrm.x * t
            ys[k] = py + nrm.y * t
            k++
        }
        if (k < CornerRefiner.MIN_SAMPLES) return null
        return CornerRefiner.robustLine(xs, ys, k)
    }

    /** True when [line] shows a strong edge [SUPPORT_PX] from [corner] on at least one side along it. */
    private fun supported(img: GrayImage, corner: Vec2, line: EdgeLine): Boolean {
        val a = corner + line.direction * SUPPORT_PX
        val b = corner - line.direction * SUPPORT_PX
        return strengthAcross(img, a, line.normal) >= MIN_SNAP_STRENGTH || strengthAcross(img, b, line.normal) >= MIN_SNAP_STRENGTH
    }

    /** Peak central-difference strength across [normal] within ±1.5 px of [p] (grey levels per px). */
    internal fun strengthAcross(img: GrayImage, p: Vec2, normal: Vec2): Double {
        var best = 0.0
        var t = -1.5
        while (t <= 1.5) {
            val q = p + normal * t
            val g = abs(img.sample(q.x + normal.x, q.y + normal.y) - img.sample(q.x - normal.x, q.y - normal.y)) / 2
            if (g > best) best = g
            t += 0.5
        }
        return best
    }

    private fun aimSide(e: EdgeLine, aim: Vec2): Vec2 = if (e.distance(aim) >= 0) e.normal else e.normal * -1.0

    /** Sobel gradients of a window (divided by 8: grey levels per px, comparable with [CornerRefiner]'s difference). */
    private class Grad(val x0: Int, val y0: Int, val w: Int, val h: Int) {
        val gx = DoubleArray(w * h)
        val gy = DoubleArray(w * h)
        val m = DoubleArray(w * h)

        fun set(img: GrayImage, x: Int, y: Int) {
            fun p(dx: Int, dy: Int) = img[x + dx, y + dy].toDouble()
            val ax = (p(1, -1) + 2 * p(1, 0) + p(1, 1) - p(-1, -1) - 2 * p(-1, 0) - p(-1, 1)) / 8
            val ay = (p(-1, 1) + 2 * p(0, 1) + p(1, 1) - p(-1, -1) - 2 * p(0, -1) - p(1, -1)) / 8
            val i = (y - y0) * w + (x - x0)
            gx[i] = ax; gy[i] = ay; m[i] = sqrt(ax * ax + ay * ay)
        }
    }

    private fun binAngle(bin: Int): Double = (bin + 0.5) * PI / BINS

    private fun circDist(a: Int, b: Int): Int {
        val d = abs(a - b)
        return minOf(d, BINS - d)
    }
}
