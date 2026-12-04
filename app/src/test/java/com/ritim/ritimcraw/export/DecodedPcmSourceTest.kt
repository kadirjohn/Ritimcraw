package com.ritim.ritimcraw.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.2: the forward-decoder -> random-access PcmBlockSource logic (seek / preroll / skip-ahead / holes). */
class DecodedPcmSourceTest {

    /** Signal: frame n, channel c = ((n % 20000) + 1) * 1e-5 + c * 0.5 (distinct per index and channel). */
    private fun value(n: Long, c: Int): Float = ((n % 20_000) + 1) * 1e-5f + c * 0.5f

    private class FakeDecoder(
        private val channels: Int,
        private val totalFrames: Long,
        private val chunkFrames: Int = 1000,
        /** Frames of the stream the decoder can really produce (shorter than declared simulates a short container). */
        private val producible: Long = totalFrames,
        /** Chunk start indices (multiples of chunkFrames) that the decoder drops (a hole). */
        private val dropChunks: Set<Long> = emptySet(),
        private val valueOf: (Long, Int) -> Float,
    ) : ForwardPcmDecoder {
        var seeks = 0
        val seekTargets = ArrayList<Long>()
        var closed = false
        private var next = 0L

        override fun seekTo(sampleIndex: Long) {
            seeks++
            seekTargets.add(sampleIndex)
            // A sync-granular decoder lands at/before the target on a chunk boundary.
            next = (sampleIndex.coerceAtLeast(0) / chunkFrames) * chunkFrames
        }

        override fun nextChunk(): PcmChunk? {
            while (true) {
                if (next >= producible) return null
                val start = next
                val n = minOf(chunkFrames.toLong(), producible - start).toInt()
                next += n
                if (start in dropChunks) continue
                val data = FloatArray(n * channels)
                for (i in 0 until n) for (c in 0 until channels) data[i * channels + c] = valueOf(start + i, c)
                return PcmChunk(start, n, data)
            }
        }

        override fun close() {
            closed = true
        }
    }

    private fun source(
        decoder: FakeDecoder,
        frames: Long = 100_000,
        channels: Int = 2,
        window: Int = 8192,
    ) = DecodedPcmSource(decoder, sampleRateHz = 48_000, channels = channels, frameCount = frames, windowFrames = window)

    private fun read(src: DecodedPcmSource, start: Long, frames: Int, channels: Int = 2): FloatArray {
        val out = FloatArray(frames * channels) { Float.NaN }
        src.read(start, frames, out, 0)
        return out
    }

    private fun assertSignal(out: FloatArray, start: Long, channels: Int = 2, from: Int = 0, to: Int = out.size / channels) {
        for (i in from until to) for (c in 0 until channels) {
            assertEquals("frame ${start + i} ch $c", value(start + i, c), out[i * channels + c], 0f)
        }
    }

    private fun decoder(
        total: Long = 100_000, producible: Long = total, drop: Set<Long> = emptySet(), channels: Int = 2,
    ) = FakeDecoder(channels, total, producible = producible, dropChunks = drop, valueOf = ::value)

    @Test
    fun sequential_blocks_decode_forward_with_one_initial_seek() {
        val d = decoder()
        val s = source(d)
        var pos = 0L
        repeat(40) {
            val out = read(s, pos, 1024)
            assertSignal(out, pos)
            pos += 1024
        }
        assertEquals(1, d.seeks)
        assertEquals(1, s.seekCount)
    }

    @Test
    fun resampler_history_overlap_is_served_from_the_window_without_a_seek() {
        val d = decoder()
        val s = source(d)
        assertSignal(read(s, 5000, 1024), 5000)
        assertSignal(read(s, 5900, 1024), 5900) // 124 frames of backward overlap
        assertSignal(read(s, 4000, 512), 4000) // further back, still inside the retained window
        assertEquals(1, d.seeks)
    }

    @Test
    fun backwards_beyond_the_window_seeks_with_preroll() {
        val d = decoder()
        val s = source(d)
        assertSignal(read(s, 60_000, 1024), 60_000)
        val seeksBefore = d.seeks
        assertSignal(read(s, 10_000, 1024), 10_000)
        assertEquals(seeksBefore + 1, d.seeks)
        assertEquals(10_000L - DecodedPcmSource.PREROLL_FRAMES, d.seekTargets.last())
    }

