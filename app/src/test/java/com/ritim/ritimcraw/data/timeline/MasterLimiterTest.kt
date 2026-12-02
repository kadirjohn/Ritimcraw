package com.ritim.ritimcraw.data.timeline

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.1 look-ahead limiter: bounds peaks, transparent below the ceiling, delay + flush contract. */
class MasterLimiterTest {

    private val rate = 48000

    private fun stereo(n: Int, f: (Int) -> Float) = FloatArray(n * 2) { f(it / 2) * (if (it % 2 == 0) 1f else -0.8f) }

    private fun runAll(lim: LookaheadLimiter, input: FloatArray, block: Int = Int.MAX_VALUE): FloatArray {
        val n = input.size / 2
        val out = FloatArray((n + lim.lookaheadFrames) * 2)
        var done = 0
        while (done < n) {
            val m = minOf(block, n - done)
            lim.process(input, done * 2, out, done * 2, m)
            done += m
        }
        val tail = lim.flush(out, n * 2, lim.lookaheadFrames)
        assertEquals(lim.lookaheadFrames, tail)
        return out
    }

    @Test
    fun lookahead_frames_follow_the_config() {
        assertEquals(240, LookaheadLimiter(48000).lookaheadFrames)
        assertEquals(221, LookaheadLimiter(44100).lookaheadFrames) // 220.5 rounds up
        assertEquals(0, LookaheadLimiter(48000, LimiterConfig(lookaheadMs = 0f)).lookaheadFrames)
        assertEquals(0.8912509f, LookaheadLimiter(48000).ceiling, 1e-6f) // -1 dBFS default
    }

    @Test
    fun output_is_the_input_delayed_by_the_lookahead() {
        val lim = LookaheadLimiter(rate)
        val l = lim.lookaheadFrames
        val input = stereo(1000) { if (it == 10) 0.3f else 0f }
        val out = runAll(lim, input)
        assertEquals(1000 + l, out.size / 2)
        for (i in out.indices) {
            val frame = i / 2
            val exp = if (frame == 10 + l) input[10 * 2 + i % 2] else 0f
            assertEquals("i=$i", exp, out[i], 0f)
        }
    }

    @Test
    fun a_signal_below_the_ceiling_passes_bit_identically_just_delayed() {
        val lim = LookaheadLimiter(rate)
        val l = lim.lookaheadFrames
        val input = stereo(5000) { (0.8f * sin(it * 0.05)).toFloat() }
        val out = runAll(lim, input)
        for (i in 0 until l * 2) assertEquals(0f, out[i], 0f) // priming silence
        for (i in input.indices) assertEquals("i=$i", input[i], out[l * 2 + i], 0f)
        assertEquals(1f, lim.minGain, 0f)
    }

    @Test
    fun peaks_are_held_at_the_ceiling_and_the_level_is_not_over_reduced() {
        val ceilingDb = -6.0f
        val lim = LookaheadLimiter(rate, LimiterConfig(ceilingDb = ceilingDb))
        val input = stereo(rate) { (2.0 * sin(2.0 * PI * 440.0 * it / rate)).toFloat() }
        val out = runAll(lim, input)
        var peak = 0f
        var late = 0f
        for (i in out.indices) {
            peak = maxOf(peak, abs(out[i]))
            if (i > out.size / 2) late = maxOf(late, abs(out[i]))
        }
        assertTrue("peak $peak above ceiling ${lim.ceiling}", peak <= lim.ceiling * 1.000001f)
        assertTrue("steady-state peak $late is way under the ceiling", late > lim.ceiling * 0.9f)
    }

    @Test
    fun an_isolated_spike_is_clamped_and_the_gain_comes_down_before_it_and_recovers_after() {
        val lim = LookaheadLimiter(rate)
        val l = lim.lookaheadFrames
        val spikeAt = 5000
        val n = 3 * rate
        val input = FloatArray(n * 2) { 0.5f }
        input[spikeAt * 2] = 4f
        val out = runAll(lim, input)
        for (i in out.indices) assertTrue(abs(out[i]) <= lim.ceiling * 1.000001f + 1e-6f * 4f)
        // The sample that was loud (delayed by l) is at the ceiling or below.
        assertTrue(abs(out[(spikeAt + l) * 2]) <= lim.ceiling * 1.000001f)
        // Reduction starts BEFORE the spike (look-ahead): the frame just ahead of it is already below 0.5.
        assertTrue(out[(spikeAt - 1 + l) * 2] < 0.5f)
        // Far later the level is fully restored, exactly.
        assertEquals(0.5f, out[(n - 10) * 2], 0f)
        assertTrue(lim.minGain < 0.3f)
    }

    @Test
    fun flush_drains_exactly_the_lookahead_tail_once() {
        val lim = LookaheadLimiter(rate)
        val l = lim.lookaheadFrames
        val input = stereo(700) { 0.25f }
        val out = FloatArray(700 * 2)
        lim.process(input, 0, out, 0, 700)
        val tail = FloatArray(l * 2 + 20)
        assertEquals(100, lim.flush(tail, 0, 100)) // a small buffer drains in pieces
        assertEquals(l - 100, lim.flush(tail, 200, 10_000))
        assertEquals(0, lim.flush(tail, 0, 10))
        // The last real input frame (index 699) appears at output frame 699 + l: inside the flushed tail.
        assertEquals(0.25f, tail[(699 + l - 700) * 2], 0f)
    }

    @Test
    fun block_size_and_in_place_use_change_nothing() {
        val input = stereo(20000) { (1.6f * sin(it * 0.021) + 0.3f * sin(it * 0.9)).toFloat() }
        val reference = runAll(LookaheadLimiter(rate), input)
        for (block in listOf(1, 7, 64, 1000, 4096)) {
            assertArrayEquals("block=$block", reference, runAll(LookaheadLimiter(rate), input, block), 0f)
        }
        val lim = LookaheadLimiter(rate)
        val buf = input.copyOf(input.size + lim.lookaheadFrames * 2)
        lim.process(buf, 0, buf, 0, 20000)
        lim.flush(buf, 20000 * 2, lim.lookaheadFrames)
        assertArrayEquals(reference, buf, 0f)
    }

    @Test
    fun reset_starts_a_fresh_stream() {
        val lim = LookaheadLimiter(rate)
        val input = stereo(3000) { (2f * sin(it * 0.03)).toFloat() }
        val first = runAll(lim, input)
        lim.reset()
        lim.resetMeter()
        assertArrayEquals(first, runAll(lim, input), 0f)
    }

    @Test
    fun zero_lookahead_is_a_plain_brickwall_without_delay() {
        val lim = LookaheadLimiter(rate, LimiterConfig(lookaheadMs = 0f))
        val input = stereo(2000) { (3f * sin(it * 0.05)).toFloat() }
        val out = FloatArray(input.size)
        lim.process(input, 0, out, 0, 2000)
        assertEquals(0, lim.flush(out, 0, 10))
        for (v in out) assertTrue(abs(v) <= lim.ceiling * 1.000001f)
    }
}
