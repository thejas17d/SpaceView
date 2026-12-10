package com.spaceview.app.place

import com.spaceview.data.gallery.Dimension
import com.spaceview.data.gallery.ObjectKind
import com.spaceview.engine.Fit
import com.spaceview.engine.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-01 Place accuracy round: the verdict as placed (audit M3), preset sides (M4), and the space's surface. */
class PlaceAccuracyVerdictTest {
    private fun gap(m: Double, pm95: Double) = SpaceReading(SpaceKind.GAP, m, pm95 / 1.96)
    private fun area(a: Double, b: Double, pm95: Double, onWall: Boolean? = null) =
        SpaceReading(SpaceKind.AREA, a, pm95 / 1.96, b, pm95 / 1.96, true, onWall)

    @Test fun aGapComparesTheItemAsItIsTurned() {
        // A 40 W × 60 H frame turned to landscape on a wall is 60 cm wide: it does not fit a 50 cm gap.
        val w = Dimension.measured(0.40, 0.005); val h = Dimension.measured(0.60, 0.005); val d = Dimension.preset(0.03)
        assertEquals(Fit.FITS, PlaceVerdict.evaluate(ObjectKind.FRAME, w, h, d, true, gap(0.50, 0.01), spinDeg = 0)!!.fit)
        val turned = PlaceVerdict.evaluate(ObjectKind.FRAME, w, h, d, true, gap(0.50, 0.01), spinDeg = 90)!!
        assertEquals(Fit.TOO_BIG, turned.fit)
        assertEquals(-0.10, turned.clearanceM, 1e-9)
        // A 40 W × 80 D box turned 90° on the floor is 80 cm across: too big for a 60 cm gap.
        val bw = Dimension.measured(0.40, 0.005); val bh = Dimension.measured(0.5, 0.005); val bd = Dimension.measured(0.80, 0.005)
        assertEquals(Fit.FITS, PlaceVerdict.evaluate(ObjectKind.BOX, bw, bh, bd, false, gap(0.60, 0.01))!!.fit)
        assertEquals(Fit.TOO_BIG, PlaceVerdict.evaluate(ObjectKind.BOX, bw, bh, bd, false, gap(0.60, 0.01), spinDeg = -90)!!.fit)
        // Half way (45°) the extent is (0.4 + 0.8)·√½ ≈ 0.85 m.
        val diag = PlaceVerdict.evaluate(ObjectKind.BOX, bw, bh, bd, false, gap(0.60, 0.01), spinDeg = 45)!!
        assertEquals(0.60 - 1.2 * Math.sqrt(0.5), diag.clearanceM, 1e-9)
    }

    @Test fun aWallRectangleComparesTheTurnedBoundingBox() {
        // A TV (never turned by the verdict) spun 90° on the wall: its bounding box is 0.7 wide × 1.2 tall.
        val w = Dimension.measured(1.20, 0.005); val h = Dimension.measured(0.70, 0.005); val d = Dimension.measured(0.08, 0.005)
        assertEquals(Fit.FITS, PlaceVerdict.evaluate(ObjectKind.TV, w, h, d, true, area(1.3, 0.8, 0.01))!!.fit)
        assertEquals(Fit.TOO_BIG, PlaceVerdict.evaluate(ObjectKind.TV, w, h, d, true, area(1.3, 0.8, 0.01), spinDeg = 90)!!.fit)
    }

    @Test fun aSpaceMeasuredOnAnotherSurfaceGivesNoVerdict() {
        val w = Dimension.measured(0.60, 0.005); val h = Dimension.measured(0.40, 0.005); val d = Dimension.measured(0.30, 0.005)
        // Measured on a wall, the item is on the floor (and the other way round): no verdict.
        assertNull(PlaceVerdict.evaluate(ObjectKind.BOX, w, h, d, false, area(1.0, 0.6, 0.01, onWall = true)))
        assertNull(PlaceVerdict.evaluate(ObjectKind.FRAME, w, h, d, true, area(1.0, 0.6, 0.01, onWall = false)))
        assertTrue(PlaceVerdict.mismatch(false, area(1.0, 0.6, 0.01, onWall = true)))
        // Same surface, or unknown (an older reading), or a gap: judged as before.
        assertEquals(Fit.FITS, PlaceVerdict.evaluate(ObjectKind.BOX, w, h, d, false, area(1.0, 0.6, 0.01, onWall = false))!!.fit)
        assertEquals(Fit.FITS, PlaceVerdict.evaluate(ObjectKind.BOX, w, h, d, false, area(1.0, 0.6, 0.01, onWall = null))!!.fit)
        assertFalse(PlaceVerdict.mismatch(true, gap(1.0, 0.01)))
        // Which surface a rectangle was measured on, from its corner edges.
        assertEquals(true, PlaceGeometry.rectangleOnWall(Vec3(1.0, 0.0, 0.0), Vec3(0.0, -0.6, 0.0)))
        assertEquals(false, PlaceGeometry.rectangleOnWall(Vec3(1.0, 0.0, 0.0), Vec3(0.0, 0.0, 0.6)))
        assertNull(PlaceGeometry.rectangleOnWall(Vec3(1.0, 0.0, 0.0), Vec3(2.0, 0.0, 0.0)))
    }

    @Test fun aPresetDepthNeverSaysFitsOrTooBig() {
        // A TV with the preset 8 cm depth against a 30 × 60 cm stand top: "fits" would rest on a depth never measured.
        val w = Dimension.measured(0.25, 0.005); val h = Dimension.measured(0.6, 0.005); val d = Dimension.preset(0.08)
        val r = PlaceVerdict.evaluate(ObjectKind.TV, w, h, d, false, area(0.60, 0.30, 0.01))!!
        assertEquals(Fit.TIGHT, r.fit)
        assertTrue(r.presetLimited)
        assertTrue(r.usedPresetSize)
        assertFalse("a preset is not a typed size", r.usedTypedSize)
        // Too big on the preset side: TIGHT too (the real depth might be smaller).
        val deep = PlaceVerdict.evaluate(ObjectKind.TV, w, h, d, false, area(0.60, 0.05, 0.002))!!
        assertEquals(Fit.TIGHT, deep.fit)
        assertTrue(deep.presetLimited)
        // Too big on a measured side stays TOO_BIG.
        val narrow = PlaceVerdict.evaluate(ObjectKind.TV, w, h, d, false, area(0.20, 0.10, 0.002))!!
        assertEquals(Fit.TOO_BIG, narrow.fit)
        assertFalse(narrow.presetLimited)
        // On a wall the preset depth is not compared: the verdict is free.
        val wall = PlaceVerdict.evaluate(ObjectKind.TV, w, h, d, true, area(0.40, 0.80, 0.01))!!
        assertEquals(Fit.FITS, wall.fit)
        assertFalse(wall.usedPresetSize)
    }
}
