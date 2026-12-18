package com.spaceview.app.measure

import com.spaceview.ar.MeasureMode
import com.spaceview.ar.MeasureState
import com.spaceview.ar.MeasurementComposer
import com.spaceview.ar.Reading
import com.spaceview.ar.ViewProjection
import com.spaceview.data.history.MeasurementKind
import com.spaceview.engine.MeasureContext
import com.spaceview.engine.Measurement
import com.spaceview.engine.Quality
import com.spaceview.engine.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.tan

/** PLAN v4: the 2026-12-09 screen-recording fixes on the app side, and the AR photo's label placement. */
class V4MeasureFixesTest {
    private fun reading(m: Double, live: Boolean = true) = Reading(
        mode = MeasureMode.DISTANCE, primary = Measurement(m, 0.01), quality = Quality.FAIR, isLive = live,
        calibrated = false, rawPrimary = Measurement(m, 0.01),
    )

    @Test fun unitsDoNotFlipBackAndForthAroundTheRoomThreshold() {
        val latch = ContextLatch()
        // A live span wobbling around 1.5 m (the recording: cm <-> ft-in every few frames).
        val seq = listOf(1.40, 1.52, 1.47, 1.55, 1.44, 1.49, 1.51, 1.46)
        // Shown in cm first: the wobble (≤ 1.55 m) stays in cm, below 1.5 × 1.12 = 1.68 m.
        assertTrue(seq.map { latch.update(MeasurementKind.DISTANCE, it) }.all { it == MeasureContext.OBJECT })
        // Clearly a room span: ft-in; then the same wobble stays in ft-in (≥ 1.5 × 0.88 = 1.32 m).
        assertEquals(MeasureContext.ROOM, latch.update(MeasurementKind.DISTANCE, 1.75))
        assertTrue(seq.map { latch.update(MeasurementKind.DISTANCE, it) }.all { it == MeasureContext.ROOM })
        // Clearly below the band it does switch back.
        assertEquals(MeasureContext.OBJECT, latch.update(MeasurementKind.DISTANCE, 1.2))
        assertEquals(MeasureContext.OBJECT, latch.update(MeasurementKind.DISTANCE, 1.6))
        assertEquals(MeasureContext.ROOM, latch.update(MeasurementKind.DISTANCE, 1.7))
    }

    @Test fun withoutHistoryTheContextIsThePlainOne() {
        for (m in listOf(0.05, 0.3, 1.0, 1.49, 1.5, 3.0)) {
            assertEquals(MeasureFormatter.contextFor(MeasurementKind.DISTANCE, m), MeasureFormatter.contextFor(MeasurementKind.DISTANCE, m, null))
        }
        val latch = ContextLatch()
        latch.update(MeasurementKind.DISTANCE, 2.0)
        latch.reset()
        assertEquals(MeasureContext.OBJECT, latch.update(MeasurementKind.DISTANCE, 1.45))
        // A kind change starts from the plain context too.
        latch.update(MeasurementKind.DISTANCE, 2.0)
        assertEquals(MeasureContext.OBJECT, latch.update(MeasurementKind.HEIGHT, 0.95))
    }

    @Test fun noLiveValueWhileCantFindASurfaceIsShown() {
        val r = reading(1.2)
        assertNotNull(liveReadingShown(MeasureState(pointCount = 1, reading = r, hasSurface = true), showLength = true))
        // The recording: "Can't find a surface" with a moving value under it.
        assertNull(liveReadingShown(MeasureState(pointCount = 1, reading = r, hasSurface = false), showLength = true))
        assertNull(liveReadingShown(MeasureState(pointCount = 2, reading = r, hasSurface = true, isComplete = true), showLength = true))
        assertNull(liveReadingShown(MeasureState(pointCount = 1, reading = r, hasSurface = true), showLength = false))
    }

    @Test fun planeDotsOnlyCoachUntilTheFirstSurface() {
        assertTrue(showPlaneDots(frozen = false, surfaceSeen = false))
        assertFalse(showPlaneDots(frozen = false, surfaceSeen = true))
        assertFalse(showPlaneDots(frozen = true, surfaceSeen = false))
    }

    @Test fun moveCloserTipNamesTheRangeItFiresAt() {
        // The tip fires beyond FAR_RANGE_M; its copy must name that range (it said "under 1 m" while firing at 1.5 m).
        assertEquals(1.5, MeasurementComposer.FAR_RANGE_M, 0.0)
        val main = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        val re = Regex("""<string name="tip_move_closer">(.*?)</string>""")
        for (f in listOf("res/values/strings.xml", "res/values-hi/strings.xml")) {
            val text = re.find(File(main, f).readText())!!.groupValues[1]
            assertTrue("$f: $text", text.contains("1.5 m"))
        }
    }

