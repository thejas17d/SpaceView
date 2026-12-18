package com.spaceview.ar

import com.spaceview.engine.Plane
import com.spaceview.engine.Ray
import com.spaceview.engine.Vec2
import com.spaceview.engine.Vec3
import com.spaceview.engine.rect.GrayImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** PLAN v4: snapping never crosses a depth discontinuity, and the snapped pixel maps back to the view correctly. */
class ManualSnapTest {
    private fun p(hit: Double?, plane: Double?) = SnapProbe(hit, plane)

    @Test fun coplanarEdgeIsAccepted() {
        // A printed line / tile seam: both sides on the aimed plane.
        assertTrue(ManualSnap.accept(p(1.0, 1.0), p(0.99, 0.99), p(1.01, 1.01)))
        // No ARCore hit at the probes is no evidence against the snap.
        assertTrue(ManualSnap.accept(p(null, 1.0), p(null, 0.99), p(null, 1.01)))
    }

    @Test fun ownOutlineWithTheFloorBehindIsAccepted() {
        // Aim on a table top at 0.8 m; past the table edge the floor is 1.5 m away (farther): our own outline.
        assertTrue(ManualSnap.accept(p(0.8, 0.8), p(0.79, 0.79), p(1.5, 0.81)))
    }

    @Test fun anOccludingEdgeInFrontIsRefused() {
        // Aim on the floor at 2.0 m beside a table: across the edge the table top is at 1.2 m (nearer). Never snap onto
        // its silhouette: that edge is not on the floor.
        assertFalse(ManualSnap.accept(p(2.0, 2.0), p(2.0, 2.0), p(1.2, 2.02)))
        // The snapped pixel itself already lands on the nearer object.
        assertFalse(ManualSnap.accept(p(1.2, 2.0), p(2.0, 2.0), p(null, 2.02)))
    }

    @Test fun aimSideOffTheAimedPlaneIsRefused() {
        assertFalse(ManualSnap.accept(p(1.0, 1.0), p(1.3, 1.0), p(1.0, 1.0)))
        // Grazing / no plane intersection at the snapped pixel.
        assertFalse(ManualSnap.accept(p(1.0, null), p(1.0, 1.0), p(1.0, 1.0)))
    }

    @Test fun planeRangeIsMeasuredFromTheCameraAndRefusesGrazing() {
        val floor = Plane.fromPointNormal(Vec3.ZERO, Vec3.UP)
        val cam = Vec3(0.0, 1.0, 0.0)
        assertEquals(1.0, ManualSnap.planeRange(floor, Ray(cam, Vec3(0.0, -1.0, 0.0)))!!, 1e-9)
        assertNull(ManualSnap.planeRange(floor, Ray(cam, Vec3(0.0, -0.1, -1.0)))) // 84° from the normal
    }

    @Test fun lumaCropMapsSnappedPointsBackToViewPixels() {
        // Image = view rotated 90° (portrait view, landscape sensor) and scaled 0.5: image x = 0.5·vy, image y = 0.5·(W − vx).
        val img = GrayImage(20, 20, FloatArray(400))
        val crop = LumaCrop(img, x0 = 100, y0 = 200, aimX = 110.0, aimY = 210.0, jxx = 0.0, jxy = 0.5, jyx = -0.5, jyy = 0.0)
        assertEquals(Vec2(10.0, 10.0).x, crop.aimInCrop.x, 1e-12)
        // An image offset of +2 px in x is +4 view px in y.
        val off = crop.viewOffset(Vec2(12.0, 10.0))!!
        assertEquals(0.0, off.x, 1e-12)
        assertEquals(4.0, off.y, 1e-12)
        // +2 image px in y is −4 view px in x.
        val off2 = crop.viewOffset(Vec2(10.0, 12.0))!!
        assertEquals(-4.0, off2.x, 1e-12)
        assertEquals(0.5, crop.imagePxPerViewPx, 1e-12)
    }

    @Test fun snapSigmaOnlyEverGrowsTheLocalisation() {
        val c = ChosenPoint(Vec3(0.0, 0.0, -1.0), Vec3.UP, HitKind.PLANE, 1.0, 0.005, extraSigmaM = 0.002)
        val s = c.withExtraSigma(0.0015)
        assertEquals(0.0025, s.extraSigmaM, 1e-12)
        assertTrue(s.extraSigmaM >= c.extraSigmaM)
        assertEquals(c.extraSigmaM, c.withExtraSigma(0.0).extraSigmaM, 0.0)
    }
}
