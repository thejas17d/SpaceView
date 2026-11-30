package com.spaceview.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs

/** W10: plane-first lifting with a thickness estimate and a plane σ. */
class SupportPlaneTest {
    private val table = Plane.fromPointNormal(Vec3.ZERO, Vec3.UP)
    private val camera = Vec3(0.0, 0.45, 0.25)

    /** Points on the top face of a slab [thickness] thick, ±[noise] (m). */
    private fun slab(thickness: Double, noise: Double, n: Int = 80, seed: Long = 7): List<Vec3> {
        val r = Random(seed)
        return List(n) { Vec3(r.nextDouble() * 0.2 - 0.1, thickness + noise * r.nextGaussian(), r.nextDouble() * 0.28 - 0.14) }
    }

    /** Width of an A4 (0.21 m) whose top face is at [thickness], measured by lifting its corner rays onto [plane]. */
    private fun liftedWidth(plane: Plane, thickness: Double): Double {
        val a = Vec3(-0.105, thickness, 0.0)
        val b = Vec3(0.105, thickness, 0.0)
        val pa = plane.intersect(Ray(camera, a - camera), 0.05)!!
        val pb = plane.intersect(Ray(camera, b - camera), 0.05)!!
        return pa.distanceTo(pb)
    }

    @Test
    fun aSixMillimetreSlabShiftsThePlaneAndKeepsWidthWithinHalfAPercent() {
        val range = camera.length
        val r = SupportPlane.resolve(table, slab(0.006, 0.0005), camera, range)
        assertEquals(SupportPlane.Kind.SHIFTED, r.kind)
        assertEquals(0.006, r.thicknessM, 0.0005)
        val w = liftedWidth(r.plane!!, 0.006)
        assertTrue("width error ${abs(w - 0.21) / 0.21}", abs(w - 0.21) / 0.21 < 0.005)
        // Lifting onto the table itself would be over 1 % too wide.
        assertTrue(abs(liftedWidth(table, 0.006) - 0.21) / 0.21 > 0.01)
        assertTrue(r.sigmaM >= SupportPlane.planeSigma(range))
    }

    @Test
    fun aThinSheetAgreesWithTheSupportPlane() {
        val r = SupportPlane.resolve(table, slab(0.0003, 0.0005), camera, 0.5)
        assertEquals(SupportPlane.Kind.AGREES, r.kind)
        assertNotNull(r.plane)
        // RC review M2: the measured offset (and its standard error) stays in the σ although the sheet is lifted onto the
        // support itself.
        val base = SupportPlane.planeSigma(0.5)
        assertTrue(r.sigmaM >= Math.sqrt(base * base + r.thicknessM * r.thicknessM))
        assertEquals(base, r.sigmaM, 0.0002)
    }

    /**
     * RC review M2: a 3 mm menu seen through noisy points (deterministic: median 3 mm, robust spread 3.34 mm, n = 40) at
     * 0.35 m falls inside the agreement band (2 mm + 2 se = 3.32 mm) and is lifted onto the table; its σ keeps the
     * 3 mm offset and the median's standard error on top of the plane σ.
     */
    @Test
    fun anAgreeingOffsetStaysInTheSigma() {
        val r = SupportPlane.resolve(table, fixed(0.003), camera, 0.35)
        assertEquals(SupportPlane.Kind.AGREES, r.kind)
        assertEquals(0.003, r.thicknessM, 1e-12)
        val base = SupportPlane.planeSigma(0.35) // 1.75 mm
        val se = 1.25 * (1.4826 * 0.00225) / Math.sqrt(40.0)
        assertEquals(Math.sqrt(base * base + 0.003 * 0.003 + se * se), r.sigmaM, 1e-12)
    }

    @Test
    fun scatteredPointsDisagreeAndFewPointsAreNoEvidence() {
        val scattered = SupportPlane.resolve(table, slab(0.03, 0.05), camera, 0.5)
        assertEquals(SupportPlane.Kind.DISAGREES, scattered.kind)
        assertNull(scattered.plane)
        val few = SupportPlane.resolve(table, slab(0.006, 0.0005, n = 10), camera, 0.5)
        assertEquals(SupportPlane.Kind.NO_EVIDENCE, few.kind)
        assertNotNull(few.plane)
        // RC review M1: nothing confirmed the object lies on the support, so its σ is widened.
        val expected = Math.sqrt(SupportPlane.planeSigma(0.5).let { it * it } + (SupportPlane.UNVERIFIED_SIGMA_REL * 0.5).let { it * it })
        assertEquals(expected, few.sigmaM, 1e-12)
    }

