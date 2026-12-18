package com.spaceview.engine.lite

import com.spaceview.engine.Homography
import com.spaceview.engine.Vec2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class PhotoMeasureTest {
    private companion object { const val W = 4000; const val H = 3000 }

    /** K·[r1 r2 t] for a camera tilted [tiltDeg] from looking straight down at the plane, yawed [yawDeg], plane origin at [t]. */
    private fun cameraAt(tiltDeg: Double, yawDeg: Double, t: DoubleArray): Homography {
        val f = 3000.0; val cx = 2000.0; val cy = 1500.0
        val tilt = Math.toRadians(tiltDeg); val yaw = Math.toRadians(yawDeg)
        val r1 = doubleArrayOf(cos(yaw), sin(yaw) * cos(tilt), sin(yaw) * sin(tilt))
        val r2 = doubleArrayOf(-sin(yaw), cos(yaw) * cos(tilt), cos(yaw) * sin(tilt))
        val m = DoubleArray(9)
        for (row in 0 until 3) {
            val k = when (row) { 0 -> doubleArrayOf(f, 0.0, cx); 1 -> doubleArrayOf(0.0, f, cy); else -> doubleArrayOf(0.0, 0.0, 1.0) }
            m[3 * row] = k[0] * r1[0] + k[1] * r1[1] + k[2] * r1[2]
            m[3 * row + 1] = k[0] * r2[0] + k[1] * r2[1] + k[2] * r2[2]
            m[3 * row + 2] = k[0] * t[0] + k[1] * t[1] + k[2] * t[2]
        }
        return Homography(m)
    }

    /**
     * Gate V1: the reference's long side runs away from the camera (plane Y is the depth axis), so it looks shorter
     * than its short side. A 200 mm line along the depth axis must come out inside its ±, never swapped.
     */
    private fun obliqueLongSideAway(ref: ReferenceRect, tiltDeg: Double): PhotoMeasure.Result {
        val cam = cameraAt(tiltDeg, 3.0, doubleArrayOf(-0.1, -0.05, 0.5))
        val wobble = doubleArrayOf(0.7, -0.5, -0.8, 0.6, 0.5, 0.8, -0.6, -0.7)
        var k = 0
        fun shot(x: Double, y: Double) = cam.map(x, y) + Vec2(wobble[k++ % 8], wobble[(k + 3) % 8])
        // First tapped edge along X = the reference's SHORT side; the long side along Y (away from the camera).
        val corners = listOf(shot(0.0, 0.0), shot(ref.shortM, 0.0), shot(ref.shortM, ref.longM), shot(0.0, ref.longM))
        val apparentFirst = corners[0].distanceTo(corners[1]) + corners[2].distanceTo(corners[3])
        val apparentSecond = corners[1].distanceTo(corners[2]) + corners[3].distanceTo(corners[0])
        // The scene really is the hard case: the long side looks shorter in the photo.
        if (ref.longM / ref.shortM > 1.3) assertTrue("long side should look shorter", apparentSecond < apparentFirst)
        return PhotoMeasure.length(corners, ref, shot(0.02, 0.05), shot(0.02, 0.25), W, H, 1.5)
    }

    @Test fun obliqueCardWithItsLongSideAwayIsNotSwapped() {
        val m = obliqueLongSideAway(ReferenceRect.CARD, 55.0).value!!
        assertTrue("${m.value} ± ${m.bound95}", abs(m.value - 0.200) <= m.bound95)
    }

    @Test fun obliqueA4WithItsLongSideAwayIsNotSwapped() {
        val m = obliqueLongSideAway(ReferenceRect.A4, 50.0).value!!
        assertTrue("${m.value} ± ${m.bound95}", abs(m.value - 0.200) <= m.bound95)
    }

    @Test fun nearSquareTypedReferenceIsRightOrRefusedNeverSwapped() {
        for (tilt in listOf(30.0, 40.0, 50.0)) {
            val r = obliqueLongSideAway(ReferenceRect.typed(0.30, 0.25)!!, tilt)
            val v = r.value
            if (v == null) assertEquals(PhotoMeasure.Refusal.AMBIGUOUS_ORIENTATION, r.refusal)
            else assertTrue("tilt $tilt: ${v.value} ± ${v.bound95}", abs(v.value - 0.200) <= v.bound95)
        }
        // A square reference has no orientation to get wrong.
        val sq = ReferenceRect.typed(0.2, 0.2)!!
        assertEquals(PhotoMeasure.Orientation.FIRST_EDGE_LONG, PhotoMeasure.orientation(listOf(Vec2(0.0, 0.0), Vec2(1.0, 0.0), Vec2(1.0, 1.0), Vec2(0.0, 1.0)), sq, W, H))
    }

    @Test fun anImplausibleShapeForTheReferenceIsAmbiguous() {
        // A straight-on square quad tapped for a card (aspect 1.59): neither assignment fits, so it is refused.
        val sq = listOf(Vec2(1000.0, 1000.0), Vec2(1500.0, 1000.0), Vec2(1500.0, 1500.0), Vec2(1000.0, 1500.0))
        assertEquals(PhotoMeasure.Orientation.AMBIGUOUS, PhotoMeasure.orientation(sq, ReferenceRect.CARD, W, H))
        assertEquals(PhotoMeasure.Refusal.AMBIGUOUS_ORIENTATION, PhotoMeasure.length(sq, ReferenceRect.CARD, Vec2(0.0, 0.0), Vec2(10.0, 0.0), W, H, 1.0).refusal)
    }

    /**
     * A synthetic phone camera looking down at a table at 35° from vertical, 0.6 m away, f = 3000 px, 4000 × 3000 px:
     * plane (X, Y metres) → photo pixels. Built as K · [r1 r2 t] so it is a real perspective view, not an affine one.
     */
    private val camera: Homography = run {
        val f = 3000.0; val cx = 2000.0; val cy = 1500.0
        val tilt = Math.toRadians(35.0); val yaw = Math.toRadians(8.0)
        // Rotation: yaw about the plane normal, then tilt about the camera x axis.
        val r1 = doubleArrayOf(cos(yaw), sin(yaw) * cos(tilt), sin(yaw) * sin(tilt))
        val r2 = doubleArrayOf(-sin(yaw), cos(yaw) * cos(tilt), cos(yaw) * sin(tilt))
        val t = doubleArrayOf(-0.2, -0.15, 0.6)
        val m = DoubleArray(9)
        for (row in 0 until 3) {
            val k = when (row) { 0 -> doubleArrayOf(f, 0.0, cx); 1 -> doubleArrayOf(0.0, f, cy); else -> doubleArrayOf(0.0, 0.0, 1.0) }
            m[3 * row] = k[0] * r1[0] + k[1] * r1[1] + k[2] * r1[2]
            m[3 * row + 1] = k[0] * r2[0] + k[1] * r2[1] + k[2] * r2[2]
            m[3 * row + 2] = k[0] * t[0] + k[1] * t[1] + k[2] * t[2]
        }
        Homography(m)
    }

    private val noise = doubleArrayOf(0.8, -0.6, -0.9, 0.4, 0.7, 0.9, -0.5, -0.8, 0.6, -0.7, -0.4, 0.9)
    private var k = 0
    private fun shot(x: Double, y: Double): Vec2 {
        val p = camera.map(x, y)
        val n = Vec2(noise[k % noise.size], noise[(k + 5) % noise.size]); k++
        return p + n
    }

    private fun card(ox: Double, oy: Double) =
        listOf(shot(ox, oy), shot(ox + 0.0856, oy), shot(ox + 0.0856, oy + 0.05398), shot(ox, oy + 0.05398))

    @Test fun a4MeasuredWithACardIsInsideItsPlusMinus() {
        val corners = card(0.05, 0.10)
        // A4 portrait beside the card: 210 mm across, 297 mm down.
        val a4 = listOf(Vec2(0.17, 0.02), Vec2(0.38, 0.02), Vec2(0.38, 0.317), Vec2(0.17, 0.317))
        val width = PhotoMeasure.length(corners, ReferenceRect.CARD, shot(a4[0].x, a4[0].y), shot(a4[1].x, a4[1].y), W, H, tapSigmaPx = 2.0)
        val height = PhotoMeasure.length(corners, ReferenceRect.CARD, shot(a4[1].x, a4[1].y), shot(a4[2].x, a4[2].y), W, H, tapSigmaPx = 2.0)
        for ((r, truth) in listOf(width to 0.210, height to 0.297)) {
            assertNotNull(r.value)
            val m = r.value!!
            assertTrue("error ${abs(m.value - truth)} > ±${m.bound95}", abs(m.value - truth) <= m.bound95)
            assertTrue("± should be honest but useful: ${m.relative95}", m.relative95 in 0.01..PhotoMeasure.MAX_REL95)
        }
    }

    @Test fun exactTapsGiveTheTrueLength() {
        val corners = listOf(camera.map(0.0, 0.0), camera.map(0.297, 0.0), camera.map(0.297, 0.21), camera.map(0.0, 0.21))
        val r = PhotoMeasure.length(corners, ReferenceRect.A4, camera.map(0.05, 0.3), camera.map(0.35, 0.3), W, H, tapSigmaPx = 1.0)
        assertEquals(0.30, r.value!!.value, 1e-6)
    }

    @Test fun cornerOrderAndWindingDoNotMatter() {
        val c = listOf(camera.map(0.0, 0.0), camera.map(0.0856, 0.0), camera.map(0.0856, 0.05398), camera.map(0.0, 0.05398))
        val a = camera.map(0.0, 0.2); val b = camera.map(0.1, 0.2)
        val ccw = listOf(c[0], c[3], c[2], c[1])
        val rotated = listOf(c[1], c[2], c[3], c[0])
        val base = PhotoMeasure.length(c, ReferenceRect.CARD, a, b, W, H, 1.0).value!!.value
        assertEquals(0.1, base, 1e-6)
        assertEquals(base, PhotoMeasure.length(ccw, ReferenceRect.CARD, a, b, W, H, 1.0).value!!.value, 1e-6)
        assertEquals(base, PhotoMeasure.length(rotated, ReferenceRect.CARD, a, b, W, H, 1.0).value!!.value, 1e-6)
    }

    @Test fun farFromASmallReferenceIsRefused() {
        val corners = card(0.0, 0.0)
        val r = PhotoMeasure.length(corners, ReferenceRect.CARD, camera.map(1.5, 1.2), camera.map(2.5, 1.2), W, H, tapSigmaPx = 6.0)
        assertNull(r.value)
        assertTrue(r.refusal == PhotoMeasure.Refusal.TOO_UNCERTAIN || r.refusal == PhotoMeasure.Refusal.BEHIND_HORIZON)
    }

    @Test fun degenerateReferenceAndTinyLengthsAreRefused() {
        val line = listOf(Vec2(0.0, 0.0), Vec2(10.0, 0.0), Vec2(20.0, 0.0), Vec2(30.0, 0.0))
        assertEquals(PhotoMeasure.Refusal.BAD_REFERENCE, PhotoMeasure.length(line, ReferenceRect.CARD, Vec2(1.0, 1.0), Vec2(2.0, 2.0), W, H, 1.0).refusal)
        val c = listOf(camera.map(0.0, 0.0), camera.map(0.297, 0.0), camera.map(0.297, 0.21), camera.map(0.0, 0.21))
        val p = camera.map(0.1, 0.1)
        assertEquals(PhotoMeasure.Refusal.TOO_SHORT, PhotoMeasure.length(c, ReferenceRect.A4, p, p, W, H, 1.0).refusal)
    }

    @Test fun pointBeyondThePlaneHorizonIsRefused() {
        val corners = listOf(camera.map(0.0, 0.0), camera.map(0.297, 0.0), camera.map(0.297, 0.21), camera.map(0.0, 0.21))
        val m = PhotoMeasure.planeHomography(corners, true, 0.297, 0.21)!!.matrix
        val q = Vec2(corners.sumOf { it.x } / 4, corners.sumOf { it.y } / 4)
        val wq = m[6] * q.x + m[7] * q.y + m[8]
        // Mirror the centroid across the photo's horizon line (w = 0): same |w|, opposite sign.
        val t = -2 * wq / (m[6] * m[6] + m[7] * m[7])
        val far = Vec2(q.x + t * m[6], q.y + t * m[7])
        assertEquals(PhotoMeasure.Refusal.BEHIND_HORIZON, PhotoMeasure.length(corners, ReferenceRect.A4, q, far, W, H, 1.0).refusal)
    }

    @Test fun perPointSigmasOverrideTheCommonOne() {
        val c = listOf(camera.map(0.0, 0.0), camera.map(0.0856, 0.0), camera.map(0.0856, 0.05398), camera.map(0.0, 0.05398))
        val a = camera.map(0.0, 0.1); val b = camera.map(0.15, 0.1)
        val coarse = PhotoMeasure.length(c, ReferenceRect.CARD, a, b, W, H, 4.0).value!!
        val fine = PhotoMeasure.length(c, ReferenceRect.CARD, a, b, W, H, 4.0, DoubleArray(6) { 1.0 }).value!!
        assertTrue(fine.sigma < coarse.sigma)
        assertEquals(coarse.value, fine.value, 1e-12)
    }

    @Test fun referenceSizes() {
        assertEquals(0.0856, ReferenceRect.CARD.longM, 0.0)
        assertEquals(0.05398, ReferenceRect.CARD.shortM, 0.0)
        assertTrue(ReferenceRect.CARD.sideSigmaM > 0.0005)
        val typed = ReferenceRect.typed(0.1, 0.3)!!
        assertEquals(0.3, typed.longM, 0.0)
        assertNull(ReferenceRect.typed(0.0, 0.3))
        assertEquals(1.0, PhotoMeasure.tapSigmaPx(10.0), 0.0)
        assertEquals(8.0, PhotoMeasure.tapSigmaPx(0.5), 1e-9)
    }
}
