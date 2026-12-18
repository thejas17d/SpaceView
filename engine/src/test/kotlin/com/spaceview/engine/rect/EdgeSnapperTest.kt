package com.spaceview.engine.rect

import com.spaceview.engine.Vec2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** PLAN v4: Apple-Measure-style snapping of the "+" aim to a strong edge or corner in the camera image. */
class EdgeSnapperTest {
    /**
     * A 96 × 96 image: a bright quadrant x' ≥ 0, y' ≥ 0 in a frame rotated by [rotDeg] around [corner] (so the corner of
     * the quadrant is at [corner]), 3 × 3 supersampled, with Gaussian noise.
     */
    private fun quadrant(corner: Vec2, rotDeg: Double, noise: Double = 2.0, contrast: Double = 120.0, seed: Long = 1): GrayImage {
        val w = 96; val h = 96
        val c = cos(Math.toRadians(rotDeg)); val s = sin(Math.toRadians(rotDeg))
        val rng = Random(seed)
        val px = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var acc = 0.0
            for (sy in 0 until 3) for (sx in 0 until 3) {
                val dx = x - 1.0 / 3 + sx / 3.0 - corner.x
                val dy = y - 1.0 / 3 + sy / 3.0 - corner.y
                val u = c * dx + s * dy
                val v = -s * dx + c * dy
                acc += if (u >= 0 && v >= 0) 70.0 + contrast else 70.0
            }
            px[y * w + x] = (acc / 9 + rng.nextGaussian() * noise).toFloat()
        }
        return GrayImage(w, h, px)
    }

    /** A single straight edge (bright for x' ≥ 0) through [p] rotated by [rotDeg]. */
    private fun edge(p: Vec2, rotDeg: Double, noise: Double = 2.0): GrayImage {
        val w = 96; val h = 96
        val c = cos(Math.toRadians(rotDeg)); val s = sin(Math.toRadians(rotDeg))
        val rng = Random(2)
        val px = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var acc = 0.0
            for (sy in 0 until 3) for (sx in 0 until 3) {
                val u = c * (x - 1.0 / 3 + sx / 3.0 - p.x) + s * (y - 1.0 / 3 + sy / 3.0 - p.y)
                acc += if (u >= 0) 190.0 else 70.0
            }
            px[y * w + x] = (acc / 9 + rng.nextGaussian() * noise).toFloat()
        }
        return GrayImage(w, h, px)
    }

    @Test fun snapsToANearbyCornerWithSubPixelAccuracy() {
        val corner = Vec2(50.3, 45.7)
        for (rot in listOf(0.0, 17.0, 33.0)) {
            val img = quadrant(corner, rot)
            val r = EdgeSnapper.snap(img, Vec2(55.0, 51.0), radiusPx = 10.0)
            assertNotNull("rot $rot", r)
            assertEquals("rot $rot", SnapKind.CORNER, r!!.kind)
            assertTrue("rot $rot: ${r.point.x}, ${r.point.y}", r.point.distanceTo(corner) < 0.5)
            assertTrue(r.sigmaPx in 0.05..1.0)
            // The normal points from the corner towards the aim.
            assertTrue((Vec2(55.0, 51.0) - r.point).let { it.x * r.normal.x + it.y * r.normal.y } > 0)
        }
    }

    @Test fun snapsOntoAStraightEdgeAlongItsNormalOnly() {
        val img = edge(Vec2(48.0, 48.0), 20.0)
        val aim = Vec2(44.0, 52.0)
        val r = EdgeSnapper.snap(img, aim, radiusPx = 10.0)!!
        assertEquals(SnapKind.EDGE, r.kind)
        // On the line: (p − (48, 48)) · n = 0 with n = (cos 20°, sin 20°).
        val n = Vec2(cos(Math.toRadians(20.0)), sin(Math.toRadians(20.0)))
        assertEquals(0.0, (r.point.x - 48.0) * n.x + (r.point.y - 48.0) * n.y, 0.3)
        // Only moved across the edge: the along-edge coordinate of the aim is kept.
        val t = Vec2(-n.y, n.x)
        assertEquals((aim.x - 48) * t.x + (aim.y - 48) * t.y, (r.point.x - 48) * t.x + (r.point.y - 48) * t.y, 0.3)
        // The normal points to the aim's side.
        assertTrue((aim - r.point).let { it.x * r.normal.x + it.y * r.normal.y } > 0)
    }

    @Test fun noSnapBeyondTheRadius() {
        val img = edge(Vec2(48.0, 48.0), 0.0)
        assertNull(EdgeSnapper.snap(img, Vec2(30.0, 48.0), radiusPx = 10.0)) // 18 px away
        assertNotNull(EdgeSnapper.snap(img, Vec2(40.0, 48.0), radiusPx = 10.0))
    }

    @Test fun noSnapOnFlatOrNoisyOrWeakTexture() {
        val rng = Random(4)
        val flat = GrayImage(96, 96, FloatArray(96 * 96) { (128 + rng.nextGaussian() * 3).toFloat() })
        assertNull(EdgeSnapper.snap(flat, Vec2(48.0, 48.0), 10.0))
        // A faint edge (contrast 10 grey levels: peak gradient 5 < 8) is not a strong edge.
        val faint = quadrant(Vec2(48.0, 48.0), 10.0, noise = 1.0, contrast = 10.0)
        assertNull(EdgeSnapper.snap(faint, Vec2(50.0, 50.0), 10.0))
    }

    @Test fun cornerOutsideTheRadiusFallsBackToTheNearEdge() {
        // Corner 14 px away, the vertical edge 3 px away: snap onto the edge.
        val img = quadrant(Vec2(40.0, 30.0), 0.0)
        val r = EdgeSnapper.snap(img, Vec2(43.0, 44.0), radiusPx = 10.0)!!
        assertEquals(SnapKind.EDGE, r.kind)
        assertTrue(abs(r.point.x - 40.0) < 0.4 || abs(r.point.y - 30.0) < 0.4)
        assertEquals(44.0, r.point.y, 0.5) // along the vertical edge the aim is kept
    }
}
