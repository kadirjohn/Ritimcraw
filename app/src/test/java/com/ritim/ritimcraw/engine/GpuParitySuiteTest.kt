package com.ritim.ritimcraw.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 13.1: the suite thresholds (pure; the cases themselves run on a device). */
class GpuParitySuiteTest {

    private fun case(bits: Int, max: Int, mismatch: Long, samples: Long = 10_000, sum: Double? = mismatch.toDouble()) =
        ParityCaseResult("c", bits, GlesParityResult(true, max, mismatch, samples), sum, null)

    @Test
    fun working16_passes_two_lsb_and_fails_three() {
        assertEquals(ParityVerdict.Status.PASS, GpuParitySuite.verdict(case(16, 2, 9_000)).status)
        assertEquals(ParityVerdict.Status.FAIL, GpuParitySuite.verdict(case(16, 3, 1)).status)
    }

    @Test
    fun dcp_gates_one_8bit_step_and_the_mismatch_share() {
        assertEquals(ParityVerdict.Status.PASS, GpuParitySuite.verdict(case(8, 1, 100)).status)
        assertEquals(ParityVerdict.Status.FAIL, GpuParitySuite.verdict(case(8, 1, 101)).status)
        assertEquals(ParityVerdict.Status.FAIL, GpuParitySuite.verdict(case(8, 2, 1)).status)
    }

    @Test
    fun line_carries_max_mean_and_share_and_a_not_run_reason() {
        val line = GpuParitySuite.line(case(16, 1, 25, samples = 100, sum = 25.0))
        assertEquals("c: PASS · max 1 · mean 0.2500 LSB16 · mismatch 25/100 (25.0000%) (≤ 2 LSB16)", line)
        val notRun = ParityCaseResult("d", 8, GlesParityResult(false, 0, 0, 0), null, "no gles context")
        assertTrue(GpuParitySuite.line(notRun).endsWith("NOT_RUN (no gles context)"))
    }
}
