package com.spaceview.ar

import com.spaceview.engine.Ray
import com.spaceview.engine.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * PLAN v4 / 2026-12-09 recording: a laptop on the lap, the floor behind it. ARCore returned only the floor PLANE hit
 * (polygons ignore occlusion), so the first point landed ~2 m away. The raw points under the crosshair must win.
 */
class OcclusionTest {
    // Seated user: phone 1.2 m above the floor, looking down-forward at 26.6° below the horizon.
    private val camera = Vec3(0.0, 1.2, 0.0)
    private val ray = Ray(camera, Vec3(0.0, -0.5, -1.0).normalized())
    private val floorRange = 1.2 / ray.direction.y.let { -it } // 2.68 m along the ray
    private val keyboardRange = 0.4
    private val keyboard = ray.pointAt(keyboardRange) // laptop keyboard (horizontal) under the crosshair
    private val floorHit = HitSample(ray.pointAt(floorRange), Vec3.UP, HitKind.PLANE, floorRange)

    /** Feature points on the keyboard plane around the crosshair (± [halfM]), with 1 mm noise. */
    private fun keyboardPoints(model: LocalSurfaceModel, n: Int, halfM: Double = 0.05, seed: Long = 3) {
        val rng = Random(seed)
        val pts = FloatArray(3 * n)
        for (i in 0 until n) {
            pts[3 * i] = (keyboard.x + (rng.nextDouble() * 2 - 1) * halfM).toFloat()
            pts[3 * i + 1] = (keyboard.y + rng.nextGaussian() * 0.001).toFloat()
            pts[3 * i + 2] = (keyboard.z + (rng.nextDouble() * 2 - 1) * halfM).toFloat()
        }
        model.addPoints(pts, n, 0L)
    }

    /**
     * Floor points around where the ray meets the floor (± [halfM]). With [laptopShadowM] > 0, floor points hidden by a
     * laptop of that half-size around the keyboard point are not seen (as on the device).
     */
    private fun floorPoints(model: LocalSurfaceModel, n: Int, halfM: Double = 0.3, seed: Long = 5, laptopShadowM: Double = 0.0) {
        val rng = Random(seed)
        val c = floorHit.position
        val pts = FloatArray(3 * n)
        var k = 0
        for (i in 0 until n) {
            val p = Vec3(c.x + (rng.nextDouble() * 2 - 1) * halfM, rng.nextGaussian() * 0.002, c.z + (rng.nextDouble() * 2 - 1) * halfM)
            if (laptopShadowM > 0) {
                // Where the camera → p line crosses the keyboard's height.
                val s = (camera.y - keyboard.y) / (camera.y - p.y)
                val q = camera + (p - camera) * s
                if (kotlin.math.abs(q.x - keyboard.x) < laptopShadowM && kotlin.math.abs(q.z - keyboard.z) < laptopShadowM) continue
            }
            pts[3 * k] = p.x.toFloat(); pts[3 * k + 1] = p.y.toFloat(); pts[3 * k + 2] = p.z.toFloat()
            k++
        }
        model.addPoints(pts, k, 0L)
    }

    @Test fun laptopOverFloorTheFirstPointLandsOnTheLaptop() {
        val model = LocalSurfaceModel()
        keyboardPoints(model, 80)
        floorPoints(model, 200, laptopShadowM = 0.15)
        val chosen = SurfaceChooser.choose(floorHit, model, ray, camera, 1L)
        assertNotNull("a textured keyboard under the crosshair must give a point", chosen)
        assertNotEquals(HitKind.PLANE, chosen!!.kind)
        assertEquals(keyboardRange, chosen.range, SurfaceChooser.tolerance(keyboardRange))
        assertEquals(keyboard.y, chosen.position.y, 0.01)
    }

    @Test fun occluderWithoutAFitIsAPointWithItsSpreadAsSigma() {
        // Scattered points at ~0.4 m (a bumpy object: no trustworthy plane) still beat the floor, with an honest extra σ.
        val model = LocalSurfaceModel()
        val rng = Random(9)
        val n = 40
        val pts = FloatArray(3 * n)
        for (i in 0 until n) {
            val p = ray.pointAt(keyboardRange + rng.nextGaussian() * 0.01) +
                Vec3(rng.nextGaussian() * 0.004, rng.nextGaussian() * 0.004, rng.nextGaussian() * 0.004)
            pts[3 * i] = p.x.toFloat(); pts[3 * i + 1] = p.y.toFloat(); pts[3 * i + 2] = p.z.toFloat()
        }
        model.addPoints(pts, n, 0L)
        val chosen = SurfaceChooser.choose(floorHit, model, ray, camera, 1L)!!
        assertEquals(keyboardRange, chosen.range, 0.02)
        if (chosen.kind == HitKind.FEATURE_POINT) assertTrue("σ ≥ the points' scatter", chosen.extraSigmaM >= 0.006)
    }