    /** RC review M3: near the band edge the verdict does not flip back and forth. */
    @Test
    fun aShiftedObjectNeedsTheBareBandToAgreeAgain() {
        val range = 1.0
        val tol = SupportPlane.agreeTolerance(range) // 5 mm
        // Deterministic offsets: median exactly 5.8 mm, robust spread 3.34 mm, n = 40, so se = 0.66 mm and the fresh
        // agreement band is 5 + 1.32 = 6.32 mm: 5.8 mm agrees from scratch …
        val pts = fixed(0.0058)
        val fresh = SupportPlane.resolve(table, pts, camera, range)
        assertEquals(SupportPlane.Kind.AGREES, fresh.kind)
        assertEquals(0.0058, fresh.thicknessM, 1e-12)
        assertTrue(abs(fresh.thicknessM) > tol)
        // … but an object already SHIFTED stays SHIFTED until its median is inside the bare 5 mm.
        val kept = SupportPlane.resolve(table, pts, camera, range, previous = SupportPlane.Kind.SHIFTED)
        assertEquals(SupportPlane.Kind.SHIFTED, kept.kind)
        assertEquals(SupportPlane.Kind.AGREES, SupportPlane.resolve(table, fixed(0.001), camera, range, previous = SupportPlane.Kind.SHIFTED).kind)
    }

    /** 40 points whose offsets are [median] + 3 mm × a fixed symmetric pattern (median exactly [median], MAD 2.25 mm). */
    private fun fixed(median: Double): List<Vec3> {
        val z = doubleArrayOf(-1.5, -1.0, -0.5, -0.2, 0.2, 0.5, 1.0, 1.5)
        return List(40) { i -> Vec3(0.01 * i - 0.2, median + 0.003 * z[i % 8], 0.0) }
    }

    @Test
    fun pooledCorrelatedPointsDoNotShrinkTheStandardError() {
        val pts = slab(0.05, 0.02, n = 400, seed = 8)
        val all = SupportPlane.resolve(table, pts, camera, 1.0)
        // 400 pooled points that are really 40 independent ones (10 frames of the same surface).
        val forty = SupportPlane.resolve(table, pts, camera, 1.0, effectiveCount = 40)
        assertEquals(SupportPlane.Kind.SHIFTED, all.kind)
        assertEquals(SupportPlane.Kind.SHIFTED, forty.kind)
        assertEquals(all.thicknessM, forty.thicknessM, 0.0)
        assertTrue("${forty.sigmaM} > ${all.sigmaM}", forty.sigmaM > all.sigmaM)
        // Fewer independent points than MIN_POINTS is no evidence at all, however many pooled copies (RC re-check R1).
        assertEquals(SupportPlane.Kind.NO_EVIDENCE, SupportPlane.resolve(table, pts, camera, 1.0, effectiveCount = 10).kind)
    }

    /** RC review M3: the tracker pools evidence; frames without points neither erase it nor add to it. */
    @Test
    fun theTrackerPoolsEvidenceAndKeepsItThroughEmptyFrames() {
        val t = SupportTracker()
        val range = camera.length
        var now = 0L
        fun step(points: List<Vec3>, select: (EvidenceFrame) -> List<Vec3> = { it.depth }): SupportPlane.Result {
            now += 100
            return t.update(table, EvidenceFrame(now, emptyList(), points), camera, range, select)
        }
        val book = slab(0.02, 0.003, n = 40)
        assertEquals(SupportPlane.Kind.SHIFTED, step(book).kind)
        // A frame with no depth (not ready for this frame) and no features: still the book's own surface.
        val empty = step(emptyList())
        assertEquals(SupportPlane.Kind.SHIFTED, empty.kind)
        assertEquals(0.02, empty.thicknessM, 0.002)
        assertEquals(SupportPlane.Kind.SHIFTED, t.lastKind)
        // Pooled frames are correlated: the standard error uses the largest frame's count, not the pooled count.
        val more = List(5) { slab(0.02, 0.003, n = 40, seed = 100L + it) }
        more.forEach { step(it) }
        val pooled = step(emptyList())
        val naive = SupportPlane.resolve(table, book + more.flatten(), camera, range)
        assertEquals(naive.thicknessM, pooled.thicknessM, 0.0)
        assertTrue("pooled σ ${pooled.sigmaM} > naive ${naive.sigmaM}", pooled.sigmaM > naive.sigmaM)
        // Only the last POOL_FRAMES frames with points count; reset forgets everything.
        repeat(SupportTracker.POOL_FRAMES) { step(slab(0.0, 0.001, n = 40, seed = 200L + it)) }
        assertEquals(SupportPlane.Kind.AGREES, step(emptyList()).kind)
        t.reset()
        assertEquals(null, t.lastKind)
        assertEquals(SupportPlane.Kind.NO_EVIDENCE, step(emptyList()).kind)
    }

    /** RC re-check R1: a few features returned again every frame are a few points, not a pool of 30. */
    @Test
    fun repeatedFeaturesAreNotIndependentEvidence() {
        val t = SupportTracker()
        val four = slab(0.0, 0.0005, n = 4)
        var r: SupportPlane.Result? = null
        for (i in 1..10) r = t.update(table, EvidenceFrame(i * 100L, four, emptyList()), camera, 0.5) { it.features }
        assertEquals(SupportPlane.Kind.NO_EVIDENCE, r!!.kind)
        assertEquals(null, t.lastKind)
        // resolve itself: 40 pooled points with an independent count of 4 are no evidence.
        assertEquals(
            SupportPlane.Kind.NO_EVIDENCE,
            SupportPlane.resolve(table, List(10) { four }.flatten(), camera, 0.5, effectiveCount = 4).kind,
        )
    }

