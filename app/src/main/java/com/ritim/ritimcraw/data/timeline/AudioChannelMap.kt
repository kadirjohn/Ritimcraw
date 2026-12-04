package com.ritim.ritimcraw.data.timeline

import kotlin.math.PI
import kotlin.math.cos

/**
 * The channel-layout conventions of the audio mix core (WP 4.1, D15,
 * docs/AUDIO_MIXER_CORE.md). One place, shared by preview and export.
 *
 * LAYOUTS (channel ORDER is Android's / WAVE's, what MediaCodec's PCM output
 * uses): mono; stereo L R; 5.1 = FL FR FC LFE BL BR; 7.1 = FL FR FC LFE BL BR
 * SL SR. Any other channel count is [ChannelLayout.ofChannelCount] == null:
 * the mixer renders that source SILENT and reports it
 * (`MixDiagnostics.unsupportedLayouts`) — never a guessed fold.
 *
 * THE CONVENTIONS:
 *  - MONO -> stereo uses the CONSTANT-POWER pan law ([monoPan]): pan 0 puts
 *    1/sqrt(2) (-3.01 dB) on each side, so the perceived loudness of a mono
 *    clip does not jump when it is moved off-centre.
 *  - STEREO sources are NOT panned like mono: the pan control is a BALANCE
 *    ([balance]): centre is UNITY on both channels (a default clip is bit
 *    transparent — fixes inventory §7.4 G2's -3.01 dB), moving off-centre
 *    attenuates only the opposite side down to silence at the extreme.
 *  - 5.1 / 7.1 fold to stereo with the ITU-R BS.775 matrix ([stereoDownmix]),
 *    then the stereo BALANCE applies. Unnormalised on purpose (front L/R
 *    keep unity, like a stereo source); headroom for loud surround is the
 *    master limiter's job, not a pre-attenuation that would make surround
 *    films quieter than stereo ones. LFE is dropped (BS.775).
 */
enum class ChannelLayout(val channels: Int) {
    MONO(1),
    STEREO(2),
    SURROUND_5_1(6),
    SURROUND_7_1(8),
    ;

    companion object {
        /** The supported layout of [channels], or null (= unsupported, report it). */
        fun ofChannelCount(channels: Int): ChannelLayout? = entries.firstOrNull { it.channels == channels }
    }
}

object AudioChannelMap {

    private const val HALF_POWER = 0.70710678118654752440f // 1/sqrt(2), -3.01 dB

    /**
     * The BS.775 stereo downmix as a row-major 2 x [ChannelLayout.channels]
     * matrix (row 0 = Lo, row 1 = Ro), or null for MONO / STEREO (no fold:
     * MONO is handled by the pan law, STEREO passes through).
     *
     *   5.1:  Lo = FL + 0.7071 FC + 0.7071 BL      Ro = FR + 0.7071 FC + 0.7071 BR
     *   7.1:  Lo = FL + 0.7071 FC + 0.5 BL + 0.5 SL  Ro = FR + 0.7071 FC + 0.5 BR + 0.5 SR
     *
     * 7.1 is 5.1 with the surround pair `(SL + BL) / sqrt(2)`, so each of the
     * two surround channels carries 0.5 and the SURROUND POWER of two
     * uncorrelated sources equals the 5.1 case's single 0.7071 channel.
     */
    fun stereoDownmix(layout: ChannelLayout): FloatArray? = when (layout) {
        ChannelLayout.MONO, ChannelLayout.STEREO -> null
        ChannelLayout.SURROUND_5_1 -> floatArrayOf(
            // FL  FR  FC          LFE BL          BR
            1f, 0f, HALF_POWER, 0f, HALF_POWER, 0f,
            0f, 1f, HALF_POWER, 0f, 0f, HALF_POWER,
        )
        ChannelLayout.SURROUND_7_1 -> floatArrayOf(
            // FL  FR  FC          LFE BL    BR    SL    SR
            1f, 0f, HALF_POWER, 0f, 0.5f, 0f, 0.5f, 0f,
            0f, 1f, HALF_POWER, 0f, 0f, 0.5f, 0f, 0.5f,
        )
    }

    /** MONO source: the constant-power pan law (the existing [AudioPlan.panGains]). */
    fun monoPan(pan: Float): StereoSample = AudioPlan.panGains(pan)

    /**
     * STEREO / downmixed source: the BALANCE law. Centre = (1, 1), unity.
     * pan > 0 keeps the right channel at 1 and attenuates the left by
     * `cos(pan * pi / 2)` (equal-power-shaped taper, exactly 0 at pan = 1);
     * pan < 0 mirrors it.
     */
    fun balance(pan: Float): StereoSample {
        require(pan in -1.0f..1.0f) { "pan $pan outside -1..1" }
        return when {
            pan > 0f -> StereoSample(if (pan >= 1f) 0f else cos(pan * (PI / 2.0)).toFloat(), 1f)
            pan < 0f -> StereoSample(1f, if (pan <= -1f) 0f else cos(-pan * (PI / 2.0)).toFloat())
            else -> StereoSample(1f, 1f)
        }
    }
}

/**
 * A [PcmBlockSource] view that folds a multichannel source to stereo with
 * [AudioChannelMap.stereoDownmix]; the read contract (silence outside
 * `[0, frameCount)`, Long indices) is inherited from the wrapped source.
 * Reads go through one preallocated scratch block, so a steady-state read
 * allocates nothing.
 */
class StereoDownmixSource(
    private val inner: PcmBlockSource,
    layout: ChannelLayout,
    maxReadFrames: Int = 8192,
) : PcmBlockSource {
    private val matrix: FloatArray = requireNotNull(AudioChannelMap.stereoDownmix(layout)) {
        "$layout needs no downmix"
    }
    private val inCh = layout.channels
    private val chunk = maxReadFrames.coerceAtLeast(1)
    private val scratch = FloatArray(chunk * inCh)

    init {
        require(inner.channels == inCh) { "source has ${inner.channels} channels, layout $layout needs $inCh" }
    }

    override val sampleRateHz: Int get() = inner.sampleRateHz
    override val channels: Int get() = 2
    override val frameCount: Long get() = inner.frameCount

    override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
        var done = 0
        while (done < frames) {
            val n = minOf(chunk, frames - done)
            inner.read(sourceSampleStart + done, n, scratch, 0)
            var s = 0
            var d = outOffset + done * 2
            for (i in 0 until n) {
                var l = 0f
                var r = 0f
                for (c in 0 until inCh) {
                    val x = scratch[s + c]
                    l += matrix[c] * x
                    r += matrix[inCh + c] * x
                }
                out[d] = l
                out[d + 1] = r
                s += inCh
                d += 2
            }
            done += n
        }
    }
}
