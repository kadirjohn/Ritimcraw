package com.ritim.ritimcraw.data.audio

import com.ritim.ritimcraw.data.timeline.PcmBlockSource
import kotlin.math.ceil
import kotlin.math.floor

/*
 * WP 4.5 — the timeline waveform's DATA (docs/WAVEFORM.md). Pure Kotlin, no
 * Android: every rule here is host-tested (WaveformPyramidTest).
 *
 *  - BASE LEVEL: one min/max bin per [Waveform.BASE_SAMPLES_PER_BIN] (256)
 *    source frames (~5.3 ms at 48 kHz), produced STREAMING from a
 *    [PcmBlockSource] — the PCM is never held whole, only one block.
 *  - CHANNELS: one COMBINED envelope — a bin's min is the smallest sample of
 *    ANY channel, its max the largest (the union of the channels' envelopes;
 *    for a symmetric signal that is max(|L|, |R|)). A timeline lane is ~30 dp
 *    tall: per-channel rows would not be readable there, the union never hides
 *    a peak that exists in one channel only.
 *  - QUANTIZATION: 8-bit signed LINEAR (-127..127 = -1..1), rounded OUTWARD
 *    (min floors, max ceils): the envelope never shrinks, a non-zero peak never
 *    rounds to silence, the error is in [0, 1/127) and only ever outward.
 *  - PYRAMID: level n+1 = level n's PAIRS merged (min of mins, max of maxes);
 *    an odd trailing bin is carried up alone at the end. Because the outward
 *    quantization is monotone, merging the quantized bins is EXACTLY the same
 *    as quantizing a pyramid merged in float (pinned by test) — so only the
 *    base level needs storing; the rest is rebuilt in O(n) on load.
 */

/** The 8-bit outward quantizer (see the file comment). */
object WaveformQuant {

    /** Steps per unit amplitude: -127..127 covers -1..1. */
    const val SCALE = 127f

    /** The largest outward error of one quantized value (exclusive). */
    const val MAX_ERROR = 1f / SCALE

    /** A bin minimum, rounded DOWN (outward). NaN reads as 0; beyond ±1 clamps. */
    fun quantMin(v: Float): Byte = floor(clamp(v) * SCALE).toInt().coerceIn(-127, 127).toByte()

    /** A bin maximum, rounded UP (outward). */
    fun quantMax(v: Float): Byte = ceil(clamp(v) * SCALE).toInt().coerceIn(-127, 127).toByte()

    fun dequant(q: Byte): Float = q / SCALE

    private fun clamp(v: Float): Float = if (v.isNaN()) 0f else v.coerceIn(-1f, 1f)
}

/**
 * An immutable view of a waveform pyramid: complete (cache / finished
 * generation) or PARTIAL (a snapshot of a running generation — the part made
 * so far is drawable; coarse levels may lag the base by less than one of
 * their own bins). Safe to read from any thread once published: the arrays
 * are only ever APPENDED to beyond [binCount] by the builder, never rewritten.
 */
