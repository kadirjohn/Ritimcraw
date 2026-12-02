package com.ritim.ritimcraw.data.timeline

import java.math.BigInteger
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.1: the export PTS is derived from the sample index, overflow-free (docs/AUDIO_MIXER_CORE.md). */
class PcmTimeTest {

    private fun reference(k: Long, rate: Int): Long {
        val qr = BigInteger.valueOf(k).multiply(BigInteger.valueOf(1_000_000L))
            .divideAndRemainder(BigInteger.valueOf(rate.toLong()))
        // BigInteger.divide truncates toward zero; the contract is a FLOOR.
        return if (qr[1].signum() < 0) qr[0].subtract(BigInteger.ONE).toLong() else qr[0].toLong()
    }

    @Test
    fun known_values() {
        assertEquals(0L, PcmTime.ptsUs(0, 48000))
        assertEquals(1_000_000L, PcmTime.ptsUs(48000, 48000))
        assertEquals(1_000_000L, PcmTime.ptsUs(44100, 44100))
        // 1024 frames at 44.1 kHz = 23219.954... us -> floor.
        assertEquals(23_219L, PcmTime.ptsUs(1024, 44100))
        assertEquals(21_333L, PcmTime.ptsUs(1024, 48000)) // 21333.33
        assertEquals(10_416L, PcmTime.ptsUs(500, 48000)) // 10416.66
        assertEquals(-21L, PcmTime.ptsUs(-1, 48000)) // floor(-20.83): a floor, not a truncation
    }

    @Test
    fun matches_bigint_reference_for_random_and_huge_indices() {
        val rnd = Random(42)
        val rates = intArrayOf(8000, 22050, 32000, 44100, 48000, 88200, 96000, 192000)
        repeat(2000) {
            val k = rnd.nextLong() % 4_000_000_000_000_000L // up to ~4e15 samples
            val rate = rates[rnd.nextInt(rates.size)]
            assertEquals("k=$k rate=$rate", reference(k, rate), PcmTime.ptsUs(k, rate))
        }
        // k * 1e6 overflows Long here; the derivation must not.
        val big = 10_000_000_000_000L
        assertTrue(big * 1_000_000L / 48000 != reference(big, 48000)) // the naive form is wrong
        assertEquals(reference(big, 48000), PcmTime.ptsUs(big, 48000))
    }

    @Test
    fun no_drift_over_a_thousand_hours_and_never_accumulated() {
        // 1000 h at 44.1 kHz: exact. Accumulating a per-block ROUNDED duration drifts.
        assertEquals(3_600_000_000_000L, PcmTime.ptsUs(44100L * 3_600_000L, 44100))
        var acc = 0L
        for (b in 0 until 1000) acc += PcmTime.ptsUs(1024, 44100) // rounded per block
        assertTrue(acc < PcmTime.ptsUs(1024L * 1000, 44100)) // loses ~0.95 us per block
        assertEquals(23_219_954L, PcmTime.ptsUs(1024L * 1000, 44100))
    }

    @Test
    fun monotonic_and_each_step_is_one_sample_within_a_microsecond() {
        var prev = PcmTime.ptsUs(0, 44100)
        for (k in 1L..5000L) {
            val t = PcmTime.ptsUs(k, 44100)
            assertTrue(t >= prev)
            assertTrue(t - prev in 22L..23L) // 22.675 us per sample
            prev = t
        }
    }

    @Test
    fun inverse_is_the_first_sample_at_or_after_a_time() {
        val rnd = Random(7)
        for (rate in intArrayOf(44100, 48000, 96000)) {
            repeat(500) {
                val t = (rnd.nextLong() % 4_000_000_000_000_000L)
                val k = PcmTime.sampleIndexAtOrAfterUs(t, rate)
                assertTrue(PcmTime.ptsUs(k, rate) >= t)
                assertTrue(PcmTime.ptsUs(k - 1, rate) < t)
            }
        }
        assertEquals(48000L, PcmTime.sampleIndexAtOrAfterUs(1_000_000L, 48000))
    }

    @Test
    fun rejects_a_nonpositive_rate() {
        assertThrows(IllegalArgumentException::class.java) { PcmTime.ptsUs(1, 0) }
        assertThrows(IllegalArgumentException::class.java) { PcmTime.sampleIndexAtOrAfterUs(1, -1) }
    }
}
