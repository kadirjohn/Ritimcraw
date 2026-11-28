package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.export.hevc.Bt2100Pq
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The MaxCLL/MaxFALL fold's tests (BOARD 02, step 7's JVM half) — the
 * CTA metric's own semantics, the §4.2-curve cases, and the honesty
 * rules (unknown until measured; a broken reduction names its frame).
 * Pure JVM; the GPU single-pass reduction itself is the device leg
 * ([~] — its readback feeds [MaxCllFall.Fold.foldFrame]).
 */
class MaxCllFallTest {

    // ---- the CTA metric on synthetic frames ----

    @Test
    fun maxcll_is_the_peak_maxrgb_across_every_frame() {
        val f = MaxCllFall.Fold()
        // Frame 1: pixels 100/200/50 nits -> peak 200, mean 116.67.
        f.foldPixels(0, doubleArrayOf(100.0, 200.0, 50.0))
        // Frame 2: 900/90/90 -> peak 900, mean 360.
        f.foldPixels(1, doubleArrayOf(900.0, 90.0, 90.0))
        val cll = f.contentLightLevel()!!
        assertEquals(900, cll.maxCll)
    }

    @Test
    fun maxfall_is_the_max_frame_mean_not_the_program_mean() {
        val f = MaxCllFall.Fold()
        f.foldPixels(0, doubleArrayOf(100.0, 200.0, 50.0))    // mean 116.67
        f.foldPixels(1, doubleArrayOf(900.0, 90.0, 90.0))     // mean 360
        f.foldPixels(2, doubleArrayOf(10.0, 10.0, 10.0))      // mean 10
        val cll = f.contentLightLevel()!!
        // MaxFALL = the HIGHEST frame mean (360), never the program's
        // overall mean (486.67/3 = 162) — the standard's "maximum
        // frame-average".
        assertEquals(360, cll.maxFall)
        assertTrue(cll.maxFall <= cll.maxCll)
    }

    @Test
    fun the_pq_decode_happens_before_the_average_the_briefs_ban() {
        // Two pixels at the §4.2 anchors: 203 nits and 1000 nits.
        val code203 = Bt2100Pq.inverseEotf(203.0)
        val code1000 = Bt2100Pq.inverseEotf(1000.0)
        val nits = MaxCllFall.maxRgbNitsFromPqCodes(doubleArrayOf(code203, code1000))
        assertEquals(203.0, nits[0], 1e-6)
        assertEquals(1000.0, nits[1], 1e-6)
        // The WRONG metric (mean of CODES then decode) reads a fraction:
        val wrongMean = (code203 + code1000) / 2.0
        val wrongNits = Bt2100Pq.eotf(wrongMean)
        val rightMean = (203.0 + 1000.0) / 2.0
        assertTrue(java.lang.Math.abs(wrongNits - rightMean) > 100.0) // ~120 nits off
    }

    @Test
    fun a_black_program_measures_zero_and_a_half_nit_rounds_up() {
        val f = MaxCllFall.Fold()
        f.foldPixels(0, doubleArrayOf(0.0, 0.0, 0.0))
        val cll = f.contentLightLevel()!!
        assertEquals(0, cll.maxCll)
        assertEquals(0, cll.maxFall)
        // 0.5 nits half-ups to 1 (the u16 code's whole-nit precision).
        val g = MaxCllFall.Fold()
        g.foldPixels(0, doubleArrayOf(0.5))
        assertEquals(1, g.contentLightLevel()!!.maxCll)
    }

    // ---- the honesty rules ----

    @Test
    fun an_unmeasured_fold_answers_null_never_a_guess() {
        assertNull(MaxCllFall.Fold().contentLightLevel())
    }

    @Test
    fun broken_reductions_name_their_frame() {
        val f = MaxCllFall.Fold()
        assertThrows(IllegalArgumentException::class.java) { f.foldPixels(0, DoubleArray(0)) }
        assertThrows(IllegalArgumentException::class.java) { f.foldPixels(1, doubleArrayOf(-1.0)) }
        assertThrows(IllegalArgumentException::class.java) { f.foldPixels(2, doubleArrayOf(Double.NaN)) }
        // The GPU leg's pre-reduced pair: a mean ABOVE the peak is a
        // broken reduction, refused with the frame's index.
        assertThrows(IllegalArgumentException::class.java) {
            f.foldFrame(3, MaxCllFall.FrameReduction(peakNits = 100.0, averageNits = 200.0, activePixels = 4))
        }
        assertThrows(IllegalArgumentException::class.java) {
            f.foldFrame(4, MaxCllFall.FrameReduction(peakNits = 100.0, averageNits = 50.0, activePixels = 0))
        }
        // Nothing folded: still null (the refusals never half-measure).
        assertNull(f.contentLightLevel())
    }

    @Test
    fun the_gpu_leg_s_prereduced_pair_folds_identically_to_the_pixel_form() {
        val a = MaxCllFall.Fold()
        a.foldPixels(0, doubleArrayOf(100.0, 200.0, 50.0))
        val b = MaxCllFall.Fold()
        b.foldFrame(0, MaxCllFall.FrameReduction(peakNits = 200.0, averageNits = 350.0 / 3.0, activePixels = 3))
        assertEquals(a.contentLightLevel(), b.contentLightLevel())
    }

    // ---- the §4.2 anchors as a whole-frame case ----

    @Test
    fun a_frame_of_the_reference_anchors_measures_their_true_light() {
        // One frame holding the §4.2 grey anchors (0.005..1000 nits):
        // the peak is 1000 (the mastering target's own ceiling — MaxCLL
        // MAY equal the peak when the content reaches it), the mean is
        // the arithmetic mean of the anchors.
        val anchors = listOf(0.005, 0.1, 1.0, 10.0, 100.0, 203.0, 400.0, 1000.0)
        val f = MaxCllFall.Fold()
        f.foldPixels(0, anchors.toDoubleArray())
        val cll = f.contentLightLevel()!!
        assertEquals(1000, cll.maxCll)
        // 1714.105/8 = 214.26 nits -> the u16 code 214 (whole nits).
        assertEquals(214, cll.maxFall)
    }
}