    @Test
    fun seek_target_never_goes_below_zero() {
        val d = decoder()
        val s = source(d)
        assertSignal(read(s, 100, 256), 100)
        assertEquals(0L, d.seekTargets.first())
    }

    @Test
    fun small_forward_gap_decodes_through_instead_of_seeking() {
        val d = decoder()
        val s = source(d)
        assertSignal(read(s, 0, 1024), 0)
        assertSignal(read(s, 20_000, 1024), 20_000) // 19k frames ahead < 1 s: decode through
        assertEquals(1, d.seeks)
    }

    @Test
    fun big_forward_jump_seeks() {
        val d = decoder(total = 400_000)
        val s = source(d, frames = 400_000)
        assertSignal(read(s, 0, 1024), 0)
        assertSignal(read(s, 300_000, 1024), 300_000) // > 1 s (48000) ahead
        assertEquals(2, d.seeks)
        assertEquals(300_000L - DecodedPcmSource.PREROLL_FRAMES, d.seekTargets.last())
    }

    @Test
    fun frames_outside_the_source_are_silence() {
        val d = decoder(total = 3000)
        val s = source(d, frames = 3000)
        val out = read(s, -100, 300)
        for (i in 0 until 100) for (c in 0..1) assertEquals(0f, out[i * 2 + c], 0f)
        for (i in 100 until 300) for (c in 0..1) assertEquals(value((i - 100).toLong(), c), out[i * 2 + c], 0f)
        val tail = read(s, 2900, 300)
        for (i in 0 until 100) for (c in 0..1) assertEquals(value(2900L + i, c), tail[i * 2 + c], 0f)
        for (i in 100 until 300) for (c in 0..1) assertEquals(0f, tail[i * 2 + c], 0f)
        val far = read(s, Long.MAX_VALUE - 10, 64)
        assertTrue(far.all { it == 0f })
    }

    @Test
    fun a_container_shorter_than_declared_ends_in_silence_without_spinning() {
        val d = decoder(total = 10_000, producible = 6_000)
        val s = source(d, frames = 10_000)
        val a = read(s, 5_000, 2_000)
        assertSignal(a, 5_000, from = 0, to = 1_000)
        for (i in 1_000 until 2_000) for (c in 0..1) assertEquals(0f, a[i * 2 + c], 0f)
        val seeksAfter = d.seeks
        val b = read(s, 8_000, 1_000) // wholly past the real end: silence, no seek storm
        assertTrue(b.all { it == 0f })
        assertEquals(seeksAfter, d.seeks)
    }

    @Test
    fun a_hole_left_by_the_decoder_is_zero_filled_not_misaligned() {
        val d = decoder(drop = setOf(2000L))
        val s = source(d)
        val out = read(s, 1500, 2000) // spans the dropped chunk [2000, 3000)
        for (i in 0 until 2000) {
            val n = 1500L + i
            for (c in 0..1) {
                val want = if (n in 2000L until 3000L) 0f else value(n, c)
                assertEquals("frame $n", want, out[i * 2 + c], 0f)
            }
        }
    }

    @Test
    fun mono_sources_keep_their_channel_layout() {
        val d = FakeDecoder(1, 50_000, valueOf = ::value)
        val s = DecodedPcmSource(d, 44_100, 1, 50_000, windowFrames = 4096)
        val out = FloatArray(700)
        s.read(1234, 700, out, 0)
        for (i in 0 until 700) assertEquals(value(1234L + i, 0), out[i], 0f)
        assertEquals(44_100, s.sampleRateHz)
        assertEquals(1, s.channels)
    }

    @Test
    fun out_offset_is_honored() {
        val d = decoder()
        val s = source(d)
        val out = FloatArray(10 + 200 * 2) { -7f }
        s.read(300, 200, out, 10)
        for (i in 0 until 10) assertEquals(-7f, out[i], 0f)
        for (i in 0 until 200) assertEquals(value(300L + i, 0), out[10 + i * 2], 0f)
    }

    @Test
    fun request_larger_than_the_window_grows_it_and_stays_correct() {
        val d = decoder()
        val s = source(d, window = 2048)
        assertSignal(read(s, 7_000, 9_000), 7_000)
    }

    @Test
    fun close_closes_the_decoder_once_and_is_idempotent() {
        val d = decoder()
        val s = source(d)
        s.close()
        s.close()
        assertTrue(d.closed)
    }
}
