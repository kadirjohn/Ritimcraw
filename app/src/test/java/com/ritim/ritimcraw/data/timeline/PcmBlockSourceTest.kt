package com.ritim.ritimcraw.data.timeline

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** The PcmBlockSource read contract: window outside [0, frameCount) is SILENCE, Long indices, no wrap. */
class PcmBlockSourceTest {

    private val shorts = ShortArray(20) { ((it + 1) * 1000).toShort() } // stereo, 10 frames
    private val sources: List<Pair<String, PcmBlockSource>> = listOf(
        "short" to ShortPcmBlockSource(48000, 2, shorts),
        "float" to FloatPcmBlockSource(48000, 2, FloatArray(20) { shorts[it] / 32768f }),
        "legacy" to PcmSourceBlocks(AudioMixer.InterleavedPcm(48000, 2, shorts)),
    )

    private fun read(s: PcmBlockSource, start: Long, frames: Int): FloatArray {
        val out = FloatArray(frames * 2 + 4) { 9f } // sentinels around the window
        s.read(start, frames, out, 2)
        assertEquals("sentinel before", 9f, out[0], 0f)
        assertEquals("sentinel before", 9f, out[1], 0f)
        assertEquals("sentinel after", 9f, out[out.size - 1], 0f)
        assertEquals("sentinel after", 9f, out[out.size - 2], 0f)
        return out.copyOfRange(2, 2 + frames * 2)
    }

    @Test
    fun in_range_is_interleaved_and_normalized() {
        for ((name, s) in sources) {
            val b = read(s, 2, 3)
            assertArrayEquals(name, floatArrayOf(5000f, 6000f, 7000f, 8000f, 9000f, 10000f).map { it / 32768f }.toFloatArray(), b, 0f)
        }
    }

    @Test
    fun outside_the_source_is_silence_never_wrapped() {
        for ((name, s) in sources) {
            // straddling the start
            val a = read(s, -2, 4)
            assertArrayEquals(name, floatArrayOf(0f, 0f, 0f, 0f, 1000f / 32768f, 2000f / 32768f, 3000f / 32768f, 4000f / 32768f), a, 0f)
            // straddling the end
            val z = read(s, 8, 4)
            assertArrayEquals(name, floatArrayOf(17000f / 32768f, 18000f / 32768f, 19000f / 32768f, 20000f / 32768f, 0f, 0f, 0f, 0f), z, 0f)
            // wholly outside, near and absurdly far (Long range)
            for (start in longArrayOf(-100, -4, 10, 11, 1L shl 40, Long.MAX_VALUE, Long.MIN_VALUE, Long.MIN_VALUE / 2)) {
                assertArrayEquals("$name $start", FloatArray(8), read(s, start, 4), 0f)
            }
            // a window covering the whole source and more
            val all = read(s, -3, 20)
            for (i in 0 until 6) assertEquals(0f, all[i], 0f)
            assertEquals(1000f / 32768f, all[6], 0f)
            assertEquals(20000f / 32768f, all[25], 0f)
            for (i in 26 until 40) assertEquals(0f, all[i], 0f)
        }
    }

    @Test
    fun zero_frames_touches_nothing() {
        for ((_, s) in sources) {
            val out = FloatArray(4) { 7f }
            s.read(0, 0, out, 0)
            assertArrayEquals(floatArrayOf(7f, 7f, 7f, 7f), out, 0f)
        }
    }

    @Test
    fun frame_count_and_rate_are_the_sources_own() {
        for ((_, s) in sources) {
            assertEquals(10L, s.frameCount)
            assertEquals(48000, s.sampleRateHz)
            assertEquals(2, s.channels)
        }
    }

    @Test
    fun mono_and_multichannel_layouts_index_by_channel() {
        val mono = ShortPcmBlockSource(44100, 1, shortArrayOf(100, 200, 300))
        val out = FloatArray(5)
        mono.read(-1, 5, out, 0)
        assertArrayEquals(floatArrayOf(0f, 100f / 32768f, 200f / 32768f, 300f / 32768f, 0f), out, 0f)
        val six = ShortPcmBlockSource(48000, 6, ShortArray(12) { it.toShort() })
        val o6 = FloatArray(12)
        six.read(1, 2, o6, 0)
        assertEquals(6f / 32768f, o6[0], 0f)
        assertEquals(11f / 32768f, o6[5], 0f)
        assertEquals(0f, o6[6], 0f)
    }
}
