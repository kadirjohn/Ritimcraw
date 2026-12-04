package com.ritim.ritimcraw.data.audio

import com.ritim.ritimcraw.data.timeline.FloatPcmBlockSource
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.5: bins, quantization, the pyramid, level choice, partial reads (docs/WAVEFORM.md). */
class WaveformPyramidTest {

    private val q = WaveformQuant.MAX_ERROR

    private fun mono(vararg v: Float) = FloatPcmBlockSource(48000, 1, v)

    private fun gen(src: FloatPcmBlockSource, block: Int = WaveformGenerator.BLOCK_FRAMES): Waveform =
        WaveformGenerator.generate(src, blockFrames = block)!!

    private fun noise(frames: Int, ch: Int, seed: Long = 7): FloatArray {
        val r = java.util.Random(seed)
        return FloatArray(frames * ch) { (r.nextGaussian() * 0.3).toFloat() }
    }

    // ---- quantization -------------------------------------------------

    @Test
    fun quantization_is_outward_and_bounded() {
        val r = java.util.Random(1)
        repeat(20_000) {
            val v = r.nextFloat() * 2f - 1f
            val lo = WaveformQuant.dequant(WaveformQuant.quantMin(v))
            val hi = WaveformQuant.dequant(WaveformQuant.quantMax(v))
            assertTrue("min $lo must not exceed $v", lo <= v)
            assertTrue("max $hi must not undershoot $v", hi >= v)
            assertTrue(v - lo < q + 1e-6f)
            assertTrue(hi - v < q + 1e-6f)
        }
    }

    @Test
    fun quantization_keeps_silence_exact_clamps_and_never_hides_a_tiny_peak() {
        assertEquals(0, WaveformQuant.quantMin(0f).toInt())
        assertEquals(0, WaveformQuant.quantMax(0f).toInt())
        assertEquals(127, WaveformQuant.quantMax(3f).toInt())
        assertEquals(-127, WaveformQuant.quantMin(-3f).toInt())
        assertEquals(0, WaveformQuant.quantMax(Float.NaN).toInt())
        assertEquals(1, WaveformQuant.quantMax(0.0001f).toInt()) // outward: a click stays visible
        assertEquals(-1, WaveformQuant.quantMin(-0.0001f).toInt())
    }

    // ---- binning ------------------------------------------------------

    @Test
    fun sine_bins_hold_its_amplitude() {
        val amp = 0.8f
        val n = 48_000
        // 1 kHz at 48 kHz: 48 samples per period, the peak falls on a sample.
        val pcm = FloatArray(n) { (amp * sin(2 * PI * 1000.0 * it / 48_000.0)).toFloat() }
        val wf = gen(FloatPcmBlockSource(48000, 1, pcm))
        assertEquals(n / 256 + 1, wf.binCount(0)) // 187.5 -> 188 (a trailing partial bin)
        for (i in 0 until wf.binCount(0) - 1) {
            val mx = WaveformQuant.dequant(wf.maxAt(0, i))
            val mn = WaveformQuant.dequant(wf.minAt(0, i))
            assertTrue("bin $i max $mx", mx >= amp - 1e-5f && mx - amp < q + 1e-5f)
            assertTrue("bin $i min $mn", mn <= -amp + 1e-5f && -amp - mn < q + 1e-5f)
        }
    }

    @Test
    fun square_wave_bins_follow_the_halves() {
        // 256 frames at +0.5, 256 at -0.25, repeated: each bin is one half.
        val pcm = FloatArray(256 * 8) { if ((it / 256) % 2 == 0) 0.5f else -0.25f }
        val wf = gen(FloatPcmBlockSource(48000, 1, pcm))
        assertEquals(8, wf.binCount(0))
        for (i in 0 until 8) {
            val want = if (i % 2 == 0) 0.5f else -0.25f
            val mn = WaveformQuant.dequant(wf.minAt(0, i))
            val mx = WaveformQuant.dequant(wf.maxAt(0, i))
            assertTrue(mn <= want && want - mn < q)
            assertTrue(mx >= want && mx - want < q)
        }
        // Level 1 merges each high/low pair.
        assertEquals(4, wf.binCount(1))
        for (i in 0 until 4) {
            assertTrue(WaveformQuant.dequant(wf.maxAt(1, i)) >= 0.5f)
            assertTrue(WaveformQuant.dequant(wf.minAt(1, i)) <= -0.25f)
        }
    }

