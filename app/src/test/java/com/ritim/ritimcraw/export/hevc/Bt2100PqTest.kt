package com.ritim.ritimcraw.export.hevc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ST 2084 PQ reference-value tests (feat-hdr10-export, BOARD 02). The
 * pure Kotlin curve against the research's §4.2 table — the values the
 * research itself computed from the BT.2100-3 formula in double
 * precision — plus the 10-bit quantization rows the same table lists
 * and the round-trip identities. Tolerance 1e-6 as the HLG sibling's
 * tests require.
 *
 * JVM only; no device, no display. The curve's behavior on an HDR
 * screen is "doğrulanmadı" — what these tests prove is the MATH the
 * OpenDRT PQ arm and the MaxCLL/MaxFALL reduction share.
 */
class Bt2100PqTest {

    private val EPS = 1e-6

    // ---- the §4.2 reference table, row by row ----

    @Test
    fun the_research_table_rows_encode_exactly() {
        assertEquals(0.0, Bt2100Pq.inverseEotf(0.0), EPS)
        assertEquals(0.015076, Bt2100Pq.inverseEotf(0.005), EPS)
        assertEquals(0.062337, Bt2100Pq.inverseEotf(0.1), EPS)
        assertEquals(0.149946, Bt2100Pq.inverseEotf(1.0), EPS)
        assertEquals(0.299699, Bt2100Pq.inverseEotf(10.0), EPS)
        assertEquals(0.508078, Bt2100Pq.inverseEotf(100.0), EPS)
        assertEquals(0.580689, Bt2100Pq.inverseEotf(203.0), EPS)
        assertEquals(0.652579, Bt2100Pq.inverseEotf(400.0), EPS)
        assertEquals(0.751827, Bt2100Pq.inverseEotf(1000.0), EPS)
        assertEquals(0.902572, Bt2100Pq.inverseEotf(4000.0), EPS)
        assertEquals(1.0, Bt2100Pq.inverseEotf(10000.0), EPS)
    }

    @Test
    fun the_10_bit_quantization_rows_match_the_table() {
        // Limited Y: 64 + N*876; the table's own rows.
        assertEquals(64, Bt2100Pq.limitedRange10BitCode(0.0))
        assertEquals(77, Bt2100Pq.limitedCodeForNits(0.005))
        assertEquals(119, Bt2100Pq.limitedCodeForNits(0.1))
        assertEquals(195, Bt2100Pq.limitedCodeForNits(1.0))
        assertEquals(327, Bt2100Pq.limitedCodeForNits(10.0))
        assertEquals(509, Bt2100Pq.limitedCodeForNits(100.0))
        assertEquals(573, Bt2100Pq.limitedCodeForNits(203.0))
        assertEquals(636, Bt2100Pq.limitedCodeForNits(400.0))
        assertEquals(723, Bt2100Pq.limitedCodeForNits(1000.0))
        assertEquals(855, Bt2100Pq.limitedCodeForNits(4000.0))
        assertEquals(940, Bt2100Pq.limitedCodeForNits(10000.0))
        // Full RGB: round(1023*N).
        assertEquals(0, Bt2100Pq.fullRange10BitCode(0.0))
        assertEquals(15, Bt2100Pq.fullRange10BitCode(Bt2100Pq.inverseEotf(0.005)))
        assertEquals(594, Bt2100Pq.fullRange10BitCode(Bt2100Pq.inverseEotf(203.0)))
        assertEquals(769, Bt2100Pq.fullRange10BitCode(Bt2100Pq.inverseEotf(1000.0)))
        assertEquals(1023, Bt2100Pq.fullRange10BitCode(1.0))
    }

    @Test
    fun the_1000_nit_peak_is_not_full_scale_the_briefs_own_warning() {
        // The brief's §4.2 warning as a test: a 1000-nit mastering target
        // uses ~75 % of the code range. Encoding 1000 nits AS 1.0 would
        // mean 10000 nits — the double-transfer class of bug.
        val n1000 = Bt2100Pq.inverseEotf(1000.0)
        assertTrue(n1000 > 0.74 && n1000 < 0.77)
        assertEquals(0.751827, n1000, EPS)
        // And the 203-nit reference white sits at 0.5807 — NOT 1.0.
        assertTrue(Bt2100Pq.inverseEotf(203.0) < 0.6)
    }

    // ---- the algebraic identities ----

    @Test
    fun eotf_is_the_exact_inverse_of_inverse_eotf() {
        for (nits in listOf(0.0, 0.005, 0.1, 1.0, 10.0, 100.0, 203.0, 400.0, 1000.0, 4000.0, 10000.0)) {
            assertEquals(nits, Bt2100Pq.eotf(Bt2100Pq.inverseEotf(nits)), 1e-6)
        }
    }

    @Test
    fun out_of_domain_values_clamp_never_nan() {
        // Above the ceiling: the PQ signal saturates at 1.0.
        assertEquals(1.0, Bt2100Pq.inverseEotf(10001.0), 0.0)
        assertEquals(1.0, Bt2100Pq.inverseEotf(Double.MAX_VALUE), 0.0)
        // Negative light: the ST 2084 floor (c1^m2 ≈ 7.3e-7), never a
        // NaN — the curve's own black, the standard's minimum signal.
        assertEquals(Bt2100Pq.inverseEotf(0.0), Bt2100Pq.inverseEotf(-5.0), 0.0)
        assertTrue(Bt2100Pq.inverseEotf(-5.0) < 1e-6)
        // Decode side: code above 1 clamps, below 0 clamps.
        assertEquals(Bt2100Pq.eotf(1.0), Bt2100Pq.eotf(1.5), 0.0)
        assertTrue(Bt2100Pq.eotf(-0.1) < 1e-6)
    }
}
