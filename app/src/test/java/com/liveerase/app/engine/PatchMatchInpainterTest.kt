package com.liveerase.app.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PatchMatchInpainterTest {

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    @Test
    fun solvePyramidalPatchMatch_replicatesPeriodicEnvironmentTextureInsteadOfFlatBlur() {
        val w = 80
        val h = 80
        val pixels = IntArray(w * h)
        val mask = BooleanArray(w * h)

        // Create a rich striped/brick background texture (alternating dark-slate and warm-stone bands)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val stripe = ((x / 4) + (y / 4)) % 2 == 0
                pixels[y * w + x] = if (stripe) argb(60, 80, 110) else argb(180, 170, 150)
            }
        }

        // Stamp a bright red "watermark" block in the center [28..51, 28..51]
        for (y in 28..51) {
            for (x in 28..51) {
                val idx = y * w + x
                pixels[idx] = argb(255, 0, 0)
                mask[idx] = true
            }
        }

        val solved = PatchMatchInpainter.solvePyramidalPatchMatch(pixels, mask, w, h)

        // 1. All bright red watermark pixels must be completely gone
        // 2. Synthesized region must retain real texture variance (not collapsed to a flat blur average!)
        var minLum = 255
        var maxLum = 0
        for (y in 30..49) {
            for (x in 30..49) {
                val c = solved[y * w + x]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                assertTrue("Red watermark should be erased (got R=$r, G=$g)", !(r > 220 && g < 30))
                val lum = (r + g + b) / 3
                if (lum < minLum) minLum = lum
                if (lum > maxLum) maxLum = lum
            }
        }
        assertTrue(
            "PatchMatch must synthesize high-contrast surrounding texture (range=${maxLum - minLum})",
            (maxLum - minLum) >= 40
        )
    }

    @Test
    fun refineToWatermarkStrokes_preservesCleanBackgroundPixelsInsideLooseBox() {
        val w = 96
        val h = 64
        val pixels = IntArray(w * h)
        val boxMask = BooleanArray(w * h)

        // Smooth sky-like gradient background
        for (y in 0 until h) {
            for (x in 0 until w) {
                pixels[y * w + x] = argb(70 + y, 130 + y / 2, 200)
            }
        }

        // User draws a large loose box [16..79, 14..49]
        for (y in 14..49) {
            for (x in 16..79) {
                boxMask[y * w + x] = true
            }
        }

        // Actual thin white watermark text line only sits at y in 30..33, x in 28..66
        for (y in 30..33) {
            for (x in 28..66) {
                if (x % 3 != 0) {
                    pixels[y * w + x] = argb(250, 250, 250)
                }
            }
        }

        val refined = PatchMatchInpainter.refineToWatermarkStrokesOrFallback(pixels, boxMask, w, h)

        // The watermark text stroke at (31, 31) MUST remain masked
        assertTrue(refined[31 * w + 31])
        // Far corners inside the loose box (e.g. (20, 17)) had pure background and MUST be preserved unmasked!
        assertFalse(refined[17 * w + 20])
        assertTrue(abs(refined.count { it } - boxMask.count { it }) > 400)
    }
}
