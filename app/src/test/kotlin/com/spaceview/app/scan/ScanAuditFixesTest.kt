package com.spaceview.app.scan

import com.spaceview.app.gallery.GalleryFormatter
import com.spaceview.app.gallery.GalleryFormatter.EditUnit
import com.spaceview.app.scan.imaging.CornerSnap
import com.spaceview.app.scan.imaging.QuarterTurns
import com.spaceview.ar.FaceChoice
import com.spaceview.ar.FrontFace
import com.spaceview.ar.ScanOutline
import com.spaceview.ar.ScanShape
import com.spaceview.data.gallery.Dimension
import com.spaceview.data.gallery.GalleryItem
import com.spaceview.data.gallery.GalleryRepository
import com.spaceview.data.gallery.ObjectKind
import com.spaceview.engine.CameraIntrinsics
import com.spaceview.engine.CaptureCamera
import com.spaceview.engine.DeviceTier
import com.spaceview.engine.FaceReprojection
import com.spaceview.engine.Measurement
import com.spaceview.engine.Pose
import com.spaceview.engine.Quality
import com.spaceview.engine.Uncertainty
import com.spaceview.engine.UnitPreference
import com.spaceview.engine.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.sqrt

/** The 2026-12-01 Scan → Review → Save → Gallery → Share audit: pure checks of the Review-side fixes. */
class ScanAuditFixesTest {
    private val frame = listOf(Vec3(-0.3, 1.4, 0.0), Vec3(0.3, 1.4, 0.0), Vec3(0.3, 1.0, 0.0), Vec3(-0.3, 1.0, 0.0))
    private val face = FrontFace(frame, Vec3.UNIT_Z)
    private val choice = FaceChoice(0, Vec3.UP, Vec3.UNIT_Z)

    private fun m(value: Double, bound95: Double) = Measurement(value, bound95 / Uncertainty.K95)

    private fun flat(w: Measurement = m(0.6, 0.012), h: Measurement = m(0.4, 0.011), quality: Quality = Quality.FAIR) =
        ScanOutline(ScanShape.FLAT, w, h, null, m(sqrt(0.52), 0.013), quality, false, true, face, choice)

    private fun item(v: ScanValues, kind: ObjectKind) = GalleryItem(
        id = 1, kind = kind, width = v.width, height = v.height, depth = v.depth, quality = v.quality, calibrated = false,
        deviceTier = DeviceTier.NO_DEPTH, arcoreVersion = null, label = null, createdAt = 0, updatedAt = 0,
        modelFile = File("m.glb"), photoFile = null, thumbnailFile = null, bytes = 0,
    )

    /** Item 1: the Review's edit dialog saved untouched (or with its pre-filled text) creates no edit. */
    @Test
    fun anUntouchedEditDialogMakesNoEdit() {
        val measured = ScanDraftBuilder.values(ObjectKind.FRAME, flat()).width
        assertFalse(measured.isEstimate)
        for (unit in EditUnit.entries) {
            assertNull("$unit: opened and saved", reviewEditValue(null, measured, unit))
            assertNull("$unit: the pre-filled text", reviewEditValue(GalleryFormatter.editText(measured.meters, unit), measured, unit))
            assertNull("$unit: the pre-filled text with spaces", reviewEditValue(" " + GalleryFormatter.editText(measured.meters, unit) + " ", measured, unit))
        }
        // An untouched field follows a unit switch without becoming typed text.
        assertNull(GalleryFormatter.convertTyped(listOf(null), EditUnit.CM, EditUnit.IN).single())
        // A real change is an edit, in metres.
        assertEquals(0.5, reviewEditValue("50", measured, EditUnit.CM)!!, 1e-12)
        assertEquals(0.6096, reviewEditValue("24", measured, EditUnit.IN)!!, 1e-9)
    }

    /** Item 2: the gallery-full card writes the sizes as the gallery does: "~" on preset and typed sides, one ±. */
    @Test
    fun galleryFullTextMatchesTheGalleryAndMarksEstimates() {
        for (pref in UnitPreference.entries) {
            val v = ScanDraftBuilder.values(ObjectKind.FRAME, flat())
            val text = ScanDraftBuilder.compactText(ObjectKind.FRAME, v, pref)
            val g = item(v, ObjectKind.FRAME)
            assertEquals(pref.name, "${GalleryFormatter.compactDims(g, pref)} (${GalleryFormatter.maxPlusMinus(g, pref)})", text)
            assertTrue("$pref: the preset depth is marked: $text", text.contains(" × ~"))
            assertTrue("$pref: one ±: $text", text.contains("(± "))
        }
        val typed = ScanDraftBuilder.values(ObjectKind.FRAME, flat(), mapOf(ScanDim.WIDTH to 0.61))
        assertTrue(ScanDraftBuilder.compactText(ObjectKind.FRAME, typed, UnitPreference.METRIC).startsWith("~"))
        val all = mapOf(ScanDim.WIDTH to 0.61, ScanDim.HEIGHT to 0.41, ScanDim.DEPTH to 0.02)
        val none = ScanDraftBuilder.compactText(ObjectKind.FRAME, ScanDraftBuilder.values(ObjectKind.FRAME, flat(), all), UnitPreference.METRIC)
        assertFalse("nothing measured: no ±: $none", none.contains("±"))
    }

