package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.timeline.PcmBlockReads
import com.ritim.ritimcraw.data.timeline.PcmBlockSource

/** One decoded run of interleaved float frames beginning at source sample [startSample]. */
class PcmChunk(
    /** Index (in SOURCE samples at the decoder's rate) of the first frame in [data]. */
    val startSample: Long,
    /** Frames in [data] that are valid (data may be larger). */
    val frames: Int,
    /** Interleaved, normalized -1..1, at least `frames * channels` floats. */
    val data: FloatArray,
)

/**
 * The thin seam over a FORWARD decoder (MediaExtractor + MediaCodec on the device,
 * a fake in the host tests): it only ever moves forward, or jumps with [seekTo].
 * Every chunk carries its OWN absolute start sample (derived from the codec's
 * presentation time through the exact inverse `PcmTime.sampleIndexAtOrAfterUs`),
 * so priming frames, post-seek pre-roll and dropped frames are the SOURCE's
 * business, not the decoder wrapper's.
 */
interface ForwardPcmDecoder : AutoCloseable {
    /**
     * Repositions so the next chunks begin at or BEFORE [sampleIndex] (sync-point
     * granularity: the decoder may land earlier and then decode forward; it must
     * flush its codec state).
     */
    fun seekTo(sampleIndex: Long)

    /** The next decoded run, or null at the end of the stream. */
    fun nextChunk(): PcmChunk?
}

/** A [PcmBlockSource] that owns native resources. */
interface ClosablePcmBlockSource : PcmBlockSource, AutoCloseable

/**
 * Random-access [PcmBlockSource] over a [ForwardPcmDecoder] (WP 4.2): the part of
 * the decode path that is logic, not Android.
 *
 *  - A small SLIDING WINDOW of decoded frames (`windowFrames`, grows to fit one
 *    request) serves the mixer's mostly-forward reads plus the resampler's small
 *    backward history without touching the decoder again.
 *  - A request behind the window, or more than [SKIP_AHEAD_SECONDS] ahead of it,
 *    REPOSITIONS: `seekTo(start - PREROLL_FRAMES)` (never below 0) — the pre-roll
 *    lets an overlap-add codec (AAC) rebuild its state before the wanted samples;
 *    the chunks' own indices say where the decoder really landed.
 *  - A nearer forward gap is DECODED THROUGH (cheaper than a seek, no pre-roll risk).
 *  - Holes (the decoder dropped a chunk) are ZERO-FILLED at their true index; overlap
 *    with already-held frames is discarded; a stream that ends before the declared
 *    [frameCount] simply reads as silence afterwards (no spinning, no exception).
 *  - Everything outside `[0, frameCount)` is silence (the [PcmBlockSource] contract).
 *
 * Decoder exceptions propagate to the caller (the pool turns them into silence + a
 * warning). Not thread-safe (single render thread).
 */