    @Test fun occludedPlaneWithTooLittleEvidenceIsRefusedNotUsed() {
        // 8–11 occluding samples: enough to know the floor is hidden, not enough to measure the object. Refuse.
        val model = LocalSurfaceModel()
        val pts = FloatArray(3 * 9)
        // A small object across the ray: 9 places on a ring of 1 cm around it, at 0.4 m (± 1 mm).
        val side = Vec3(1.0, 0.0, 0.0)
        val up = (side cross ray.direction).normalized()
        for (i in 0 until 9) {
            val a = 2 * Math.PI * i / 9
            val p = ray.pointAt(keyboardRange + ((i % 3) - 1) * 0.001) + side * (0.01 * kotlin.math.cos(a)) + up * (0.01 * kotlin.math.sin(a))
            pts[3 * i] = p.x.toFloat(); pts[3 * i + 1] = p.y.toFloat(); pts[3 * i + 2] = p.z.toFloat()
        }
        model.addPoints(pts, 9, 0L)
        assertNull(SurfaceChooser.choose(floorHit, model, ray, camera, 1L))
    }

    @Test fun anUnoccludedFloorStaysThePlane() {
        // Only floor points (the oblique cone reaches floor points at a shorter range: they are on the plane, not in front).
        val model = LocalSurfaceModel()
        floorPoints(model, 400, halfM = 0.5)
        val chosen = SurfaceChooser.choose(floorHit, model, ray, camera, 1L)!!
        assertEquals(HitKind.PLANE, chosen.kind)
        assertEquals(floorRange, chosen.range, 1e-9)
    }

    @Test fun aStrayFeaturePointDoesNotHideTheFloor() {
        val model = LocalSurfaceModel()
        floorPoints(model, 400, halfM = 0.5)
        // One spurious feature at 1 m, buffered 10 times (the same feature in successive clouds).
        val p = ray.pointAt(1.0)
        val pts = FloatArray(30) { i -> when (i % 3) { 0 -> p.x.toFloat(); 1 -> p.y.toFloat(); else -> p.z.toFloat() } }
        model.addPoints(pts, 10, 0L)
        // 10 ≥ the minimum count, but far below the cone's share: the floor stands.
        val occ = model.occluderInFront(ray, 1L, floorHit.position, Vec3.UP, floorRange)
        assertNull(occ)
        assertEquals(HitKind.PLANE, SurfaceChooser.choose(floorHit, model, ray, camera, 1L)!!.kind)
    }

    @Test fun oldEvidenceExpires() {
        val model = LocalSurfaceModel()
        keyboardPoints(model, 80)
        // 3 s later the laptop points have aged out of the buffer: the plane is used again.
        val later = LocalSurfaceConfig().maxAgeNanos + 1
        assertEquals(HitKind.PLANE, SurfaceChooser.choose(floorHit, model, ray, camera, later)!!.kind)
    }

    @Test fun aFitWithoutAHitIsCheckedForOcclusionToo() {
        // No ARCore hit at all; the RANSAC fit of the cone would be the dominant floor layer behind the laptop.
        val model = LocalSurfaceModel()
        keyboardPoints(model, 60)
        floorPoints(model, 600, halfM = 0.4, laptopShadowM = 0.15)
        val chosen = SurfaceChooser.choose(null, model, ray, camera, 1L)
        // Either the keyboard or nothing: never the floor 2.7 m away.
        if (chosen != null) assertEquals(keyboardRange, chosen.range, SurfaceChooser.tolerance(keyboardRange))
    }

    @Test fun aimJustAboveTheWallFloorJunctionKeepsTheWall() {
        // Gate v6: camera 1.2 m up, wall at z = −2, aim 5 cm above the junction. The textured floor in front of the wall
        // is inside the cone, nearer and off the wall plane, but the ray never crosses it before the wall.
        val cam = Vec3(0.0, 1.2, 0.0)
        val target = Vec3(0.0, 0.05, -2.0)
        val r = Ray(cam, target - cam)
        val wallHit = HitSample(target, Vec3(0.0, 0.0, 1.0), HitKind.PLANE, target.distanceTo(cam))
        val model = LocalSurfaceModel()
        val rng = Random(21)
        val n = 600
        val pts = FloatArray(3 * n)
        for (i in 0 until n) {
            val p = if (i % 2 == 0) {
                Vec3((rng.nextDouble() - 0.5) * 0.6, rng.nextGaussian() * 0.002, -2.0 + rng.nextDouble() * 0.5) // floor
            } else {
                Vec3((rng.nextDouble() - 0.5) * 0.6, rng.nextDouble() * 0.5, -2.0 + rng.nextGaussian() * 0.002) // wall
            }
            pts[3 * i] = p.x.toFloat(); pts[3 * i + 1] = p.y.toFloat(); pts[3 * i + 2] = p.z.toFloat()
        }
        model.addPoints(pts, n, 0L)
        assertNull(model.occluderInFront(r, 1L, wallHit.position, wallHit.normal, wallHit.distance))
        val chosen = SurfaceChooser.choose(wallHit, model, r, cam, 1L)!!
        assertEquals(HitKind.PLANE, chosen.kind)
        assertEquals(wallHit.distance, chosen.range, 1e-9)
    }
}