    @Test
    fun an_impulse_lands_in_its_own_bin_only() {
        val pcm = FloatArray(4096)
        pcm[1000] = 0.9f
        val wf = gen(FloatPcmBlockSource(48000, 1, pcm))
        for (i in 0 until wf.binCount(0)) {
            val mx = wf.maxAt(0, i).toInt()
            if (i == 1000 / 256) assertEquals(WaveformQuant.quantMax(0.9f).toInt(), mx) else assertEquals(0, mx)
            assertEquals(0, wf.minAt(0, i).toInt())
        }
        // ... and survives to the top of the pyramid.
        val top = wf.levelCount - 1
        assertEquals(1, wf.binCount(top))
        assertEquals(WaveformQuant.quantMax(0.9f), wf.maxAt(top, 0))
    }

    @Test
    fun channels_combine_as_the_union_envelope() {
        // L = +0.6, R = -0.3 everywhere.
        val pcm = FloatArray(512 * 2) { if (it % 2 == 0) 0.6f else -0.3f }
        val wf = gen(FloatPcmBlockSource(48000, 2, pcm))
        assertEquals(2, wf.channels)
        assertEquals(2, wf.binCount(0))
        assertEquals(WaveformQuant.quantMin(-0.3f), wf.minAt(0, 0))
        assertEquals(WaveformQuant.quantMax(0.6f), wf.maxAt(0, 0))
    }

    @Test
    fun block_cuts_do_not_change_the_bins() {
        val ch = 2
        val pcm = noise(10_007, ch)
        val ref = gen(FloatPcmBlockSource(44100, ch, pcm), 8192)
        for (block in intArrayOf(1, 3, 255, 256, 257, 1000, 4096, 20_000)) {
            val wf = gen(FloatPcmBlockSource(44100, ch, pcm), block)
            assertEquals(ref.levelCount, wf.levelCount)
            for (l in 0 until ref.levelCount) {
                assertEquals(ref.binCount(l), wf.binCount(l))
                for (i in 0 until ref.binCount(l)) {
                    assertEquals("block $block level $l bin $i", ref.minAt(l, i), wf.minAt(l, i))
                    assertEquals(ref.maxAt(l, i), wf.maxAt(l, i))
                }
            }
            assertEquals(10_007L, wf.framesAnalyzed)
        }
    }

    @Test
    fun a_trailing_partial_bin_is_kept() {
        val wf = gen(mono(*FloatArray(1000) { 0.1f }))
        assertEquals(4, wf.binCount(0)) // 3 full + 1 of 232 frames
        assertEquals(WaveformQuant.quantMax(0.1f), wf.maxAt(0, 3))
    }

    @Test
    fun an_empty_source_is_an_empty_complete_waveform() {
        val wf = gen(mono())
        assertTrue(wf.complete)
        assertEquals(0, wf.binCount(0))
        val mn = FloatArray(4)
        val mx = FloatArray(4)
        wf.binsFor(0, 1000, 4, mn, mx)
        assertTrue(mn.all { it.isNaN() } && mx.all { it.isNaN() })
    }

    // ---- pyramid ------------------------------------------------------