class DecodedPcmSource(
    private val decoder: ForwardPcmDecoder,
    override val sampleRateHz: Int,
    override val channels: Int,
    override val frameCount: Long,
    windowFrames: Int = DEFAULT_WINDOW_FRAMES,
) : ClosablePcmBlockSource {

    init {
        require(sampleRateHz > 0) { "rate must be > 0 (AUD-06)" }
        require(channels > 0) { "channels must be > 0" }
        require(windowFrames > 0) { "windowFrames must be > 0" }
    }

    private var cap = windowFrames
    private var win = FloatArray(cap * channels)
    private var winStart = 0L
    private var winEnd = 0L // exclusive; winStart == winEnd == 0 && !positioned = empty
    private var positioned = false
    private var eos = false
    private var closed = false
    private val split = IntArray(2)

    /** Seeks issued so far (tests / diagnostics). */
    var seekCount = 0
        private set

    override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
        val ch = channels
        java.util.Arrays.fill(out, outOffset, outOffset + frames * ch, 0f)
        if (closed || frames <= 0) return
        PcmBlockReads.split(sourceSampleStart, frames, frameCount, split)
        val lead = split[0]
        val copy = split[1]
        if (copy <= 0) return
        val rs = sourceSampleStart + lead // first real source frame wanted
        val re = rs + copy // exclusive
        ensureCapacity(copy)
        val skipLimit = sampleRateHz.toLong() * SKIP_AHEAD_SECONDS
        // The stream already ended at/before the wanted frames: silence, no decoder work.
        val streamEnd = if (empty) lastSeekTarget else winEnd
        val pastEnd = positioned && eos && rs >= streamEnd
        if (!pastEnd) {
            if (!positioned || rs < winStart || rs - winEnd > skipLimit) reposition(rs)
            fill(re)
        }
        // Copy what the window holds for [rs, re); the rest stays silence.
        val from = maxOf(rs, winStart)
        val to = minOf(re, winEnd)
        if (to > from) {
            val n = (to - from).toInt()
            System.arraycopy(
                win, ((from - winStart).toInt()) * ch,
                out, outOffset + (lead + (from - rs).toInt()) * ch,
                n * ch,
            )
        }
    }

    private fun reposition(rs: Long) {
        lastSeekTarget = (rs - PREROLL_FRAMES).coerceAtLeast(0L)
        decoder.seekTo(lastSeekTarget)
        seekCount++
        positioned = true
        eos = false
        winStart = 0
        winEnd = 0
        empty = true
    }

    /** True until the first chunk after a (re)position fixes the window origin. */
    private var empty = true
    private var lastSeekTarget = 0L

    /** Pulls chunks until the window covers [until) or the stream ends. */
    private fun fill(until: Long) {
        while (!eos && (empty || winEnd < until)) {
            val chunk = decoder.nextChunk()
            if (chunk == null) {
                eos = true
                break
            }
            if (chunk.frames <= 0) continue
            append(chunk)
        }
    }

    private fun append(chunk: PcmChunk) {
        val ch = channels
        if (empty) {
            winStart = chunk.startSample
            winEnd = chunk.startSample
            empty = false
        }
        var srcFrom = 0
        var count = chunk.frames
        if (chunk.startSample - winEnd >= cap) {
            // A hole wider than the whole window: restart the window at the chunk (the
            // frames before it read as silence; no giant zero run is materialized).
            winStart = chunk.startSample
            winEnd = chunk.startSample
        } else if (chunk.startSample > winEnd) {
            // A hole: silence at its true indices.
            appendZeros(chunk.startSample - winEnd)
        } else if (chunk.startSample < winEnd) {
            val overlap = (winEnd - chunk.startSample).coerceAtMost(count.toLong()).toInt()
            srcFrom = overlap
            count -= overlap
        }
        if (count <= 0) return
        makeRoom(count.toLong())
        System.arraycopy(
            chunk.data, srcFrom * ch,
            win, (winEnd - winStart).toInt() * ch,
            count * ch,
        )
        winEnd += count
    }

    private fun appendZeros(n: Long) {
        var left = n
        while (left > 0) {
            val step = minOf(left, cap.toLong()).toInt()
            makeRoom(step.toLong())
            java.util.Arrays.fill(
                win, (winEnd - winStart).toInt() * channels,
                ((winEnd - winStart).toInt() + step) * channels, 0f,
            )
            winEnd += step
            left -= step
        }
    }

    /** Drops the oldest frames until [add] more fit. */
    private fun makeRoom(add: Long) {
        val used = winEnd - winStart
        val over = used + add - cap
        if (over <= 0) return
        val drop = over.coerceAtMost(used).toInt()
        val keep = (used - drop).toInt()
        System.arraycopy(win, drop * channels, win, 0, keep * channels)
        winStart += drop
    }

    private fun ensureCapacity(requestFrames: Int) {
        // Room for the whole request plus a history margin.
        val need = requestFrames + HISTORY_FRAMES
        if (need > cap) {
            val bigger = FloatArray(need * channels)
            System.arraycopy(win, 0, bigger, 0, ((winEnd - winStart).toInt()) * channels)
            win = bigger
            cap = need
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        decoder.close()
    }

    companion object {
        /** Frames of decoder history re-decoded before a seek target (AAC overlap-add needs >= 1 frame; 4 x 1024 is generous). */
        const val PREROLL_FRAMES = 4096L

        /** A forward gap up to this long is decoded through instead of seeking. */
        const val SKIP_AHEAD_SECONDS = 1L

        const val DEFAULT_WINDOW_FRAMES = 65_536

        /** Backward overlap kept for resampler history when the window must grow. */
        private const val HISTORY_FRAMES = 8_192
    }
}