    @Test fun v4StringsHaveHindiTwinsWithTheSamePlaceholders() {
        val main = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        fun strings(f: File) = Regex("""<string name="([a-z0-9_]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(f.readText()).associate { it.groupValues[1] to it.groupValues[2] }
        val en = strings(File(main, "res/values/strings_v4_measure.xml"))
        val hi = strings(File(main, "res/values-hi/strings_v4_measure.xml"))
        assertEquals(en.keys, hi.keys)
        val ph = Regex("""%\d\$[sd]""")
        for ((k, v) in en) assertEquals(k, ph.findAll(v).map { it.value }.toSet(), ph.findAll(hi.getValue(k)).map { it.value }.toSet())
    }

    private fun camera(w: Int = 1000, h: Int = 2000): ViewProjection {
        val view = FloatArray(16).also { it[0] = 1f; it[5] = 1f; it[10] = 1f; it[15] = 1f }
        val near = 0.05; val far = 30.0
        val f = 1.0 / tan(Math.toRadians(30.0))
        val proj = FloatArray(16).also {
            it[0] = (f * h / w).toFloat(); it[5] = f.toFloat()
            it[10] = ((far + near) / (near - far)).toFloat(); it[11] = -1f
            it[14] = (2 * far * near / (near - far)).toFloat()
        }
        return ViewProjection(view, proj, w, h)
    }

    @Test fun photoLabelSitsOnTheMiddleOfTheMeasuredLine() {
        val vp = camera()
        val a = Vec3(-0.2, 0.0, -1.0)
        val b = Vec3(0.2, 0.0, -1.0)
        val anchor = ArPhoto.labelAnchor(OverlaySnapshot(vp, listOf(a), b, MeasureMode.DISTANCE))!!
        val pa = vp.project(a)!!
        val pb = vp.project(b)!!
        assertEquals((pa.x + pb.x) / 2, anchor.x, 0.5f)
        assertEquals((pa.y + pb.y) / 2, anchor.y, 0.5f)
        // Nothing in front of the camera: no label anchor.
        assertNull(ArPhoto.labelAnchor(OverlaySnapshot(vp, listOf(Vec3(0.0, 0.0, 1.0)), null, MeasureMode.DISTANCE)))
    }
}

/** Gate round v8 / v11. */
class V4GateFixesTest {
    @Test fun savedPhotoAndHistoryUseTheUnitTheUserSaw() {
        // Live: 1.75 m shown as ROOM; the final reading lands at 1.45 m (plain context OBJECT).
        val latch = ContextLatch()
        val live = Reading(MeasureMode.DISTANCE, Measurement(1.75, 0.01), quality = Quality.FAIR, isLive = true, calibrated = false, rawPrimary = Measurement(1.75, 0.01))
        assertEquals(MeasureContext.ROOM, nextShownContext(latch, live, 1))
        val done = live.copy(primary = Measurement(1.45, 0.01), isLive = false)
        val shown = nextShownContext(latch, done, 2)
        assertEquals(MeasureContext.ROOM, shown)
        assertEquals(MeasureContext.OBJECT, MeasureFormatter.contextFor(done)) // what the save used before
        // No reading and no points: the latch starts over.
        assertNull(nextShownContext(latch, null, 0))
        assertEquals(MeasureContext.OBJECT, nextShownContext(latch, done, 2))
    }

    @Test fun overlayIsPlacedOnTheCapturedSurfaceByWindowOffsetAndScale() {
        // Overlay at window (0, 80) (below a status-bar inset), surface at (0, 0) 1080 × 2400, copied at half size.
        val m = ArPhoto.mapping(0f, 80f, 0f, 0f, 1080, 2400, 540, 1200)
        assertEquals(0.5f, m.sx, 0f)
        assertEquals(0.5f, m.sy, 0f)
        // Overlay pixel (100, 100) is window (100, 180) → bitmap (50, 90).
        assertEquals(50f, m.sx * 100 + m.tx, 1e-4f)
        assertEquals(90f, m.sy * 100 + m.ty, 1e-4f)
        // Same origin, same size: identity.
        val id = ArPhoto.mapping(10f, 20f, 10f, 20f, 1000, 2000, 1000, 2000)
        assertEquals(0f, id.tx, 0f); assertEquals(0f, id.ty, 0f); assertEquals(1f, id.sx, 0f)
    }
}
