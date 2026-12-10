package com.spaceview.ar

import com.spaceview.engine.BoxOrigin
import com.spaceview.engine.Pose
import com.spaceview.engine.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-01 Place accuracy round (Place audit M1, M2 and the below-floor minor). */
class PlaceAccuracyTest {
    private val camera = Pose(Vec3.ZERO)
    private var t = 0L

    private fun PlacementCore.frame(hit: SurfaceHit?): Boolean {
        t += 33_000_000L
        return onFrame(t, true, camera, hit, null)
    }

    private fun floorAt(y: Double, x: Double = 0.0, onPlane: Boolean = true) = SurfaceHit(Vec3(x, y, -2.0), Vec3.UP, onPlane)

    /** Teaches the core where the floor is (plane hits at y = −1.40 across the room). */
    private fun PlacementCore.learnFloor() {
        for (i in 0 until 40) frame(floorAt(-1.40, x = -1.0 + 0.05 * i))
    }

    private fun box() = PlacementCore(PlacedItem(0.5, 0.5, 0.5, BoxOrigin.BOTTOM_CENTER), SurfaceTarget.FLOOR)

    @Test fun aFloorItemStandsOnTheFloorNotOnAMirroredOrNoisyPoint() {
        val c = box()
        c.learnFloor()
        // A feature point mirrored 2.5 cm under a polished floor: the item still stands exactly on the floor.
        c.frame(floorAt(-1.425, onPlane = false))
        val p = (c.status.state as PlacementState.Preview).pose
        assertEquals(-1.40, p.translation.y, 1e-3)
        // Noise 1.5 cm above it (a rug, a noisy point): the same.
        c.frame(floorAt(-1.385, onPlane = false))
        assertEquals(-1.40, (c.status.state as PlacementState.Preview).pose.translation.y, 1e-3)
        assertFalse(c.status.notFloor)
    }

    @Test fun theRealFloorBelowAFurnitureEstimateIsNeverRefused() {
        // Re-review M1: ARCore made a plane only of a bed (0.45 m up); the glossy floor gives feature points only.
        val c = box()
        for (i in 0 until 40) c.frame(floorAt(-0.95, x = -1.0 + 0.05 * i))
        c.frame(floorAt(-1.40, onPlane = false))
        assertEquals(-1.40, (c.status.state as PlacementState.Preview).pose.translation.y, 1e-9)
        assertFalse(c.status.notFloor)
    }

    @Test fun aTableIsNotTheFloor() {
        val c = box()
        c.learnFloor()
        // The crosshair is on a 75 cm table top while the target is Floor: nothing is previewed, and the HUD says why.
        c.frame(floorAt(-0.65))
        assertEquals(PlacementState.Searching, c.status.state)
        assertTrue(c.status.notFloor)
        assertNull(c.drop())
        // With Table chosen, the same hit is fine (at its own height).
        c.setTarget(SurfaceTarget.TABLE)
        c.frame(floorAt(-0.65))
        assertEquals(-0.65, (c.status.state as PlacementState.Preview).pose.translation.y, 1e-9)
        assertFalse(c.status.notFloor)
    }

    @Test fun aWallTakesItsAngleOnlyFromAWallPlane() {
        val c = PlacementCore(PlacedItem(1.2, 0.7, 0.05, BoxOrigin.BACK_CENTER), SurfaceTarget.WALL)
        // A feature point whose normal is 10° off the wall's: it would leave a 1.2 m TV 10 cm off the wall at one end.
        val tilted = Vec3(kotlin.math.sin(Math.toRadians(10.0)), 0.0, kotlin.math.cos(Math.toRadians(10.0)))
        c.frame(SurfaceHit(Vec3(0.0, 0.0, -3.0), tilted, onPlane = false, kind = HitKind.FEATURE_POINT))
        assertEquals(PlacementState.Searching, c.status.state)
        assertTrue(c.status.wallUnsure)
        // A real vertical plane (in or past its polygon) is used.
        c.frame(SurfaceHit(Vec3(0.0, 0.0, -3.0), Vec3.UNIT_Z, onPlane = true, kind = HitKind.PLANE))
        assertTrue(c.status.state is PlacementState.Preview)
        assertFalse(c.status.wallUnsure)
    }

