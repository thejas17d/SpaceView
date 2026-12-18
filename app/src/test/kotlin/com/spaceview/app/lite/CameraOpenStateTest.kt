package com.spaceview.app.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Gate V3: the camera is closed in every lifecycle order; gate v10: the preview scale for 90° and 270° mounts. */
class CameraOpenStateTest {
    private class Dev(val name: String)

    private var opens = 0
    private val closed = mutableListOf<Dev>()
    private val state = CameraOpenState<Dev>(open = { opens++; true }, close = { closed += it })

    @Test fun stopBeforeTheOpenCompletesClosesTheLateDevice() {
        state.start(surfaceReady = true)
        assertEquals(1, opens)
        assertTrue(state.opening)
        state.stop() // the user backs out while a slow phone is still opening the camera
        val late = Dev("late")
        assertFalse(state.onOpened(late))
        assertEquals(listOf(late), closed)
        assertNull(state.device)
    }

    @Test fun normalOpenThenStopCloses() {
        state.start(surfaceReady = false)
        assertEquals(0, opens)
        state.surfaceReady()
        val d = Dev("d")
        assertTrue(state.onOpened(d))
        assertEquals(d, state.device)
        state.stop()
        assertEquals(listOf(d), closed)
        assertNull(state.device)
    }

    @Test fun noDoubleOpenAndRestartAfterStop() {
        state.start(true)
        state.surfaceReady()
        assertEquals("one open while one is pending", 1, opens)
        val d = Dev("d")
        state.onOpened(d)
        state.stop()
        state.start(true)
        assertEquals(2, opens)
        val second = Dev("second")
        assertTrue(state.onOpened(second))
        // A duplicate open result is closed, never kept beside the current device.
        val dup = Dev("dup")
        assertFalse(state.onOpened(dup))
        assertEquals(listOf(d, dup), closed)
    }

    @Test fun lostDevicesAreClosedAndForgotten() {
        state.start(true)
        val d = Dev("d")
        state.onOpened(d)
        state.onLost(d)
        assertNull(state.device)
        assertEquals(listOf(d), closed)
        // Surface destroyed while running: closed; the next surface opens again.
        state.surfaceReady()
        val e = Dev("e")
        state.onOpened(e)
        state.surfaceDestroyed()
        assertEquals(listOf(d, e), closed)
        state.surfaceReady()
        assertEquals(3, opens)
    }

    @Test fun anOpenThatCannotStartCanBeRetried() {
        val failing = CameraOpenState<Dev>(open = { opens++; false }, close = { closed += it })
        failing.start(true)
        assertFalse(failing.opening)
        failing.surfaceReady()
        assertEquals(2, opens)
    }

    @Test fun previewScaleCoversThePortraitViewForBothMounts() {
        // 1920 × 1080 buffer, upright 1080 × 1920 for a 90° or 270° mount, in a 1080 × 1440 view: crop the height.
        for (mount in listOf(90, 270)) {
            val (sx, sy) = previewMatrixScale(1920, 1080, mount, 1080f, 1440f)
            assertEquals(1f, sx, 1e-6f)
            assertEquals(1920f / 1440f, sy, 1e-6f)
        }
        // A 0° mount (some tablets): no swap.
        val (sx, sy) = previewMatrixScale(1440, 1080, 0, 1440f, 1080f)
        assertEquals(1f, sx, 1e-6f)
        assertEquals(1f, sy, 1e-6f)
    }
}
