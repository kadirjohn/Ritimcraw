package com.ritim.ritimcraw.data.timeline

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** D15 channel conventions: constant-power mono pan, unity-centre stereo balance, BS.775 5.1/7.1 fold. */
class AudioChannelMapTest {

    private val h = 0.70710678f

    @Test
    fun supported_layouts_are_exactly_1_2_6_8_channels() {
        assertEquals(ChannelLayout.MONO, ChannelLayout.ofChannelCount(1))
        assertEquals(ChannelLayout.STEREO, ChannelLayout.ofChannelCount(2))
        assertEquals(ChannelLayout.SURROUND_5_1, ChannelLayout.ofChannelCount(6))
        assertEquals(ChannelLayout.SURROUND_7_1, ChannelLayout.ofChannelCount(8))
        for (n in listOf(0, 3, 4, 5, 7, 9, 12, -1)) assertNull("n=$n", ChannelLayout.ofChannelCount(n))
    }

    @Test
    fun mono_pan_is_constant_power() {
        val c = AudioChannelMap.monoPan(0f)
        assertEquals(h, c.left, 1e-6f)
        assertEquals(h, c.right, 1e-6f)
        for (p in listOf(-1f, -0.6f, -0.2f, 0f, 0.3f, 0.9f, 1f)) {
            val g = AudioChannelMap.monoPan(p)
            assertEquals(1f, g.left * g.left + g.right * g.right, 1e-6f)
        }
        assertEquals(1f, AudioChannelMap.monoPan(-1f).left, 0f)
        assertEquals(0f, AudioChannelMap.monoPan(-1f).right, 1e-7f)
    }

    @Test
    fun stereo_balance_is_unity_at_centre_and_silences_only_the_far_side() {
        val c = AudioChannelMap.balance(0f)
        assertEquals(1f, c.left, 0f)
        assertEquals(1f, c.right, 0f)
        assertEquals(StereoSample(0f, 1f), AudioChannelMap.balance(1f))
        assertEquals(StereoSample(1f, 0f), AudioChannelMap.balance(-1f))
        val half = AudioChannelMap.balance(0.5f)
        assertEquals(h, half.left, 1e-6f) // cos(pi/4)
        assertEquals(1f, half.right, 0f)
        val mirror = AudioChannelMap.balance(-0.5f)
        assertEquals(StereoSample(half.right, half.left), mirror)
        assertThrows(IllegalArgumentException::class.java) { AudioChannelMap.balance(1.01f) }
    }

    private fun fold(layout: ChannelLayout, frame: FloatArray): FloatArray {
        val m = AudioChannelMap.stereoDownmix(layout)!!
        val ch = layout.channels
        return floatArrayOf(
            (0 until ch).sumOf { (m[it] * frame[it]).toDouble() }.toFloat(),
            (0 until ch).sumOf { (m[ch + it] * frame[it]).toDouble() }.toFloat(),
        )
    }

    private fun unit(ch: Int, index: Int) = FloatArray(ch).also { it[index] = 1f }

    @Test
    fun downmix_5_1_follows_bs775_and_drops_lfe() {
        val l = ChannelLayout.SURROUND_5_1
        assertArrayEquals(floatArrayOf(1f, 0f), fold(l, unit(6, 0)), 1e-6f) // FL
        assertArrayEquals(floatArrayOf(0f, 1f), fold(l, unit(6, 1)), 1e-6f) // FR
        assertArrayEquals(floatArrayOf(h, h), fold(l, unit(6, 2)), 1e-6f)   // FC to both
        assertArrayEquals(floatArrayOf(0f, 0f), fold(l, unit(6, 3)), 0f)    // LFE dropped
        assertArrayEquals(floatArrayOf(h, 0f), fold(l, unit(6, 4)), 1e-6f)  // BL -> L
        assertArrayEquals(floatArrayOf(0f, h), fold(l, unit(6, 5)), 1e-6f)  // BR -> R
    }

    @Test
    fun downmix_7_1_folds_sides_and_backs_at_half() {
        val l = ChannelLayout.SURROUND_7_1
        assertArrayEquals(floatArrayOf(1f, 0f), fold(l, unit(8, 0)), 1e-6f)
        assertArrayEquals(floatArrayOf(h, h), fold(l, unit(8, 2)), 1e-6f)
        assertArrayEquals(floatArrayOf(0f, 0f), fold(l, unit(8, 3)), 0f)
        assertArrayEquals(floatArrayOf(0.5f, 0f), fold(l, unit(8, 4)), 1e-6f) // BL
        assertArrayEquals(floatArrayOf(0f, 0.5f), fold(l, unit(8, 5)), 1e-6f) // BR
        assertArrayEquals(floatArrayOf(0.5f, 0f), fold(l, unit(8, 6)), 1e-6f) // SL
        assertArrayEquals(floatArrayOf(0f, 0.5f), fold(l, unit(8, 7)), 1e-6f) // SR
        // Surround POWER is the 5.1 value: SL and BL together carry (0.5^2 + 0.5^2) = h^2.
        assertEquals(h * h, 0.5f * 0.5f + 0.5f * 0.5f, 1e-6f)
    }

    @Test
    fun mono_and_stereo_need_no_downmix() {
        assertNull(AudioChannelMap.stereoDownmix(ChannelLayout.MONO))
        assertNull(AudioChannelMap.stereoDownmix(ChannelLayout.STEREO))
        assertNotNull(AudioChannelMap.stereoDownmix(ChannelLayout.SURROUND_5_1))
    }

    @Test
    fun downmix_source_folds_and_keeps_the_read_contract_for_any_chunking() {
        val frames = 7
        val pcm = FloatArray(frames * 6) { ((it * 37) % 101 - 50) / 100f }
        val inner = FloatPcmBlockSource(48000, 6, pcm)
        val big = StereoDownmixSource(inner, ChannelLayout.SURROUND_5_1, 64)
        val tiny = StereoDownmixSource(inner, ChannelLayout.SURROUND_5_1, 2)
        val a = FloatArray(2 * 12)
        val b = FloatArray(2 * 12)
        big.read(-2, 12, a, 0)
        tiny.read(-2, 12, b, 0)
        assertArrayEquals(a, b, 0f)
        for (i in 0 until 4) assertEquals(0f, a[i], 0f) // before 0: silence
        for (i in 18 until 24) assertEquals(0f, a[i], 0f) // after the end
        assertEquals(pcm[0] + h * pcm[2] + h * pcm[4], a[4], 1e-6f) // frame 0, Lo
        assertEquals(2, big.channels)
        assertEquals(7L, big.frameCount)
        assertThrows(IllegalArgumentException::class.java) {
            StereoDownmixSource(FloatPcmBlockSource(48000, 2, FloatArray(4)), ChannelLayout.SURROUND_5_1)
        }
    }
}