class Waveform internal constructor(
    /** The source's own sample rate (bins are in SOURCE samples). */
    val sampleRateHz: Int,
    /** The source's channel count (the envelope is their union). */
    val channels: Int,
    /** Frames per base-level bin. */
    val samplesPerBin: Int,
    /** Source frames the base level covers so far. */
    val framesAnalyzed: Long,
    /** True when generation finished (the whole source is covered). */
    val complete: Boolean,
    /** Per level: interleaved (min, max) quantized bytes; only the first 2 × count are valid. */
    private val levels: Array<ByteArray>,
    private val counts: IntArray,
) {
    init {
        require(sampleRateHz > 0) { "rate must be > 0" }
        require(channels > 0) { "channels must be > 0" }
        require(samplesPerBin > 0) { "samplesPerBin must be > 0" }
        require(levels.size == counts.size && levels.isNotEmpty()) { "levels/counts mismatch" }
    }

    val levelCount: Int get() = counts.size

    fun binCount(level: Int): Int = counts[level]

    /** Source frames one bin of [level] spans. */
    fun binSamples(level: Int): Long = samplesPerBin.toLong() shl level

    fun minAt(level: Int, i: Int): Byte = levels[level][2 * i]

    fun maxAt(level: Int, i: Int): Byte = levels[level][2 * i + 1]

    /** Bytes the valid bins occupy (the memory LRU's weight). */
    val byteSize: Long
        get() {
            var n = 0L
            for (c in counts) n += 2L * c
            return n
        }

    /**
     * The level a draw at [samplesPerPixel] reads: the COARSEST level whose bin
     * is not wider than one pixel (so every pixel still covers at least one
     * whole bin — no gaps — and aggregates only a handful). Zoomed in past the
     * base resolution, level 0 (neighbouring pixels share a bin).
     */
    fun levelFor(samplesPerPixel: Double): Int {
        var level = 0
        while (level + 1 < levelCount && binSamples(level + 1) <= samplesPerPixel) level++
        return level
    }

    /**
     * Fills [outMin]/[outMax] (dequantized, -1..1) for [pixelCount] equal
     * columns over the source window `[startSample, endSample)`: column p
     * covers `[start + span·p/n, start + span·(p+1)/n)` (Long math, at least
     * one sample) and is the min/max of every bin of the chosen level that
     * touches it. A column with NO data (before 0, past the analysed part,
     * past the end) is NaN in both arrays. Allocation-free.
     *
     * @return the level read, or -1 when nothing was filled (empty request).
     */
    fun binsFor(
        startSample: Long,
        endSample: Long,
        pixelCount: Int,
        outMin: FloatArray,
        outMax: FloatArray,
    ): Int {
        if (pixelCount <= 0 || endSample <= startSample) return -1
        require(outMin.size >= pixelCount && outMax.size >= pixelCount) { "output arrays too small" }
        val span = endSample - startSample
        val level = levelFor(span.toDouble() / pixelCount)
        val binS = binSamples(level)
        val count = counts[level]
        val data = levels[level]
        for (p in 0 until pixelCount) {
            val a = startSample + span * p / pixelCount
            var b = startSample + span * (p + 1) / pixelCount
            if (b <= a) b = a + 1
            if (b <= 0 || count == 0) {
                outMin[p] = Float.NaN
                outMax[p] = Float.NaN
                continue
            }
            val i0 = Math.floorDiv(a, binS).coerceAtLeast(0L)
            val i1 = minOf(Math.floorDiv(b - 1, binS), (count - 1).toLong())
            if (i0 > i1) {
                outMin[p] = Float.NaN
                outMax[p] = Float.NaN
                continue
            }
            var mn = 127
            var mx = -127
            var i = i0.toInt()
            val last = i1.toInt()
            while (i <= last) {
                val lo = data[2 * i].toInt()
                val hi = data[2 * i + 1].toInt()
                if (lo < mn) mn = lo
                if (hi > mx) mx = hi
                i++
            }
            outMin[p] = mn / WaveformQuant.SCALE
            outMax[p] = mx / WaveformQuant.SCALE
        }
        return level
    }

    /** The base level's valid bytes (interleaved min, max) — what the cache file stores. */
    fun baseBytes(): ByteArray = levels[0].copyOf(2 * counts[0])

    companion object {
        /** 256 frames per base bin: ~5.3 ms at 48 kHz, 187.5 bins per second. */
        const val BASE_SAMPLES_PER_BIN = 256

        /** Rebuilds the whole pyramid from a stored base level (cache load). */
        fun fromBase(
            sampleRateHz: Int,
            channels: Int,
            samplesPerBin: Int,
            framesAnalyzed: Long,
            base: ByteArray,
            binCount: Int,
        ): Waveform {
            require(base.size >= 2 * binCount) { "base too short" }
            val b = WaveformBuilder(sampleRateHz, channels, samplesPerBin, initialBins = binCount)
            for (i in 0 until binCount) b.appendQuantized(base[2 * i], base[2 * i + 1])
            b.framesAnalyzed = framesAnalyzed
            return b.finish()
        }
    }
}

/**
 * Builds a [Waveform] pyramid INCREMENTALLY, one base bin at a time: when a
 * level's count turns even its last pair is merged into the next level at
 * once, so a [snapshot] at any point is drawable without an O(n) rebuild.
 * Single writer; snapshots may be read from other threads.
 */
class WaveformBuilder(
    private val sampleRateHz: Int,
    private val channels: Int,
    private val samplesPerBin: Int = Waveform.BASE_SAMPLES_PER_BIN,
    initialBins: Int = 1024,
) {
    private val levels = ArrayList<ByteArray>()
    private var counts = IntArray(0)
    private var finished = false

    /** Source frames the appended bins cover (set by the binner / loader). */
    var framesAnalyzed: Long = 0L

    init {
        require(sampleRateHz > 0 && channels > 0 && samplesPerBin > 0) { "bad waveform layout" }
        ensureLevel(0, initialBins.coerceAtLeast(16))
    }

    val baseCount: Int get() = counts[0]

    fun appendBin(min: Float, max: Float) = appendQuantized(WaveformQuant.quantMin(min), WaveformQuant.quantMax(max))

    fun appendQuantized(min: Byte, max: Byte) {
        check(!finished) { "builder already finished" }
        push(0, min, max)
    }

    private fun push(level: Int, min: Byte, max: Byte) {
        ensureLevel(level, 16)
        var arr = levels[level]
        val c = counts[level]
        if (2 * c + 2 > arr.size) {
            arr = arr.copyOf(maxOf(arr.size * 2, 2 * c + 2))
            levels[level] = arr
        }
        arr[2 * c] = min
        arr[2 * c + 1] = max
        counts[level] = c + 1
        if ((c + 1) % 2 == 0) {
            val a = 2 * (c - 1)
            val mn = minOf(arr[a], arr[a + 2])
            val mx = maxOf(arr[a + 1], arr[a + 3])
            push(level + 1, mn, mx)
        }
    }

    private fun ensureLevel(level: Int, initial: Int) {
        while (levels.size <= level) {
            levels.add(ByteArray(2 * initial))
            counts = counts.copyOf(levels.size)
        }
    }

    /** A drawable PARTIAL view of what has been appended so far. */
    fun snapshot(): Waveform = Waveform(
        sampleRateHz, channels, samplesPerBin, framesAnalyzed, complete = false,
        levels = levels.toTypedArray(), counts = counts.copyOf(),
    )

    /**
     * Carries every level's odd trailing bin up alone (its parent is itself),
     * so each level holds ceil(prev / 2) bins and the top level one bin, and
     * returns the COMPLETE waveform. The builder is unusable afterwards.
     */
    fun finish(): Waveform {
        check(!finished) { "builder already finished" }
        finished = true
        var level = 0
        while (level < levels.size) {
            val c = counts[level]
            if (c <= 1) break
            if (c % 2 == 1) {
                val arr = levels[level]
                push(level + 1, arr[2 * (c - 1)], arr[2 * (c - 1) + 1])
            }
            level++
        }
        // Drop levels above the single-bin top (a level can only exist with data).
        var top = 0
        while (top + 1 < levels.size && counts[top] > 1) top++
        return Waveform(
            sampleRateHz, channels, samplesPerBin, framesAnalyzed, complete = true,
            levels = Array(top + 1) { levels[it] }, counts = counts.copyOf(top + 1),
        )
    }
}