    /** Item 3: typing a side never raises the badge; the Review uses the gallery's rule. */
    @Test
    fun anEditNeverRaisesTheReviewBadge() {
        // AR rated the outline FAIR; the height alone would be GOOD (±3 mm on 40 cm).
        val o = flat(h = m(0.4, 0.003), quality = Quality.FAIR)
        val v = ScanDraftBuilder.values(ObjectKind.FRAME, o, mapOf(ScanDim.WIDTH to 0.61))
        assertEquals("was GOOD before the audit", Quality.FAIR, v.quality)
        assertEquals(GalleryRepository.qualityAfterEdit(o.quality, v.width, v.height, v.depth), v.quality)
        // Untouched: exactly the AR badge.
        assertEquals(Quality.FAIR, ScanDraftBuilder.values(ObjectKind.FRAME, o).quality)
        // Everything typed: no badge is shown (allEstimated).
        val all = ScanDraftBuilder.values(ObjectKind.FRAME, o, mapOf(ScanDim.WIDTH to 0.61, ScanDim.HEIGHT to 0.41, ScanDim.DEPTH to 0.02))
        assertTrue(all.allEstimated)
        assertFalse(v.allEstimated)
    }

    /**
     * Item 13: the snapped corner is in the camera's continuous pixel frame, where the projected (auto) corners are:
     * on a photo rendered with pixel (i, j) covering [i, i + 1) × [j, j + 1), it lands on the projection of the real
     * corner, and the re-measured width is the true one.
     */
    @Test
    fun aSnappedCornerLandsOnTheProjectedCorner() {
        val camera = CaptureCamera(Pose(Vec3(0.0, 1.2, 1.5)), CameraIntrinsics(500.0, 500.0, 320.0, 240.0), 640, 480)
        val px = frame.map { FaceReprojection.project(it, camera)!! }
        val x0 = px[0][0]; val y0 = px[0][1]; val x1 = px[2][0]; val y1 = px[2][1]
        val w = 640; val h = 480; val sub = 8
        val luma = FloatArray(w * h) { idx ->
            val i = idx % w; val j = idx / w
            when {
                i + 1 <= x0 || i >= x1 || j + 1 <= y0 || j >= y1 -> 40f
                i >= x0 && i + 1 <= x1 && j >= y0 && j + 1 <= y1 -> 220f
                else -> {
                    var inside = 0
                    for (sy in 0 until sub) for (sx in 0 until sub) {
                        val x = i + (sx + 0.5) / sub; val y = j + (sy + 0.5) / sub
                        if (x >= x0 && x < x1 && y >= y0 && y < y1) inside++
                    }
                    (40 + 180.0 * inside / (sub * sub)).toFloat()
                }
            }
        }
        val snap = CornerSnap(w, h, luma)
        val prev = px[3][0].toFloat() to px[3][1].toFloat() // BL
        val next = px[1][0].toFloat() to px[1][1].toFloat() // TR
        // The finger left the top-left corner 2 px off.
        val s = snap.snapContinuous((x0 + 2).toFloat(), (y0 - 2).toFloat(), prev, next)!!
        assertTrue(s.subPixel)
        assertEquals(x0, s.u.toDouble(), 0.25)
        assertEquals(y0, s.v.toDouble(), 0.25)
        // The raw snapper answers in GrayImage's centre-at-integer frame: half a pixel up-left of the projection.
        val raw = snap.snap((x0 + 1.5).toFloat(), (y0 - 2.5).toFloat(), prev.first - 0.5f to prev.second - 0.5f, next.first - 0.5f to next.second - 0.5f)!!
        assertEquals(x0 - 0.5, raw.u.toDouble(), 0.25)
        assertEquals(y0 - 0.5, raw.v.toDouble(), 0.25)
        // Re-measured with that one corner snapped and the others projected, the width is the true 0.6 m.
        val corners = FloatArray(8) { k -> px[k / 2][k % 2].toFloat() }.also { it[0] = s.u; it[1] = s.v }
        val o = CornerAdjust.outline(flat(), corners, camera, DeviceTier.NO_DEPTH)!!
        assertEquals(0.6, o.width.value, 0.0005)
    }

    /** Item 14: the winding check behind the editor's refusal of a mirrored corner order. */
    @Test
    fun mirroredCornerOrderHasTheOtherWinding() {
        val auto = floatArrayOf(220f, 173f, 420f, 173f, 420f, 307f, 220f, 307f)
        assertTrue(sameWinding(auto.copyOf().also { it[0] += 3f }, auto))
        val mirrored = floatArrayOf(220f, 173f, 220f, 307f, 420f, 307f, 420f, 173f)
        assertFalse(sameWinding(mirrored, auto))
        assertTrue(signedArea2(auto) * signedArea2(mirrored) < 0)
        // A quarter turn (sensor ↔ display) is a rotation: the winding is kept.
        val turns = QuarterTurns(1, 640, 480)
        assertTrue(sameWinding(turns.cornersToDisplay(auto), auto))
        assertFalse(sameWinding(turns.cornersToDisplay(mirrored), auto))
        assertFalse("no area", sameWinding(FloatArray(8), auto))
        assertFalse("wrong size", sameWinding(FloatArray(6), auto))
    }
}