    @Test
    fun pyramid_levels_are_pairwise_merges_with_carried_odd_tails() {
        for (n in intArrayOf(1, 2, 3, 5, 8, 13, 100, 1023, 1025)) {
            val b = WaveformBuilder(48000, 1)
            val r = java.util.Random(n.toLong())
            repeat(n) {
                val a = r.nextFloat() * 2 - 1
                val c = r.nextFloat() * 2 - 1
                b.appendBin(minOf(a, c), maxOf(a, c))
            }
            val wf = b.finish()
            var expected = n
            for (l in 1 until wf.levelCount) {
                expected = (expected + 1) / 2
                assertEquals("n=$n level $l count", expected, wf.binCount(l))
                for (i in 0 until wf.binCount(l)) {
                    val c0 = 2 * i
                    val c1 = minOf(2 * i + 1, wf.binCount(l - 1) - 1)
                    assertEquals(minOf(wf.minAt(l - 1, c0), wf.minAt(l - 1, c1)), wf.minAt(l, i))
                    assertEquals(maxOf(wf.maxAt(l - 1, c0), wf.maxAt(l - 1, c1)), wf.maxAt(l, i))
                }
            }
            assertEquals("n=$n top", 1, wf.binCount(wf.levelCount - 1))
        }
    }

    @Test
    fun merging_quantized_bins_equals_quantizing_float_merges() {
        val r = java.util.Random(3)
        val n = 777
        val mins = FloatArray(n)
        val maxs = FloatArray(n)
        val b = WaveformBuilder(48000, 1)
        for (i in 0 until n) {
            val a = r.nextFloat() * 2 - 1
            val c = r.nextFloat() * 2 - 1
            mins[i] = minOf(a, c)
            maxs[i] = maxOf(a, c)
            b.appendBin(mins[i], maxs[i])
        }
        val wf = b.finish()
        var lm = mins
        var lx = maxs
        for (l in 1 until wf.levelCount) {
            val m = (lm.size + 1) / 2
            lm = FloatArray(m) { i -> minOf(lm[2 * i], lm[minOf(2 * i + 1, lm.size - 1)]) }
            lx = FloatArray(m) { i -> maxOf(lx[2 * i], lx[minOf(2 * i + 1, lx.size - 1)]) }
            for (i in 0 until m) {
                assertEquals(WaveformQuant.quantMin(lm[i]), wf.minAt(l, i))
                assertEquals(WaveformQuant.quantMax(lx[i]), wf.maxAt(l, i))
            }
        }
    }

    @Test
    fun from_base_rebuilds_the_same_pyramid() {
        val wf = gen(FloatPcmBlockSource(48000, 2, noise(30_000, 2)))
        val again = Waveform.fromBase(48000, 2, 256, wf.framesAnalyzed, wf.baseBytes(), wf.binCount(0))
        assertEquals(wf.levelCount, again.levelCount)
        for (l in 0 until wf.levelCount) {
            assertEquals(wf.binCount(l), again.binCount(l))
            for (i in 0 until wf.binCount(l)) {
                assertEquals(wf.minAt(l, i), again.minAt(l, i))
                assertEquals(wf.maxAt(l, i), again.maxAt(l, i))
            }
        }
    }

    // ---- reading ------------------------------------------------------

    @Test
    fun level_choice_is_the_coarsest_bin_not_wider_than_a_pixel() {
        val wf = gen(FloatPcmBlockSource(48000, 1, FloatArray(256 * 64)))
        assertEquals(7, wf.levelCount) // 64 -> 32 -> 16 -> 8 -> 4 -> 2 -> 1
        assertEquals(0, wf.levelFor(1.0))
        assertEquals(0, wf.levelFor(511.9))
        assertEquals(1, wf.levelFor(512.0))
        assertEquals(1, wf.levelFor(1023.0))
        assertEquals(2, wf.levelFor(1024.0))
        assertEquals(6, wf.levelFor(1e12)) // clamped at the top
    }

