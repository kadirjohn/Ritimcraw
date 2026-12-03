package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.timeline.LayerCompositorRef.DiLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * WP 1.2: the CPU twin of the native compositor locks the composite math (the GL
 * pass is device-pending; CompositorParity compares the two on a device).
 */
class LayerCompositorRefTest {

    private val bg = doubleArrayOf(0.1, 0.1, 0.1)

    /** A [w] x [h] Working16 frame of one DI-coded linear value. */
    private fun flat(w: Int, h: Int, linear: Double): ShortArray {
        val code = DiLog.workingCode(DiLog.encode(linear)).toShort()
        return ShortArray(w * h * 3) { code }
    }

    private fun identity(w: Int, h: Int) = CompositorPlacement(
        1.0, 0.0, 0.0, 0.0, 1.0, 0.0, PixelRect(0.0, 0.0, w.toDouble(), h.toDouble()), w, h,
    )

    private fun linOf(code: Short) = DiLog.decode(DiLog.codeToDi((code.toInt() and 0xFFFF).toDouble()))

    private fun codeOf(linear: Double) = DiLog.workingCode(DiLog.encode(linear)).toShort()

    /** WP 4.5: the frame-blend pair is exactly A at w = 0 and exactly B at w = 1. */
    @Test
    fun blend_pair_w0_is_a_and_w1_is_b() {
        val a = LayerCompositorRef.Source(flat(4, 4, 0.2), 4, 4, identity(4, 4))
        val b = LayerCompositorRef.Source(flat(4, 4, 0.7), 4, 4, identity(4, 4))
        for ((w, want) in listOf(0.0 to a.codes, 1.0 to b.codes)) {
            val cv = LayerCompositorRef.begin(4, 4, bg)
            LayerCompositorRef.drawBlendPair(cv, a, b, w, 1.0, CompositeMode.NORMAL)
            assertEquals(want.toList(), LayerCompositorRef.readWorking16(cv).toList())
        }
    }

    @Test
    fun normal_full_and_half_opacity_in_scene_linear() {
        val codes = flat(4, 4, 0.5)
        val layerLin = linOf(codes[0])
        val src = LayerCompositorRef.Source(codes, 4, 4, identity(4, 4))

        val full = LayerCompositorRef.begin(4, 4, bg)
        LayerCompositorRef.drawLayer(full, src, 1.0, CompositeMode.NORMAL)
        assertEquals(codes.toList(), LayerCompositorRef.readWorking16(full).toList())

        val half = LayerCompositorRef.begin(4, 4, bg)
        LayerCompositorRef.drawLayer(half, src, 0.5, CompositeMode.NORMAL)
        val out = LayerCompositorRef.readWorking16(half)
        assertEquals(codeOf(0.5 * layerLin + 0.5 * 0.1), out[0])
        assertEquals(1.0, half.rgba[3], 0.0)
    }

    @Test
    fun screen_blends_on_di_log_codes_not_linear() {
        val codes = flat(2, 2, 0.3)
        val src = LayerCompositorRef.Source(codes, 2, 2, identity(2, 2))
        val cv = LayerCompositorRef.begin(2, 2, bg)
        LayerCompositorRef.drawLayer(cv, src, 1.0, CompositeMode.SCREEN)
        val out = LayerCompositorRef.readWorking16(cv)

        val cb = DiLog.encode(0.1)
        val cs = DiLog.encode(linOf(codes[0]))
        assertEquals(codeOf(DiLog.decode(cb + cs - cb * cs)), out[0])
        // The linear-space screen would be a different picture.
        val linScreen = 0.1 + linOf(codes[0]) - 0.1 * linOf(codes[0])
        assertNotEquals(codeOf(linScreen), out[0])
    }

    @Test
    fun outside_the_clip_is_transparent_and_the_layer_below_shows() {
        // A 4x4 source on an 8x4 canvas at identity: columns 4..7 are outside its clip.
        val codes = flat(4, 4, 0.8)
        val src = LayerCompositorRef.Source(codes, 4, 4, identity(4, 4))
        val sampled = LayerCompositorRef.sample(src, 8, 4)
        assertEquals(1.0, sampled[(0 * 8 + 3) * 4 + 3], 0.0)
        assertEquals(0.0, sampled[(0 * 8 + 4) * 4 + 3], 0.0)

        val cv = LayerCompositorRef.begin(8, 4, bg)
        LayerCompositorRef.drawLayer(cv, src, 1.0, CompositeMode.MULTIPLY)
        val out = LayerCompositorRef.readWorking16(cv)
        assertEquals(codeOf(0.1), out[(2 * 8 + 6) * 3])
        assertNotEquals(codeOf(0.1), out[(2 * 8 + 1) * 3])
    }
}
