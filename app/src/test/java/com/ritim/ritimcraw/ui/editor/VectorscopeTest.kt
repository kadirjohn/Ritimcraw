package com.ritim.ritimcraw.ui.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 5.8: the vectorscope compute — every sampled pixel lands in its Cb/Cr cell (grey centre, 75 % red target). */
class VectorscopeTest {

    @Test
    fun grey_lands_at_the_centre_and_75_percent_red_on_its_target() {
        val w = 64
        val h = 32
        val grey = 0xFF808080.toInt()
        val red75 = 0xFFBF0000.toInt() // 191 = 0.75 code
        val argb = IntArray(w * h) { if (it % w < w / 2) grey else red75 }
        val bins = IntArray(Vectorscope.SIZE * Vectorscope.SIZE) { 7 } // stale content must be cleared
        val n = Vectorscope.accumulate(argb, w, h, bins)
        assertEquals(w * h, n) // small frame: every pixel sampled
        val centre = Vectorscope.binOf(0f, 0f)
        val red = Vectorscope.TARGETS_75.first { it.label == "R" }
        val redBin = Vectorscope.binOf(Vectorscope.cb(191 / 255f, 0f, 0f), Vectorscope.cr(191 / 255f, 0f, 0f))
        // The 75 % red target sits within one cell of where a 191-code red lands.
        val tx = ((red.cb + 0.5f) * Vectorscope.SIZE).toInt()
        val ty = ((0.5f - red.cr) * Vectorscope.SIZE).toInt()
        assertTrue(kotlin.math.abs(redBin % Vectorscope.SIZE - tx) <= 1 && kotlin.math.abs(redBin / Vectorscope.SIZE - ty) <= 1)
        assertEquals(w * h / 2, bins[centre])
        assertEquals(w * h / 2, bins[redBin])
        assertEquals(w * h, bins.sum())
    }
}