    @Test
    fun bins_for_picks_the_level_and_never_loses_a_peak_at_any_zoom() {
        val n = 48_000 * 20
        val pcm = FloatArray(n) { 0.05f * sin(it * 0.01).toFloat() }
        pcm[123_457] = 0.95f
        pcm[700_001] = -0.9f
        val wf = gen(FloatPcmBlockSource(48000, 1, pcm))
        for (pixels in intArrayOf(37, 400, 2000, 10_000)) {
            val mn = FloatArray(pixels)
            val mx = FloatArray(pixels)
            val level = wf.binsFor(0, n.toLong(), pixels, mn, mx)
            assertEquals(wf.levelFor(n.toDouble() / pixels), level)
            val peakCol = (123_457L * pixels / n).toInt()
            val dipCol = (700_001L * pixels / n).toInt()
            assertTrue("peak at $pixels px", mx[peakCol] >= 0.95f)
            assertTrue("dip at $pixels px", mn[dipCol] <= -0.9f)
            // Conservative: every column contains the real samples it covers.
            for (p in 0 until pixels) {
                val a = n.toLong() * p / pixels
                val b = n.toLong() * (p + 1) / pixels
                var tmin = 1f
                var tmax = -1f
                for (s in a until b) {
                    tmin = minOf(tmin, pcm[s.toInt()])
                    tmax = maxOf(tmax, pcm[s.toInt()])
                }
                assertTrue(mn[p] <= tmin && mx[p] >= tmax)
            }
        }
    }

    @Test
    fun columns_outside_the_data_are_nan() {
        val wf = gen(mono(*FloatArray(1024) { 0.5f }))
        val mn = FloatArray(4)
        val mx = FloatArray(4)
        // [-1024, 2048): column 0 before the start, column 3 past the end.
        wf.binsFor(-1024, 2048, 4, mn, mx)
        assertTrue(mn[0].isNaN() && mx[0].isNaN())
        assertFalse(mx[1].isNaN())
        assertFalse(mx[2].isNaN())
        assertTrue(mn[3].isNaN() && mx[3].isNaN())
        assertEquals(-1, wf.binsFor(100, 100, 4, mn, mx))
    }

    @Test
    fun zoomed_in_past_the_base_neighbouring_pixels_share_a_bin() {
        val pcm = FloatArray(512)
        for (i in 256 until 512) pcm[i] = 0.5f
        val wf = gen(mono(*pcm))
        val mn = FloatArray(512)
        val mx = FloatArray(512)
        assertEquals(0, wf.binsFor(0, 512, 512, mn, mx))
        assertEquals(0f, mx[0])
        assertEquals(0f, mx[255])
        assertTrue(mx[256] >= 0.5f && mx[511] >= 0.5f)
    }

    // ---- partial generation -------------------------------------------

    @Test
    fun partial_snapshots_are_drawable_grow_and_stay_immutable() {
        val n = 256 * 100
        val pcm = FloatArray(n) { if (it < n / 2) 0.25f else 0.75f }
        val partials = ArrayList<Waveform>()
        val frozen = ArrayList<ByteArray>()
        val wf = WaveformGenerator.generate(
            FloatPcmBlockSource(48000, 1, pcm), blockFrames = 256 * 10, publishEveryBins = 20,
            onPartial = {
                partials.add(it)
                frozen.add(it.baseBytes())
            },
        )!!
        assertTrue(partials.size >= 3)
        var last = 0
        for ((k, p) in partials.withIndex()) {
            assertFalse(p.complete)
            assertTrue(p.binCount(0) > last)
            last = p.binCount(0)
            // Later appends never rewrote what a snapshot showed.
            assertArrayEquals(frozen[k], p.baseBytes())
            // The made part reads; the rest is NaN (not yet known), never zero-silence.
            val mn = FloatArray(100)
            val mx = FloatArray(100)
            p.binsFor(0, n.toLong(), 100, mn, mx)
            assertFalse(mx[0].isNaN())
            assertTrue(mx[99].isNaN())
        }
        assertTrue(wf.complete)
        assertEquals(100, wf.binCount(0))
    }

    @Test
    fun cancellation_returns_null_without_reading_further() {
        var reads = 0
        val src = object : com.ritim.ritimcraw.data.timeline.PcmBlockSource {
            override val sampleRateHz = 48000
            override val channels = 1
            override val frameCount = 1_000_000L
            override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
                reads++
                java.util.Arrays.fill(out, outOffset, outOffset + frames, 0f)
            }
        }
        val res = WaveformGenerator.generate(src, blockFrames = 1000, cancelled = { reads >= 5 })
        assertNull(res)
        assertEquals(5, reads)
        assertNotNull(WaveformGenerator.generate(src, blockFrames = 100_000))
    }
}
