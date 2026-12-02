package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.timeline.PcmTime
import com.ritim.ritimcraw.data.timeline.StreamingAudioMixer
import kotlin.math.log10

/** Where encoder-input PCM goes (the writer's `writeAudioBlock`; a recorder in tests). */
fun interface AudioBlockSink {
    /** One block of interleaved stereo 16-bit PCM at [ptsUs] (the first frame's presentation time). */
    fun write(ptsUs: Long, pcm: ShortArray)
}

/**
 * Pulls the project mix block by block and hands it to the AAC encoder's input
 * (WP 4.2, docs/AUDIO_EXPORT.md §4). Pure logic over [StreamingAudioMixer]:
 *
 *  - blocks are [blockFrames] (1024 = one AAC-LC frame) long, the last one short;
 *  - block `k`'s PTS is `PcmTime.ptsUs(k * blockFrames, rate)` — derived from the
 *    sample index relative to the window start, NEVER accumulated from block
 *    durations (D15); the first block is PTS 0;
 *  - the window's edge fades ([AudioExportWindow.gainAt]) are applied per sample from
 *    the absolute index, so block size changes nothing;
 *  - float -> 16-bit with round-half-away + hard clamp; every clamped sample is
 *    counted ([clippedSamples]) — with the default master limiter it should stay 0;
 *  - a mixer exception for a block turns THAT block into silence with one warning
 *    ([mixFailures]); the stream and its PTS grid continue (a half-written audio
 *    track would break A/V sync worse than a gap).
 *
 * [feedUntil] is the interleave hook: it renders only the blocks that START before a
 * given PTS and is resumable; [feedRemaining] finishes the window.
 */
class AudioExportFeeder(
    private val mixer: StreamingAudioMixer,
    val window: AudioExportWindow,
    private val sink: AudioBlockSink,
    private val blockFrames: Int = BLOCK_FRAMES,
    private val onWarning: (String) -> Unit = {},
) {
    init {
        require(blockFrames in 1..mixer.maxBlockFrames) { "blockFrames must be in 1..${mixer.maxBlockFrames}" }
    }

    private val rate = window.rateHz
    private val floats = FloatArray(blockFrames * 2)
    private val shorts = ShortArray(blockFrames * 2)
    private var next = window.startSample

    /** True once the whole window was written. */
    val done: Boolean get() = next >= window.endSample

    var framesWritten = 0L
        private set
    var blocksWritten = 0
        private set

    /** Samples that hit the 16-bit rails (should be 0 behind the limiter). */
    var clippedSamples = 0L
        private set
    var mixFailures = 0
        private set

    /** Smallest master-limiter gain seen (1 = never limited). */
    val limiterMinGain: Float get() = mixer.limiterMinGain

    /** The deepest limiter reduction in dB (0 = never limited). */
    val limiterMaxReductionDb: Float
        get() = if (limiterMinGain >= 1f) 0f else (-20.0 * log10(limiterMinGain.toDouble())).toFloat()

    /** Renders and writes every block whose first sample's PTS is strictly before [ptsUs]. */
    fun feedUntil(ptsUs: Long) {
        while (!done && PcmTime.ptsUs(next - window.startSample, rate) < ptsUs) writeBlock()
    }

    /** Renders and writes the rest of the window. */
    fun feedRemaining() {
        while (!done) writeBlock()
    }

    private fun writeBlock() {
        val frames = minOf(blockFrames.toLong(), window.endSample - next).toInt()
        val n = frames * 2
        try {
            mixer.renderBlock(next, frames, floats, 0)
        } catch (e: Throwable) {
            java.util.Arrays.fill(floats, 0, n, 0f)
            mixFailures++
            if (mixFailures == 1) {
                onWarning("audio mix failed at sample $next (${e.message ?: e.javaClass.simpleName}) — block rendered as silence")
            }
        }
        var clipped = 0
        val faded = window.fadeInFrames > 0 || window.fadeOutFrames > 0
        for (i in 0 until frames) {
            val g = if (faded) window.gainAt(next + i) else 1f
            for (c in 0..1) {
                val x = floats[i * 2 + c] * g * 32768f
                val r = Math.round(x)
                shorts[i * 2 + c] = when {
                    r > 32767 -> { clipped++; 32767 }
                    r < -32768 -> { clipped++; -32768 }
                    else -> r
                }.toShort()
            }
        }
        clippedSamples += clipped
        val pts = PcmTime.ptsUs(next - window.startSample, rate)
        sink.write(pts, if (frames == blockFrames) shorts else shorts.copyOf(n))
        next += frames
        framesWritten += frames
        blocksWritten++
    }

    companion object {
        /** One AAC-LC frame of PCM. */
        const val BLOCK_FRAMES = 1024
    }
}
