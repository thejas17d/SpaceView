package com.spaceview.engine.rect

import com.spaceview.engine.FaceReprojection
import com.spaceview.engine.Plane
import com.spaceview.engine.SupportPlane
import com.spaceview.engine.Vec2
import com.spaceview.engine.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs

/** PLAN v3.1 RC: the evidence a detected rectangle's lift rests on (gate V4 full fix) and its corner σ (gate v10). */
class QuadEvidenceTest {
    private val scene = SyntheticScene(distance = 1.5, rollDeg = 0.0, widthM = 1.0, heightM = 0.6)
    private val camera = scene.camera
    private val wall = Plane.fromPointNormal(Vec3.ZERO, Vec3.UNIT_Z)

    private fun pack(points: List<Vec3>): FloatArray {
        val out = FloatArray(points.size * 3)
        points.forEachIndexed { i, p -> out[3 * i] = p.x.toFloat(); out[3 * i + 1] = p.y.toFloat(); out[3 * i + 2] = p.z.toFloat() }
        return out
    }

    /** Points on a w × h rectangle centred at the origin at height z, with Gaussian noise along z. */
    private fun board(w: Double, h: Double, z: Double, noise: Double, n: Int, seed: Long = 3): List<Vec3> {
        val r = Random(seed)
        return List(n) { Vec3((r.nextDouble() - 0.5) * w, (r.nextDouble() - 0.5) * h, z + noise * r.nextGaussian()) }
    }

    @Test
    fun onlyPointsInsideTheShrunkQuadCount() {
        val quad = scene.trueCornersPx
        val inside = Vec3(0.0, 0.0, 0.0)
        val nearEdge = Vec3(0.48, 0.0, 0.0) // inside the quad, but within the 15 % inset band
        val outside = Vec3(0.8, 0.0, 0.0)
        val behind = Vec3(0.0, 0.0, 3.0) // behind the camera (camera at z = 1.5 looking down −z)
        val nan = Vec3(Double.NaN, 0.0, 0.0)
        val got = QuadEvidence.inside(pack(listOf(inside, nearEdge, outside, behind, nan)), 5, camera, quad)
        assertEquals(listOf(inside).map { it.x }, got.map { it.x })
        // With no inset the near-edge point counts too.
        assertEquals(2, QuadEvidence.inside(pack(listOf(inside, nearEdge, outside)), 3, camera, quad, inset = 0.0).size)
        // count limits the packed points read.
        assertEquals(0, QuadEvidence.inside(pack(listOf(inside)), 0, camera, quad).size)
    }

    @Test
    fun evidenceIsThinnedEvenly() {
        val many = board(0.4, 0.3, 0.0, 0.0, 5_000)
        val got = QuadEvidence.inside(pack(many), many.size, camera, scene.trueCornersPx)
        assertEquals(QuadEvidence.MAX_POINTS, got.size)
    }

    /**
     * Gate V4 scenario 2, full fix: a TV 8 cm proud of the wall on its bracket, 1.5 m away. The black screen made the
     * crosshair hit fall through to the wall, so the lift plane is the wall. Depth on the TV (1 % noise) shifts the
     * plane onto the TV and the width comes out right; lifting onto the wall would be over 5 % too wide.
     */
    @Test
    fun aTvProudOfTheWallIsMeasuredOnItsOwnSurface() {
        val proud = 0.08
        val tv = listOf(Vec3(-0.5, 0.3, proud), Vec3(0.5, 0.3, proud), Vec3(0.5, -0.3, proud), Vec3(-0.5, -0.3, proud))
        val px = tv.map { FaceReprojection.project(it, camera)!!.let { uv -> Vec2(uv[0], uv[1]) } }
        // Depth on the TV (and a margin around its quad), plus the wall around it (the wall behind the TV is hidden).
        val wallAround = board(3.0, 2.0, 0.0, 0.015, 3_000, seed = 9).filter { abs(it.x) > 0.7 || abs(it.y) > 0.5 }
        val depth = board(1.4, 1.0, proud, 0.015, 3_000) + wallAround
        val evidence = QuadEvidence.inside(pack(depth), depth.size, camera, px)
        val res = SupportPlane.resolve(wall, evidence, camera.pose.translation, 1.5)
        assertEquals(SupportPlane.Kind.SHIFTED, res.kind)
        assertEquals(proud, res.thicknessM, 0.005)

        fun width(plane: Plane): Double {
            val a = FaceReprojection.lift(px[0].x, px[0].y, camera, plane)!!
            val b = FaceReprojection.lift(px[1].x, px[1].y, camera, plane)!!
            return a.distanceTo(b)
        }
        val shifted = width(res.plane!!)
        assertTrue("shifted width error ${abs(shifted - 1.0)}", abs(shifted - 1.0) < 0.01)
        assertTrue("wall width ${width(wall)}", width(wall) > 1.04)
    }