/**
 * Folds interleaved PCM blocks into base bins. The bin accumulator survives
 * across blocks, so ANY block cut yields the same bins (pinned by test).
 */
class WaveformBinner(
    private val channels: Int,
    private val sink: WaveformBuilder,
    private val samplesPerBin: Int = Waveform.BASE_SAMPLES_PER_BIN,
) {
    private var inBin = 0
    private var mn = Float.POSITIVE_INFINITY
    private var mx = Float.NEGATIVE_INFINITY

    /** Folds [frames] interleaved frames of [block] starting at [offset] (in floats). */
    fun accept(block: FloatArray, offset: Int, frames: Int) {
        var idx = offset
        for (f in 0 until frames) {
            for (c in 0 until channels) {
                val v = block[idx++]
                if (v < mn) mn = v
                if (v > mx) mx = v
            }
            if (++inBin == samplesPerBin) emit()
        }
        sink.framesAnalyzed += frames
    }

    /** Emits the trailing partial bin, if any. */
    fun flush() {
        if (inBin > 0) emit()
    }

    private fun emit() {
        sink.appendBin(mn, mx)
        inBin = 0
        mn = Float.POSITIVE_INFINITY
        mx = Float.NEGATIVE_INFINITY
    }
}

/** Streams a whole [PcmBlockSource] into a complete [Waveform]. */
object WaveformGenerator {

    /** Frames read per block (~170 ms at 48 kHz): bounded memory, cancel latency of one block. */
    const val BLOCK_FRAMES = 8192

    /** A partial snapshot every this many base bins (~11 s of 48 kHz audio). */
    const val PUBLISH_EVERY_BINS = 2048

    /**
     * Reads `[0, frameCount)` in [blockFrames] blocks. [cancelled] is polled
     * before every block: true -> returns null (the partial work is dropped).
     * [onPartial] receives a drawable snapshot every [publishEveryBins] bins.
     * Decoder exceptions propagate (the repository turns them into FAILED).
     */
    fun generate(
        source: PcmBlockSource,
        blockFrames: Int = BLOCK_FRAMES,
        publishEveryBins: Int = PUBLISH_EVERY_BINS,
        samplesPerBin: Int = Waveform.BASE_SAMPLES_PER_BIN,
        cancelled: () -> Boolean = { false },
        onPartial: (Waveform) -> Unit = {},
    ): Waveform? {
        require(blockFrames > 0) { "blockFrames must be > 0" }
        require(publishEveryBins > 0) { "publishEveryBins must be > 0" }
        val ch = source.channels
        val total = source.frameCount.coerceAtLeast(0L)
        val expectedBins = ((total + samplesPerBin - 1) / samplesPerBin).coerceIn(16L, Int.MAX_VALUE / 4L).toInt()
        val builder = WaveformBuilder(source.sampleRateHz, ch, samplesPerBin, expectedBins)
        val binner = WaveformBinner(ch, builder, samplesPerBin)
        val block = FloatArray(blockFrames * ch)
        var pos = 0L
        var nextPublish = publishEveryBins
        while (pos < total) {
            if (cancelled()) return null
            val n = minOf(blockFrames.toLong(), total - pos).toInt()
            source.read(pos, n, block, 0)
            binner.accept(block, 0, n)
            pos += n
            if (builder.baseCount >= nextPublish && pos < total) {
                onPartial(builder.snapshot())
                nextPublish = builder.baseCount + publishEveryBins
            }
        }
        if (cancelled()) return null
        binner.flush()
        return builder.finish()
    }
}
