package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.timeline.LayerCompositorRef.DiLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * WP 2.2: the transition catalog's CPU twin. Every type starts on A (p = 0) and ends on
 * B (p = 1) on a 32 x 18 frame (HEAVY: its radii / level pick / whip numbers), and
 * WIPE_RIGHT at p = 0.5 shows B on the left half.
 */
class TransitionRefTest {

    private val w = 32
    private val h = 18

    /** A Working16 frame whose linear values vary per pixel (so LUMA_WIPE sees a range). */
    private fun source(seed: Int): LayerCompositorRef.Source {
        val codes = ShortArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) for (ch in 0 until 3) {
            val lin = 0.01 + ((x * (3 + ch) + y * (5 + seed) + 7 * seed) % 40) / 40.0
            codes[(y * w + x) * 3 + ch] = DiLog.workingCode(DiLog.encode(lin)).toShort()
        }
        return LayerCompositorRef.Source(
            codes, w, h,
            CompositorPlacement(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, PixelRect(0.0, 0.0, w.toDouble(), h.toDouble()), w, h),
        )
    }

    private fun assertFrame(msg: String, want: DoubleArray, got: DoubleArray) {
        assertEquals(msg, want.size, got.size)
        for (i in want.indices) assertTrue("$msg [$i] ${want[i]} vs ${got[i]}", abs(want[i] - got[i]) < 1e-6)
    }

    @Test
    fun every_type_starts_on_a_and_ends_on_b() {
        val a = source(0)
        val b = source(1)
        val sa = LayerCompositorRef.sample(a, w, h)
        val sb = LayerCompositorRef.sample(b, w, h)
        val variants = listOf(
            TransitionParams(),
            TransitionParams(softness = 0f, intensity = 2f, mixSpace = MixSpace.LOG, lumaFromIncoming = false, invert = true),
        )
        for (type in TransitionType.entries) for (params in variants) {
            if (type.family == TransitionType.Family.HEAVY) continue
            assertFrame("$type p=0 $params", sa, TransitionRef.frame(type, 0.0, a, b, w, h, params))
            assertFrame("$type p=1 $params", sb, TransitionRef.frame(type, 1.0, a, b, w, h, params))
        }
        // HEAVY: the side shown at each end is unblurred and fully weighted.
        val p0 = TransitionParams()
        val r0 = TransitionRef.blurRadii(0.0, h, p0)
        val r1 = TransitionRef.blurRadii(1.0, h, p0)
        assertEquals(TransitionRef.BlurLevels(0, 0, 0.0), TransitionRef.blurLevels(r0[0]))
        assertEquals(TransitionRef.BlurLevels(0, 0, 0.0), TransitionRef.blurLevels(r1[1]))
        val mid = TransitionRef.blurLevels(Math.pow(2.0, 2.5))
        assertEquals(2, mid.k0)
        assertEquals(3, mid.k1)
        assertEquals(0.5, mid.w, 1e-12)
        assertEquals(0.0, TransitionRef.whip(0.0, p0)[0], 0.0)
        assertEquals(0.0, TransitionRef.whip(0.0, p0)[1], 0.0)
        assertEquals(1.0, TransitionRef.whip(1.0, p0)[0], 0.0)
        assertEquals(0.0, TransitionRef.whip(1.0, p0)[1], 1e-12)
        assertEquals(1.0, TransitionRef.BLUR_DOWN_TAPS.sumOf { it.third }, 0.0)
        // Every type has a native code, all distinct.
        assertEquals(TransitionType.entries.size, TransitionType.entries.map { TransitionRef.code(it) }.toSet().size)
    }

    @Test
    fun wipe_right_at_half_shows_b_on_the_left_half() {
        val a = source(0)
        val b = source(1)
        val sa = LayerCompositorRef.sample(a, w, h)
        val sb = LayerCompositorRef.sample(b, w, h)
        val f = TransitionRef.frame(TransitionType.WIPE_RIGHT, 0.5, a, b, w, h, TransitionParams(softness = 0f))
        for (y in 0 until h) for (x in 0 until w) for (c in 0 until 4) {
            val i = (y * w + x) * 4 + c
            val want = if (x < w / 2) sb[i] else sa[i]
            assertEquals("($x,$y,$c)", want, f[i], 1e-12)
        }
    }
}