    /**
     * RC re-check R2: the user pans from a poster (agrees with the wall plane) to a black-screen TV beside it. The
     * TV's frames bring no points; the poster's pooled points no longer lie on the quad found now, so they do not count
     * for the TV, and the stale verdict is forgotten.
     */
    @Test
    fun evidenceIsAlwaysAboutTheQuadFoundNow() {
        val t = SupportTracker()
        val poster = slab(0.0, 0.0005, n = 60) // x in −0.1..0.1
        val onPoster: (EvidenceFrame) -> List<Vec3> = { f -> f.depth.filter { abs(it.x) <= 0.1 } }
        val onTv: (EvidenceFrame) -> List<Vec3> = { f -> f.depth.filter { it.x in 0.5..0.9 } }
        for (i in 1..5) assertEquals(SupportPlane.Kind.AGREES, t.update(table, EvidenceFrame(i * 100L, emptyList(), poster), camera, 0.5, onPoster).kind)
        val tv = t.update(table, EvidenceFrame(600L, emptyList(), emptyList()), camera, 0.5, onTv)
        assertEquals(SupportPlane.Kind.NO_EVIDENCE, tv.kind)
        assertEquals(null, t.lastKind)
        // And frames age out: the poster's evidence is gone 1.5 s later even for the poster's own quad.
        val later = t.update(table, EvidenceFrame(600L + SupportTracker.MAX_AGE_MS + 100, emptyList(), emptyList()), camera, 0.5, onPoster)
        assertEquals(SupportPlane.Kind.NO_EVIDENCE, later.kind)
    }

    /**
     * PLAN v3.1 RC: phone depth is noisy (≈ 1–2 % of range). A thin sheet seen through that noise must still agree with
     * its plane, and a thicker object must still shift it, instead of every real sample "disagreeing".
     */
    @Test
    fun realisticDepthNoiseStillAgreesOrShifts() {
        val range = camera.length // ≈ 0.52 m
        val noise = 0.01 * range
        val sheet = SupportPlane.resolve(table, slab(0.0, noise, n = 400), camera, range)
        assertEquals(SupportPlane.Kind.AGREES, sheet.kind)
        val book = SupportPlane.resolve(table, slab(0.02, noise, n = 400), camera, range)
        assertEquals(SupportPlane.Kind.SHIFTED, book.kind)
        assertEquals(0.02, book.thicknessM, 0.0015)
        // The shifted plane's σ includes the median's standard error and the depth-vs-tracking offset.
        val se = 1.25 * noise / Math.sqrt(400.0)
        val expected = Math.sqrt(
            SupportPlane.planeSigma(range).let { it * it } + se * se +
                (SupportPlane.DEPTH_OFFSET_SIGMA_REL * range).let { it * it },
        )
        assertEquals(expected, book.sigmaM, 0.25 * expected)
    }

    @Test
    fun backgroundShowingThroughOrAFarOffsetDisagrees() {
        // Half the points on the sheet, half 10 cm below (a frame's opening, a table edge in the quad): not one surface.
        val mixed = slab(0.0, 0.002, n = 100) + slab(-0.10, 0.002, n = 100, seed = 11)
        assertEquals(SupportPlane.Kind.DISAGREES, SupportPlane.resolve(table, mixed, camera, 0.5).kind)
        // Coherent points, but further off than a quarter of the range: not "on" this support at all.
        assertEquals(SupportPlane.Kind.DISAGREES, SupportPlane.resolve(table, slab(0.2, 0.001), camera, 0.5).kind)
        // The spread limit grows with range: 1.5 cm of noise is one surface at 1 m, but not at 0.3 m.
        val noisy = slab(0.0, 0.015, n = 400)
        assertTrue(SupportPlane.resolve(table, noisy, camera, 1.0).kind != SupportPlane.Kind.DISAGREES)
        assertEquals(SupportPlane.Kind.DISAGREES, SupportPlane.resolve(table, noisy, camera, 0.3).kind)
        assertEquals(SupportPlane.MAX_MAD_M, SupportPlane.maxSpread(0.05), 0.0)
    }

    @Test
    fun planeSigmaIsOneMillimetreOrHalfAPercent() {
        assertEquals(0.001, SupportPlane.planeSigma(0.1), 0.0)
        assertEquals(0.005, SupportPlane.planeSigma(1.0), 1e-12)
        assertEquals(0.005, SupportPlane.biasRel(1.0), 1e-12)
        assertEquals(0.0, SupportPlane.biasRel(0.0), 0.0)
        assertEquals(0.002, SupportPlane.agreeTolerance(0.3), 0.0)
        val r = SupportPlane.resolve(table, slab(0.006, 0.0005), camera, 0.5)
        assertEquals(r.sigmaM / 0.5, r.biasRel(0.5), 1e-12)
    }
}