    /**
     * RC review M1/n3: the same TV with a black screen gives no depth and too few features (a dozen on the bezel), so
     * nothing confirms the wall plane. The lift stays on the wall, but its σ must then cover a wall-mounted object's
     * stand-off: the 95 % plane term covers the 5.6 % the wall lift is off by.
     */
    @Test
    fun anUnverifiedLiftOntoAWallCarriesAStandOffSigma() {
        val proud = 0.08
        val tv = listOf(Vec3(-0.5, 0.3, proud), Vec3(0.5, 0.3, proud), Vec3(0.5, -0.3, proud), Vec3(-0.5, -0.3, proud))
        val px = tv.map { FaceReprojection.project(it, camera)!!.let { uv -> Vec2(uv[0], uv[1]) } }
        val bezel = List(12) { i -> Vec3(-0.44 + 0.08 * i, 0.28, proud) } // along the top bezel, inside the 5 % band
        val evidence = QuadEvidence.inside(pack(bezel), bezel.size, camera, px, QuadEvidence.FEATURE_INSET)
        assertTrue("bezel features count with the feature inset", evidence.size == bezel.size)
        val res = SupportPlane.resolve(wall, evidence, camera.pose.translation, 1.5)
        assertEquals(SupportPlane.Kind.NO_EVIDENCE, res.kind)
        val wallError = FaceReprojection.lift(px[0].x, px[0].y, camera, wall)!!
            .distanceTo(FaceReprojection.lift(px[1].x, px[1].y, camera, wall)!!) - 1.0
        assertTrue("1.96 σ_rel ${1.96 * res.biasRel(1.5)} ≥ wall error $wallError", 1.96 * res.biasRel(1.5) >= wallError)
        // On a table, an unverified sheet keeps the smaller allowance (paper is not penalised).
        val table = Plane.fromPointNormal(Vec3.ZERO, Vec3.UP)
        val onTable = SupportPlane.resolve(table, emptyList(), Vec3(0.0, 0.5, 0.0), 0.5)
        assertTrue(onTable.sigmaM < 0.5 * SupportPlane.UNVERIFIED_SIGMA_REL_WALL * 0.5)
    }

    @Test
    fun cornerSigmaKeepsThePlacementTermAndAddsDefinitionAndTilt() {
        val f = 920.0
        val origin = Vec3(0.0, 0.0, 1.0)
        val plane = wall
        val centre = Vec3.ZERO
        // Head-on at the pivot: no tilt term; placement = √(fit² + definition²) × range / f.
        val head = QuadEvidence.cornerSigma(centre, origin, centre, plane, f, 0.8)
        assertEquals(Math.sqrt(0.8 * 0.8 + 0.5 * 0.5) * 1.0 / f, head, 1e-12)
        // Never below the old placement formula (max(fit, 0.3 px) × range / f / cos).
        val corner = Vec3(0.3, 0.2, 0.0)
        val range = corner.distanceTo(origin)
        val cos = abs(plane.normal dot (corner - origin).normalized())
        val old = 0.8 * range / f / cos
        val now = QuadEvidence.cornerSigma(corner, origin, centre, plane, f, 0.8)
        assertTrue(now > old)
        // The tilt term: r · δ · tan(incidence).
        val r = corner.distanceTo(centre)
        val tan = Math.sqrt(1 - cos * cos) / cos
        val tilt = r * Math.toRadians(QuadEvidence.NORMAL_SIGMA_DEG) * tan
        val placement = Math.sqrt(0.8 * 0.8 + 0.5 * 0.5) * range / f / cos
        assertEquals(Math.sqrt(placement * placement + tilt * tilt), now, 1e-12)
        // A fit σ below the floor uses the floor.
        assertEquals(
            QuadEvidence.cornerSigma(corner, origin, centre, plane, f, QuadEvidence.MIN_FIT_SIGMA_PX),
            QuadEvidence.cornerSigma(corner, origin, centre, plane, f, 0.01),
            0.0,
        )
        // Further from the pivot means more tilt error.
        assertTrue(QuadEvidence.cornerSigma(corner * 2.0, origin, centre, plane, f, 0.8) > now)
    }
}
