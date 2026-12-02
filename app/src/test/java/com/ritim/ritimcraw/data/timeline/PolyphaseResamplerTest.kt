package com.ritim.ritimcraw.data.timeline

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 4.1 band-limited stateful resampler: identity at equal rates, block-size
 * independence (bit-exact), phase/length of 44.1->48 and 96->48, alias
 * rejection, silence outside the window, Long positions, bounded reads.
 */
class PolyphaseResamplerTest {

    /** A synthetic source of any (Long) length: value = f(frame, channel), counts what is read. */
    private class GeneratedSource(
        override val sampleRateHz: Int,
        override val channels: Int,
        override val frameCount: Long,
        private val f: (Long, Int) -> Float,
    ) : PcmBlockSource {
        var framesRead = 0L
        var maxRead = 0
        override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
            framesRead += frames
            maxRead = maxOf(maxRead, frames)
            for (i in 0 until frames) {
                val fr = sourceSampleStart + i
                for (c in 0 until channels) {
                    out[outOffset + i * channels + c] = if (fr < 0 || fr >= frameCount) 0f else f(fr, c)
                }
            }
        }
    }

    private fun tone(rate: Int, hz: Double, amp: Float = 0.5f, n: Int = rate): GeneratedSource =
        GeneratedSource(rate, 1, n.toLong()) { fr, _ -> (amp * sin(2.0 * PI * hz * fr / rate)).toFloat() }

    private fun renderAll(r: StreamResampler, total: Int, block: Int): FloatArray {
        val ch = r.channels
        val out = FloatArray(total * ch)
        var done = 0
        while (done < total) {
            val n = minOf(block, total - done)
            r.render(done.toLong(), n, out, done * ch)
            done += n
        }
        return out
    }

    @Test
    fun equal_rate_is_the_exact_identity_and_silent_outside_the_window() {
        val src = GeneratedSource(48000, 2, 1000) { fr, c -> (fr * 3 + c * 1000).toFloat() / 100000f }
        // Window [100, 900) of a source starting at 100: output o = source 100 + o.
        val r = StreamResampler(src, 48000, startSample = 100, windowStart = 100, windowEnd = 900)
        val out = FloatArray(1000 * 2)
        r.render(0, 1000, out, 0)
        for (o in 0 until 1000) for (c in 0 until 2) {
            val fr = 100 + o
            val exp = if (fr in 100 until 900) src.let { (fr * 3 + c * 1000).toFloat() / 100000f } else 0f
            assertEquals("o=$o c=$c", exp, out[o * 2 + c], 0f)
        }
        // A residual is ignored at equal rates (rounding already dropped it).
        val r2 = StreamResampler(src, 48000, startSample = 100, startResidual = 0.4, windowStart = 100, windowEnd = 900)
        val out2 = FloatArray(2000)
        r2.render(0, 1000, out2, 0)
        assertArrayEquals(out, out2, 0f)
    }

    @Test
    fun any_block_size_gives_the_same_floats_bit_for_bit() {
        val pairs = listOf(44100 to 48000, 96000 to 48000, 48000 to 44100, 22050 to 48000, 48000 to 96000)
        for ((from, to) in pairs) for (ch in listOf(1, 2, 3)) {
            val src = GeneratedSource(from, ch, from.toLong()) { fr, c ->
                (sin(0.01 * fr * (c + 1)) * 0.4 + sin(0.37 * fr) * 0.2).toFloat()
            }
            val total = 3000
            fun make() = StreamResampler(src, to, startSample = 25, startResidual = 0.3, windowStart = 40, windowEnd = from - 100L)
            val reference = renderAll(make(), total, total)
            for (block in listOf(1, 7, 64, 1024, 4096)) {
                assertArrayEquals("$from->$to ch=$ch block=$block", reference, renderAll(make(), total, block), 0f)
            }
        }
    }

    @Test
    fun a_seek_renders_the_same_samples_as_a_sequential_run() {
        val src = tone(44100, 1000.0)
        val r = StreamResampler(src, 48000, startSample = 0)
        val whole = renderAll(r, 5000, 256)
        val seeker = StreamResampler(src, 48000, startSample = 0)
        val slice = FloatArray(100)
        seeker.render(3777, 100, slice, 0)
        assertArrayEquals(whole.copyOfRange(3777, 3877), slice, 0f)
        // And going backwards on the same instance.
        seeker.render(10, 100, slice, 0)
        assertArrayEquals(whole.copyOfRange(10, 110), slice, 0f)
    }

    @Test
    fun dc_passes_at_unity_gain_in_the_interior() {
        for ((from, to) in listOf(44100 to 48000, 96000 to 48000, 48000 to 44100)) {
            val src = GeneratedSource(from, 1, from.toLong()) { _, _ -> 0.5f }
            val out = renderAll(StreamResampler(src, to, 0), to / 2, 333)
            for (i in 300 until to / 2 - 300) assertEquals("$from->$to i=$i", 0.5f, out[i], 3e-6f)
        }
    }

    @Test
    fun output_length_follows_the_rates_and_the_window_end_is_silent() {
        // 1 s of 44.1 kHz -> exactly 48000 outputs have a position inside the window.
        for ((from, to) in listOf(44100 to 48000, 96000 to 48000)) {
            val src = GeneratedSource(from, 1, from.toLong()) { _, _ -> 0.5f }
            val out = renderAll(StreamResampler(src, to, 0), to + 10, 500)
            assertTrue("last in-window output is audible", out[to - 1] != 0f)
            for (i in to until to + 10) assertEquals("$from->$to i=$i", 0f, out[i], 0f)
        }
    }

    private fun maxToneError(from: Int, to: Int, hz: Double, margin: Int = 400): Double {
        val src = tone(from, hz, 0.5f, from)
        val n = to
        val out = renderAll(StreamResampler(src, to, 0), n, 777)
        var worst = 0.0
        for (o in margin until n - margin) {
            val exp = 0.5 * sin(2.0 * PI * hz * o / to)
            worst = maxOf(worst, abs(out[o] - exp))
        }
        return worst
    }

    @Test
    fun a_tone_keeps_its_frequency_and_phase_44_1_to_48() {
        for (hz in listOf(220.0, 1000.0, 8000.0, 15000.0)) {
            assertTrue("hz=$hz", maxToneError(44100, 48000, hz) < 5e-4)
        }
    }

    @Test
    fun a_tone_keeps_its_frequency_and_phase_96_to_48_and_48_to_44_1() {
        for (hz in listOf(220.0, 1000.0, 10000.0, 15000.0)) {
            assertTrue("96->48 hz=$hz", maxToneError(96000, 48000, hz) < 5e-4)
        }
        for (hz in listOf(220.0, 1000.0, 10000.0)) {
            assertTrue("48->44.1 hz=$hz", maxToneError(48000, 44100, hz) < 5e-4)
        }
        assertTrue(maxToneError(48000, 96000, 5000.0) < 5e-4)
    }

    @Test
    fun the_passband_reaches_20_kHz_within_about_a_dB() {
        // 44.1 kHz source, 20 kHz tone (0.4535 of the rate): amplitude must survive.
        val src = tone(44100, 20000.0, 0.5f, 44100)
        val out = renderAll(StreamResampler(src, 48000, 0), 48000, 1000)
        var peak = 0f
        for (i in 2000 until 40000) peak = maxOf(peak, abs(out[i]))
        assertTrue("peak=$peak", peak > 0.5f * 0.89f && peak < 0.5f * 1.05f)
    }

    @Test
    fun downsampling_rejects_what_would_alias() {
        // 30 kHz at 96 kHz would fold to 18 kHz at 48 kHz without a filter
        // (the old reference: characterise_downsampling_has_no_anti_alias_filter).
        val src = tone(96000, 30000.0, 0.5f, 96000)
        val out = renderAll(StreamResampler(src, 48000, 0), 48000, 1024)
        var peak = 0f
        for (i in 1000 until 47000) peak = maxOf(peak, abs(out[i]))
        assertTrue("alias peak=$peak", peak < 1e-3f) // < -60 dB re 0.5 amplitude
        // The Nyquist-rate alternation of the old characterise test is removed entirely.
        val alt = GeneratedSource(96000, 1, 96000) { fr, _ -> if (fr % 2 == 0L) 1000f / 32768 else -1000f / 32768 }
        val o2 = renderAll(StreamResampler(alt, 48000, 0), 48000, 1024)
        for (i in 1000 until 47000) assertTrue(abs(o2[i]) < 1e-3f)
    }

    @Test
    fun an_impulse_lands_where_the_shared_position_formula_says() {
        // The impulse response peak sits at the output whose AudioPlan.sourcePosition is nearest the impulse.
        for (residual in listOf(0.0, 0.3, -0.4)) {
            val k = 500L
            val src = GeneratedSource(44100, 1, 2000) { fr, _ -> if (fr == k) 1f else 0f }
            val start = 100L
            val out = renderAll(StreamResampler(src, 48000, start, residual), 700, 128)
            var peakAt = 0
            for (o in out.indices) if (out[o] > out[peakAt]) peakAt = o
            var nearest = 0
            var best = Double.MAX_VALUE
            for (o in 0 until 700) {
                val p = AudioPlan.sourcePosition(start, residual, 44100, 48000, o.toLong()).toDouble()
                if (abs(p - k) < best) {
                    best = abs(p - k)
                    nearest = o
                }
            }
            assertEquals("residual=$residual", nearest, peakAt)
        }
        // Exact-phase 96 -> 48: the peak is 0.4875 (the kernel centre = 2*cutoff) at o = 50.
        val imp = GeneratedSource(96000, 1, 400) { fr, _ -> if (fr == 100L) 1f else 0f }
        val o = renderAll(StreamResampler(imp, 48000, 0), 150, 150)
        var at = 0
        for (i in o.indices) if (o[i] > o[at]) at = i
        assertEquals(50, at)
        assertEquals(0.4875f * 1f, o[50], 0.01f) // 2 * fc, fc = 0.4875 * 0.5
    }

    @Test
    fun long_source_positions_beyond_int_range_are_exact_and_reads_stay_bounded() {
        val start = 3_000_000_000_007L // > 2^31
        // 1 kHz exactly periodic every 44.1 samples -> phase from (frame mod 44100).
        val src = GeneratedSource(44100, 1, Long.MAX_VALUE / 4) { fr, _ ->
            (0.5 * sin(2.0 * PI * 1000.0 * (fr % 44100) / 44100.0)).toFloat()
        }
        val r = StreamResampler(src, 48000, startSample = start, startResidual = 0.25, windowStart = start - 100, windowEnd = start + 10_000_000)
        val n = 20000
        val out = renderAll(r, n, 1024)
        var worst = 0.0
        for (o in 200 until n) {
            val p = AudioPlan.sourcePosition(start, 0.25, 44100, 48000, o.toLong())
            val exp = 0.5 * sin(2.0 * PI * 1000.0 * (((p.index % 44100) + p.frac) / 44100.0))
            worst = maxOf(worst, abs(out[o] - exp))
        }
        assertTrue("worst=$worst", worst < 5e-4)
        // Never the whole clip: only the span actually rendered (+ the kernel's reach) was read.
        assertTrue("read ${src.framesRead}", src.framesRead < n * 44100L / 48000 + 2000)
        assertTrue("largest read ${src.maxRead}", src.maxRead < 4096)
    }

    @Test
    fun silent_outside_the_clip_window_even_when_the_source_has_audio() {
        val src = GeneratedSource(44100, 1, 10_000) { _, _ -> 0.5f }
        // Trim window [2000, 4000): audio before/after exists in the source but must not leak.
        val r = StreamResampler(src, 48000, startSample = 1000, windowStart = 2000, windowEnd = 4000)
        val out = renderAll(r, 4000, 500)
        for (o in 0 until 800) assertEquals(0f, out[o], 0f) // positions 1000..1735 < 2000
        assertEquals(0.5f, out[(2200 - 1000) * 48000 / 44100 + 50], 1e-3f)
        val endOut = (3000L * 48000 / 44100).toInt() // position 4000
        for (o in endOut + 1 until 4000) assertEquals(0f, out[o], 0f)
    }

    @Test
    fun kernel_properties_and_cache() {
        val k = PolyphaseKernel.forRates(44100, 48000)
        assertSame(k, PolyphaseKernel.forRates(44100, 48000))
        assertEquals(32, k.halfTaps)
        assertEquals(64, k.taps)
        assertEquals(64, PolyphaseKernel.forRates(96000, 48000).halfTaps)
        assertEquals((PolyphaseKernel.PHASES + 1) * 64, k.table.size)
        for (row in 0..PolyphaseKernel.PHASES step 37) {
            var sum = 0f
            for (i in 0 until k.taps) sum += k.table[row * k.taps + i]
            assertEquals("row $row", 1f, sum, 1e-5f)
        }
        // Row 0 is the identity phase: the largest weight sits on the tap at the position itself.
        var best = 0
        for (i in 0 until k.taps) if (k.table[i] > k.table[best]) best = i
        assertEquals(k.halfTaps - 1, best)
    }

    @Test
    fun unsupported_ratio_is_refused_up_front() {
        assertTrue(PolyphaseKernel.supports(192000, 8000))
        assertTrue(!PolyphaseKernel.supports(384000, 8000))
        val src = GeneratedSource(384000, 1, 1000) { _, _ -> 0f }
        assertThrows(IllegalArgumentException::class.java) { StreamResampler(src, 8000, 0) }
    }
}
