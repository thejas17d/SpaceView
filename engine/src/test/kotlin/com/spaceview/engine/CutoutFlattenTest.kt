package com.spaceview.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-01 Place audit minor: an opaque rebuild of a cutout is flattened onto the panel colour, never black. */
class CutoutFlattenTest {
    @Test fun removedPixelsTakeThePanelColourAndEdgesBlend() {
        val bg = 0xD8D5CC
        val img = ArgbImage(3, 1, intArrayOf(0x00000000, 0xFF102030.toInt(), 0x80FFFFFF.toInt()))
        val flat = CutoutPixels.flattenOnto(img, bg)
        assertTrue(flat.isOpaque)
        // Fully removed (alpha 0, colour lost): the panel colour, not black.
        assertEquals(0xFFD8D5CC.toInt(), flat.argb[0])
        // Opaque: unchanged.
        assertEquals(0xFF102030.toInt(), flat.argb[1])
        // Half alpha white over the panel: half way between them.
        val p = flat.argb[2]
        assertEquals((255 * 128 + 0xD8 * 127 + 127) / 255, (p shr 16) and 0xFF)
        assertEquals((255 * 128 + 0xCC * 127 + 127) / 255, p and 0xFF)
        assertEquals(3, flat.width)
    }
}