    @Test fun theExtendedPlaneBeatsALoneFeaturePointButNotAnObjectInFront() {
        fun hit(kind: HitKind, d: Double) = ArHit(Vec3(0.0, 0.0, -d), Vec3.UNIT_Z, kind, d, null)
        val plane = hit(HitKind.PLANE, 3.0)
        val ext = hit(HitKind.PLANE, 3.0)
        // An in-polygon plane is used as is.
        assertSame(plane, PlacementController.placementHit(plane, ext))
        // Nothing under the crosshair: the infinite plane alone is never used (past a table edge or a wall's end there
        // is no surface; re-review M2).
        assertNull(PlacementController.placementHit(null, ext))
        // A feature point on the plane (within the agreement band): the plane, for its exact height and angle.
        val onIt = hit(HitKind.FEATURE_POINT, 3.004)
        assertSame(ext, PlacementController.placementHit(onIt, ext))
        // A point 30 cm in front (an object): the point, not the wall behind it.
        val inFront = hit(HitKind.FEATURE_POINT, 2.7)
        assertSame(inFront, PlacementController.placementHit(inFront, ext))
        assertNull(PlacementController.placementHit(null, null))
    }

    @Test fun aReflectionBelowAPolishedFloorIsNeverUsed() {
        // Re-check advisory: just past the floor plane's outline, the best hit is a feature point mirrored 30 cm under a
        // polished floor, beyond the extended floor plane along the ray: the floor plane is used.
        val floorExt = ArHit(Vec3(0.0, -1.40, -2.0), Vec3.UP, HitKind.PLANE, 2.44, null)
        val mirrored = ArHit(Vec3(0.0, -1.70, -2.4), Vec3.UP, HitKind.FEATURE_POINT, 2.95, null)
        assertSame(floorExt, PlacementController.placementHit(mirrored, floorExt, floorY = -1.40))
        // Past a table edge the extended plane is the table (not the floor): the floor point behind it is kept.
        val tableExt = ArHit(Vec3(0.0, -0.65, -1.2), Vec3.UP, HitKind.PLANE, 1.37, null)
        val floorBehind = ArHit(Vec3(0.0, -1.40, -2.5), Vec3.UP, HitKind.FEATURE_POINT, 2.86, null)
        assertSame(floorBehind, PlacementController.placementHit(floorBehind, tableExt, floorY = -1.40))
        // Without a floor estimate nothing changes.
        assertSame(mirrored, PlacementController.placementHit(mirrored, floorExt, floorY = null))
    }

    @Test fun aWallItemNeverSinksIntoTheFloor() {
        val c = PlacementCore(PlacedItem(0.6, 1.0, 0.03, BoxOrigin.BACK_CENTER), SurfaceTarget.WALL)
        c.learnFloor()
        // Hung low: centre 0.30 m above the floor, a 1.0 m mirror reaches 0.20 m under it.
        c.frame(SurfaceHit(Vec3(0.0, -1.10, -3.0), Vec3.UNIT_Z))
        c.drop(); c.onAnchored(true)
        c.frame(null)
        assertTrue(c.status.belowFloor)
        // The height slider can't push it under the floor: the lowest it goes is the bottom edge on the floor.
        assertTrue(c.setCentreHeight(0.20))
        assertEquals(0.50, c.status.centreHeightM!!, 1e-6)
        assertFalse(c.status.belowFloor)
        assertTrue(c.setCentreHeight(1.45))
        assertEquals(1.45, c.status.centreHeightM!!, 1e-6)
    }

    @Test fun floorStandRules() {
        assertEquals(-1.0, PlacementMath.floorStandY(-1.02, -1.0)!!, 0.0)
        assertEquals(-1.0, PlacementMath.floorStandY(-0.975, -1.0)!!, 0.0)
        // 5 cm above (a step, a threshold): stood on as it is; 25 cm or more above: furniture, refused.
        assertEquals(-0.95, PlacementMath.floorStandY(-0.95, -1.0)!!, 0.0)
        assertNull(PlacementMath.floorStandY(-0.75, -1.0))
        // Below the estimate (the estimate sits on a bed over a glossy floor, or a sunken area): the hit, never refused.
        assertEquals(-1.45, PlacementMath.floorStandY(-1.45, -1.0)!!, 0.0)
        assertEquals(-0.95, PlacementMath.floorStandY(-0.95, null)!!, 0.0)
        assertTrue(PlacementMath.trustsWallNormal(HitKind.PLANE))
        assertFalse(PlacementMath.trustsWallNormal(HitKind.FEATURE_POINT))
        assertFalse(PlacementMath.trustsWallNormal(HitKind.DEPTH_POINT))
        assertFalse(PlacementMath.trustsWallNormal(null))
    }
}
