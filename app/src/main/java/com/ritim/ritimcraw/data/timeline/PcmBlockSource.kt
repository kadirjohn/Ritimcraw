package com.ritim.ritimcraw.data.timeline

/**
 * The streaming input contract of the audio mix core (WP 4.1, D15,
 * docs/AUDIO_MIXER_CORE.md): decoded PCM of ONE source at its OWN rate,
 * readable in blocks, so a long music track or a minutes-long video soundtrack
 * is never held whole in memory (inventory §7.4 G1).
 *
 * THE read CONTRACT (every implementation, pinned by PcmBlockSourceTest
 * tests):
 *  - fills exactly `frames * channels` floats of [out] starting at
 *    [outOffset], INTERLEAVED, normalized -1..1;
 *  - the requested window is `[sourceSampleStart, sourceSampleStart + frames)`
 *    in SOURCE samples and may lie anywhere in Long range: before 0, past
 *    [frameCount], partly or wholly outside;
 *  - every frame OUTSIDE `[0, frameCount)` is SILENCE (0f) — never wrapped,
 *    repeated, held or an exception;
 *  - random access: any start, any order (an implementation over a forward
 *    decoder maintains its own cache/seek; a mixer asks mostly sequentially
 *    with a small backwards overlap = the resampler's history);
 *  - NOT thread-safe unless an implementation says so; the mixer reads from
 *    its single render thread.
 *
 * Sample indices are Long end to end; no Int index ever multiplies by
 * [channels] without a range check first.
 */
interface PcmBlockSource {
    /** The source's OWN sample rate (never assumed 48 kHz, AUD-06). */
    val sampleRateHz: Int

    /** Channels per frame (1 mono, 2 stereo, 6 = 5.1, 8 = 7.1; others are reported unsupported by the mixer). */
    val channels: Int

    /** Frames (samples per channel) the source holds. */
    val frameCount: Long

    /** See the interface KDoc for the contract. */
    fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int)
}

/** Shared helpers for [PcmBlockSource] implementations. */
object PcmBlockReads {

    /**
     * Splits a request `[start, start + frames)` against `[0, available)`:
     * returns `[lead, copy]` — `lead` frames of leading silence, then `copy`
     * real frames starting at source frame `start + lead`, then silence for the
     * rest. Overflow-free for any Long [start].
     */
    fun split(start: Long, frames: Int, available: Long, outLead: IntArray) {
        var lead = 0
        var copy = 0
        if (frames > 0 && available > 0 && start < available) {
            if (start >= 0) {
                lead = 0
                copy = minOf(frames.toLong(), available - start).toInt()
            } else if (start > -frames.toLong()) {
                lead = (-start).toInt()
                copy = minOf((frames - lead).toLong(), available).toInt()
            }
        }
        outLead[0] = lead
        outLead[1] = copy
    }
}

/** Interleaved signed-16 PCM held in memory (clips, tests, small assets). */
class ShortPcmBlockSource(
    override val sampleRateHz: Int,
    override val channels: Int,
    private val pcm: ShortArray,
) : PcmBlockSource {
    init {
        require(sampleRateHz > 0) { "rate must be > 0 (AUD-06)" }
        require(channels > 0) { "channels must be > 0" }
    }

    override val frameCount: Long = (pcm.size / channels).toLong()

    private val scratch = IntArray(2)

    override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
        PcmBlockReads.split(sourceSampleStart, frames, frameCount, scratch)
        val lead = scratch[0]
        val copy = scratch[1]
        val ch = channels
        java.util.Arrays.fill(out, outOffset, outOffset + lead * ch, 0f)
        var dst = outOffset + lead * ch
        val end = dst + copy * ch
        if (copy > 0) {
            // Index of the first real sample: Long math, checked narrowing (only when there IS one).
            var src = Math.multiplyExact(sourceSampleStart + lead, ch.toLong()).toInt()
            while (dst < end) out[dst++] = pcm[src++] / 32768f
        }
        java.util.Arrays.fill(out, end, outOffset + frames * ch, 0f)
    }
}

/** Interleaved float PCM held in memory (already normalized). */
class FloatPcmBlockSource(
    override val sampleRateHz: Int,
    override val channels: Int,
    private val pcm: FloatArray,
) : PcmBlockSource {
    init {
        require(sampleRateHz > 0) { "rate must be > 0 (AUD-06)" }
        require(channels > 0) { "channels must be > 0" }
    }

    override val frameCount: Long = (pcm.size / channels).toLong()

    private val scratch = IntArray(2)

    override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
        PcmBlockReads.split(sourceSampleStart, frames, frameCount, scratch)
        val lead = scratch[0]
        val copy = scratch[1]
        val ch = channels
        java.util.Arrays.fill(out, outOffset, outOffset + lead * ch, 0f)
        if (copy > 0) {
            val src = Math.multiplyExact(sourceSampleStart + lead, ch.toLong()).toInt()
            System.arraycopy(pcm, src, out, outOffset + lead * ch, copy * ch)
        }
        java.util.Arrays.fill(out, outOffset + (lead + copy) * ch, outOffset + frames * ch, 0f)
    }
}

/**
 * Adapts a legacy random-access [AudioMixer.PcmSource] (`sample(frame, ch)`)
 * to the block contract, so the old whole-PCM sources feed the streaming
 * mixer unchanged.
 */
class PcmSourceBlocks(private val src: AudioMixer.PcmSource) : PcmBlockSource {
    override val sampleRateHz: Int get() = src.rateHz
    override val channels: Int get() = src.channels
    override val frameCount: Long get() = src.frameCount

    private val scratch = IntArray(2)

    override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
        PcmBlockReads.split(sourceSampleStart, frames, src.frameCount, scratch)
        val lead = scratch[0]
        val copy = scratch[1]
        val ch = src.channels
        java.util.Arrays.fill(out, outOffset, outOffset + lead * ch, 0f)
        var dst = outOffset + lead * ch
        var f = sourceSampleStart + lead
        for (i in 0 until copy) {
            for (c in 0 until ch) out[dst++] = src.sample(f, c) / 32768f
            f++
        }
        java.util.Arrays.fill(out, dst, outOffset + frames * ch, 0f)
    }
}
