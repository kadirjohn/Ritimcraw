package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.audio.sonic.SonicFloat
import java.security.MessageDigest
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * RETIMED AUDIO (plan WP 4.3, D6): a time-mapped clip's sound is rendered ONCE,
 * offline, onto the clip's own timeline axis and stored as PCM
 * ([RetimeAudioCache]); the mixer then reads that cache like any other source
 * at speed 1 (identity mapping: clip-local mix sample i = cache sample i). Preview
 * and export read the SAME cache file, so what you hear is what you export.
 *
 * The cache identity is [RetimeKey]: the source, the consumed source window, a hash
 * of everything that shapes the output (the map with any transition handles, the
 * project grid, the mode) and the format. Any edit that changes the sound changes
 * the key, so a stale cache is never read — it simply ages out (30 days unused,
 * [RetimeCacheCleanup]).
 */
data class RetimeKey(
    val sourceId: String,
    /** First source sample of the consumed window (inclusive), at [sampleRate]. */
    val srcStartSample: Long,
    /** End of the consumed window (exclusive), at [sampleRate]. */
    val srcEndSample: Long,
    /** SHA-1 of the rendered time map + grid ([RetimeAudio.mapHash]). */
    val timeMapHash: String,
    /** [RetimeAudio.ALGO_SONIC], [RetimeAudio.ALGO_VARISPEED] or [RetimeAudio.ALGO_MUTE]. */
    val algo: String,
    val sampleRate: Int = AudioPlan.DEFAULT_MIX_RATE_HZ,
    val channels: Int = 2,
) {
    /** The file stem: sha1 of every field (`projects/<pid>/cache/retime/<stem>.f32`). */
    val stem: String
        get() = RetimeAudio.sha1(
            "rk1|$sourceId|$srcStartSample|$srcEndSample|$timeMapHash|$algo|$sampleRate|$channels",
        )
}

/**
 * One retimed clip's render recipe: the [key], the [map] actually rendered (the
 * clip's map, plus edge segments when a transition extends it), the grid and the
 * exact output length. Built by [RetimeAudio.spec]; [withHandles] rebuilds it
 * for a transition's head / tail ([TransitionAudio]).
 */
data class RetimeSpec(
    val key: RetimeKey,
    val map: ClipTimeMap,
    /** Mix samples per project frame (rate * den / num). */
    val samplesPerFrame: Double,
    /** N_total: the cache's exact frame count. */
    val totalSamples: Long,
    /** N_k: output sample at each segment boundary of [map] (size = segments + 1). */
    val boundaries: LongArray,
    /** The consumed source window in project frames (playback order lives in [map].reverse). */
    val windowStartFrames: Double,
    val windowEndFrames: Double,
    /** Transition handle extension rendered before / after the clip (mix samples). */
    val headSamples: Long,
    val tailSamples: Long,
    internal val base: Base,
) {
    /** The un-extended inputs, kept so [withHandles] can rebuild. */
    data class Base(
        val sourceId: String,
        val map: ClipTimeMap,
        val clipDuration: Double,
        val sourceStart: Double,
        val projectRate: FrameRate,
        val mixRateHz: Int,
        val channels: Int,
    )

    /** This clip's spec extended by [head] / [tail] mix samples of edge-speed handle. */
    fun withHandles(head: Long, tail: Long): RetimeSpec =
        RetimeAudio.spec(base, head, tail)

    override fun equals(other: Any?): Boolean =
        other is RetimeSpec && other.key == key && other.headSamples == headSamples && other.tailSamples == tailSamples
    override fun hashCode(): Int = key.hashCode()
}

/** A float PCM consumer (interleaved frames). */
fun interface FloatSink {
    fun write(buf: FloatArray, offset: Int, frames: Int)
}

object RetimeAudio {

    const val ALGO_SONIC = "sonic-f1"
    const val ALGO_VARISPEED = "varispeed-1"
    const val ALGO_MUTE = "mute"

    /** PRESERVE_PITCH works between these speeds; outside it the clip falls back to MUTE (D6). */
    const val MIN_PITCH_SPEED = 0.25
    const val MAX_PITCH_SPEED = 4.0

    /** Ramp / varispeed slice length: 10 ms at 48 kHz. */
    const val SLICE_SECONDS = 0.010

    /** Edge fade (freeze edges, the tail): 5 ms. */
    const val FADE_SECONDS = 0.005

    /** True when [map]'s PRESERVE_PITCH must fall back to MUTE: a moving piece slower than 0.25x or faster than 4x. */
    fun pitchOutOfRange(map: ClipTimeMap): Boolean = map.segments.any { s ->
        when (s) {
            is SpeedSegment.Freeze -> false
            is SpeedSegment.Constant -> s.speed < MIN_PITCH_SPEED || s.speed > MAX_PITCH_SPEED
            // Speed is monotone over a (windowed) ramp: its ends bound it.
            is SpeedSegment.Ramp -> listOf(s.startSpeed, s.endSpeed).any { it < MIN_PITCH_SPEED || it > MAX_PITCH_SPEED }
        }
    }

    /** The algorithm [map]'s audio mode renders with (MUTE = no cache, silence). */
    fun algoFor(map: ClipTimeMap): String = when (map.audio) {
        AudioRetime.MUTE -> ALGO_MUTE
        AudioRetime.VARISPEED -> ALGO_VARISPEED
        AudioRetime.PRESERVE_PITCH -> if (pitchOutOfRange(map)) ALGO_MUTE else ALGO_SONIC
    }

    /**
     * The spec of [clip] (retimed by [map]) on the mix grid. [channels] is the
     * cache layout: 1 for a mono source (keeps the mono pan law), else 2.
     */
    fun spec(
        clip: TimelineClip,
        sourceId: String,
        map: ClipTimeMap,
        projectRate: FrameRate,
        mixRateHz: Int,
        channels: Int,
    ): RetimeSpec = spec(
        RetimeSpec.Base(
            sourceId = sourceId,
            map = map,
            clipDuration = clip.timelineRange.duration,
            sourceStart = clip.sourceRange.start,
            projectRate = projectRate,
            mixRateHz = mixRateHz,
            channels = if (channels == 1) 1 else 2,
        ),
        0L,
        0L,
    )

    internal fun spec(b: RetimeSpec.Base, head: Long, tail: Long): RetimeSpec {
        val spf = b.mixRateHz.toDouble() * b.projectRate.den / b.projectRate.num
        val table = TimeMapMath.Table(b.map)
        val consumed = table.s(b.clipDuration)
        // The rendered map: the clip's own segments trimmed / padded to its duration,
        // then the transition handles at the edge speeds (D5 edge extension).
        val segs = ArrayList<SpeedSegment>()
        val headF = head / spf
        val tailF = tail / spf
        if (head > 0L) segs += edge(headF, b.map.segments.first().startSpeed)
        segs += fitted(b.map, b.clipDuration)
        if (tail > 0L) segs += edge(tailF, b.map.segments.last().endSpeed)
        val rendered = b.map.copy(segments = segs)
        val headC = if (head > 0L) b.map.segments.first().startSpeed * headF else 0.0
        val tailC = if (tail > 0L) b.map.segments.last().endSpeed * tailF else 0.0
        // The window in project frames: forward plays it from its start; reverse from its end
        // (the head, before the clip, shows source past the clip's end).
        val (w0, w1) = if (!b.map.reverse) {
            (b.sourceStart - headC) to (b.sourceStart + consumed + tailC)
        } else {
            (b.sourceStart - tailC) to (b.sourceStart + consumed + headC)
        }
        val bounds = LongArray(segs.size + 1)
        var t = 0.0
        for (i in segs.indices) {
            t += segs[i].durationFrames
            bounds[i + 1] = Math.round(t * spf)
        }
        if (head > 0L) bounds[1] = head // exact by construction; guard against float noise
        val total = bounds[segs.size]
        val algo = algoFor(b.map)
        val key = RetimeKey(
            sourceId = b.sourceId,
            srcStartSample = AudioPlan.sampleAt(w0, b.mixRateHz, b.projectRate),
            srcEndSample = AudioPlan.sampleAt(w1, b.mixRateHz, b.projectRate),
            timeMapHash = mapHash(rendered, b.projectRate, total),
            algo = algo,
            sampleRate = b.mixRateHz,
            channels = b.channels,
        )
        return RetimeSpec(key, rendered, spf, total, bounds, w0, w1, head, tail, b)
    }

    private fun edge(frames: Double, speed: Double): SpeedSegment =
        if (speed > 0.0) SpeedSegment.Constant(frames, speed) else SpeedSegment.Freeze(frames)

    /** [map]'s segments cut (or extended at the last speed) to exactly [duration] frames. */
    private fun fitted(map: ClipTimeMap, duration: Double): List<SpeedSegment> {
        val total = map.durationFrames
        if (kotlin.math.abs(total - duration) < 1e-9 || duration <= 0.0) return map.segments
        if (duration > total) return map.segments + edge(duration - total, map.segments.last().endSpeed)
        return RetimeOps.slice(map, 0.0, duration).segments
    }

    /** SHA-1 of the canonical text of [map] (+ grid and length): changes with any audible edit. */
    fun mapHash(map: ClipTimeMap, rate: FrameRate, totalSamples: Long): String {
        val sb = StringBuilder("tm1|r=").append(rate.num).append('/').append(rate.den)
            .append("|n=").append(totalSamples).append("|rev=").append(map.reverse)
            .append("|a=").append(map.audio.wire)
        for (s in map.segments) {
            sb.append('|')
            when (s) {
                is SpeedSegment.Constant -> sb.append("c,").append(s.durationFrames).append(',').append(s.speed)
                is SpeedSegment.Freeze -> sb.append("f,").append(s.durationFrames)
                is SpeedSegment.Ramp -> sb.append("r,").append(s.durationFrames).append(',').append(s.from)
                    .append(',').append(s.to).append(',').append(s.curve.wire)
                    .append(',').append(s.phaseStart).append(',').append(s.phaseEnd)
            }
        }
        return sha1(sb.toString())
    }

    fun sha1(text: String): String {
        val d = MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        val out = CharArray(d.size * 2)
        for (i in d.indices) {
            val v = d[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }

    /**
     * [raw] (any rate, any supported layout) as a [rateHz] / [channels] source:
     * channel fold (mono duplicated, 5.1/7.1 downmixed, stereo averaged to mono when
     * a mono cache is asked) then the shared band-limited resampler.
     */
    fun adapt(raw: PcmBlockSource, rateHz: Int, channels: Int): PcmBlockSource {
        val folded = ChannelFold.of(raw, channels)
        return if (folded.sampleRateHz == rateHz) folded else ResampledBlockSource(folded, rateHz)
    }
}

/** A [PcmBlockSource] with [target] channels over [inner] (see [RetimeAudio.adapt]). */
private class ChannelFold(private val inner: PcmBlockSource, private val target: Int) : PcmBlockSource {
    override val sampleRateHz: Int get() = inner.sampleRateHz
    override val channels: Int get() = target
    override val frameCount: Long get() = inner.frameCount
    private var scratch = FloatArray(0)

    override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
        val ic = inner.channels
        if (scratch.size < frames * ic) scratch = FloatArray(frames * ic)
        inner.read(sourceSampleStart, frames, scratch, 0)
        var d = outOffset
        for (f in 0 until frames) {
            val b = f * ic
            if (target == 1) {
                var s = 0f
                for (c in 0 until ic) s += scratch[b + c]
                out[d++] = s / ic
            } else {
                // ic == 1 here (2 is passed through by [of]).
                out[d++] = scratch[b]
                out[d++] = scratch[b]
            }
        }
    }

    companion object {
        fun of(src: PcmBlockSource, target: Int): PcmBlockSource {
            if (src.channels == target) return src
            if (target == 2 && src.channels > 2) {
                val layout = ChannelLayout.ofChannelCount(src.channels)
                    ?: throw IllegalArgumentException("unsupported channel layout ${src.channels}")
                return StereoDownmixSource(src, layout)
            }
            return ChannelFold(src, target)
        }
    }
}

/** [inner] resampled to [rateHz] by the mix core's [StreamResampler] (random access). */
private class ResampledBlockSource(inner: PcmBlockSource, rateHz: Int) : PcmBlockSource {
    override val sampleRateHz: Int = rateHz
    override val channels: Int = inner.channels
    override val frameCount: Long =
        ceil(inner.frameCount.toDouble() * rateHz / inner.sampleRateHz).toLong()
    private val resampler = StreamResampler(inner, rateHz, startSample = 0L, maxChunkFrames = 4096)

    override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
        resampler.render(sourceSampleStart, frames, out, outOffset)
    }
}

/**
 * The consumed source window read in PLAYBACK order: offset 0 is the window's
 * first sample forward, its last sample in reverse (the source slice reversed,
 * D6). Blocks are cached so a reverse read never seeks the decoder per sample.
 */
internal class RetimeInput(
    private val src: PcmBlockSource,
    private val winStart: Long,
    private val winEnd: Long,
    private val reverse: Boolean,
) {
    val channels = src.channels
    private val block = 16384
    private val cache = FloatArray(block * channels)
    private val tmp = FloatArray(block * channels)
    private var cacheStart = Long.MIN_VALUE

    fun read(off: Long, n: Int, out: FloatArray, outOff: Int) {
        val ch = channels
        var done = 0
        while (done < n) {
            val o = off + done
            if (cacheStart == Long.MIN_VALUE || o < cacheStart || o >= cacheStart + block) load(o - 512)
            val m = min((cacheStart + block - o).toInt(), n - done)
            System.arraycopy(cache, ((o - cacheStart) * ch).toInt(), out, outOff + done * ch, m * ch)
            done += m
        }
    }

    private fun load(from: Long) {
        cacheStart = from
        val ch = channels
        if (!reverse) {
            src.read(winStart + from, block, cache, 0)
        } else {
            src.read(winEnd - from - block, block, tmp, 0)
            for (i in 0 until block) System.arraycopy(tmp, (block - 1 - i) * ch, cache, i * ch, ch)
        }
    }
}

/**
 * Renders one [RetimeSpec] (plan WP 4.3 algorithm) from [source] — the clip's
 * source already at the spec's rate and channel count ([RetimeAudio.adapt]).
 *
 *  - Output boundaries come from ABSOLUTE times: N_k = round(T_k * rate); the
 *    total is exactly N_total ([RetimeSpec.totalSamples]), whatever the stretch
 *    engine produced (padded / trimmed per run, never drifting).
 *  - PRESERVE_PITCH: consecutive moving segments are ONE Sonic stream (never
 *    broken at a constant / ramp boundary), fed in 10 ms output slices; each
 *    slice's speed is the map's mean speed over the slice (= the constant speed
 *    on a constant piece, the slice-centre speed of a ramp to second order).
 *  - FREEZE: silence; the neighbouring audio fades out / in over 5 ms.
 *  - REVERSE: the source window is read reversed ([RetimeInput]).
 *  - VARISPEED: the mix core's polyphase kernel at the slice's ratio (pitch moves
 *    with speed), positions linear within each 10 ms slice and exact at its ends.
 *  - The last 5 ms of the output fade to 0.
 */
class RetimeAudioRenderer(
    private val source: PcmBlockSource,
    private val spec: RetimeSpec,
) {
    private val rate = spec.key.sampleRate
    private val ch = spec.key.channels
    private val table = TimeMapMath.Table(spec.map)
    private val windowStart = spec.key.srcStartSample
    private val input = RetimeInput(source, windowStart, spec.key.srcEndSample, spec.map.reverse)
    private val slice = max(1, Math.round(rate * RetimeAudio.SLICE_SECONDS).toInt())
    private val fade = max(1, Math.round(rate * RetimeAudio.FADE_SECONDS).toInt())

    init {
        require(source.sampleRateHz == rate && source.channels == ch) {
            "the renderer needs a ${rate} Hz / $ch ch source (RetimeAudio.adapt)"
        }
    }

    /** Input offset (playback order, samples from the window start) at output sample [o]. */
    private fun posAt(o: Long): Double {
        val t = (o / spec.samplesPerFrame).coerceIn(0.0, table.duration)
        return table.s(t) * spec.samplesPerFrame
    }

    /** Writes exactly [RetimeSpec.totalSamples] frames to [out]. */
    fun render(out: FloatSink, progress: (Float) -> Unit = {}) {
        val total = spec.totalSamples
        if (spec.key.algo == RetimeAudio.ALGO_MUTE) {
            silence(out, total)
            return
        }
        val segs = spec.map.segments
        val b = spec.boundaries
        val writer = RunWriter(out, ch, fade)
        var k = 0
        while (k < segs.size) {
            val start = b[k]
            if (segs[k] is SpeedSegment.Freeze) {
                var e = k
                while (e + 1 < segs.size && segs[e + 1] is SpeedSegment.Freeze) e++
                silence(out, b[e + 1] - start)
                k = e + 1
            } else {
                var e = k
                while (e + 1 < segs.size && segs[e + 1] !is SpeedSegment.Freeze) e++
                val end = b[e + 1]
                writer.begin(fadeIn = k > 0, length = end - start)
                if (spec.key.algo == RetimeAudio.ALGO_VARISPEED) varispeedRun(writer, start, end, total, progress)
                else sonicRun(writer, start, end, total, progress)
                writer.end()
                k = e + 1
            }
            progress((b[k].toDouble() / max(1L, total)).toFloat())
        }
    }

    private fun silence(out: FloatSink, frames: Long) {
        val z = FloatArray(4096 * ch)
        var left = frames
        while (left > 0) {
            val n = min(4096L, left).toInt()
            out.write(z, 0, n)
            left -= n
        }
    }

    private fun sonicRun(w: RunWriter, start: Long, end: Long, total: Long, progress: (Float) -> Unit) {
        val sonic = SonicFloat(rate, ch)
        sonic.setPitch(1f)
        sonic.setRate(1f)
        var inBuf = FloatArray(slice * 5 * ch)
        val outBuf = FloatArray(slice * 8 * ch)
        var o = start
        var p0 = posAt(start)
        var in0 = Math.round(p0)
        var n = 0
        while (o < end) {
            val o1 = min(o + slice, end)
            val p1 = posAt(o1)
            val in1 = Math.round(p1)
            val speed = ((p1 - p0) / (o1 - o)).coerceIn(RetimeAudio.MIN_PITCH_SPEED, RetimeAudio.MAX_PITCH_SPEED)
            sonic.setSpeed(speed.toFloat())
            val count = (in1 - in0).toInt()
            if (count > 0) {
                if (inBuf.size < count * ch) inBuf = FloatArray(count * ch)
                input.read(in0, count, inBuf, 0)
                sonic.writeFloat(inBuf, 0, count)
            }
            drain(sonic, w, outBuf)
            o = o1
            p0 = p1
            in0 = in1
            if (++n % 100 == 0) progress((o.toDouble() / max(1L, total)).toFloat())
        }
        sonic.flush()
        drain(sonic, w, outBuf)
    }

    private fun drain(sonic: SonicFloat, w: RunWriter, buf: FloatArray) {
        val cap = buf.size / ch
        while (true) {
            val got = sonic.readFloat(buf, 0, cap)
            if (got <= 0) return
            w.write(buf, got)
        }
    }

    private fun varispeedRun(w: RunWriter, start: Long, end: Long, total: Long, progress: (Float) -> Unit) {
        val outBuf = FloatArray(slice * ch)
        var win = FloatArray(0)
        var o = start
        var pa = posAt(start)
        var n = 0
        while (o < end) {
            val o1 = min(o + slice, end)
            val pb = posAt(o1)
            val count = (o1 - o).toInt()
            val v = (pb - pa) / count
            val kernel = kernelFor(v)
            val half = kernel.halfTaps
            val taps = kernel.taps
            val table = kernel.table
            val lo = floor(min(pa, pb)).toLong() - (half - 1)
            val hi = floor(max(pa, pb)).toLong() + half + 1
            val span = (hi - lo).toInt()
            if (win.size < span * ch) win = FloatArray(span * ch)
            input.read(lo, span, win, 0)
            for (i in 0 until count) {
                val p = pa + (pb - pa) * i / count
                val n0 = floor(p).toLong()
                val x = (p - n0) * PolyphaseKernel.PHASES
                var row = x.toInt()
                var t = (x - row).toFloat()
                if (row >= PolyphaseKernel.PHASES) {
                    row = PolyphaseKernel.PHASES - 1
                    t = 1f
                }
                val ra = row * taps
                val rb = ra + taps
                val w0 = (n0 - (half - 1) - lo).toInt() * ch
                for (c in 0 until ch) {
                    var sa = 0f
                    var sb = 0f
                    var idx = w0 + c
                    for (k in 0 until taps) {
                        val s = win[idx]
                        sa += table[ra + k] * s
                        sb += table[rb + k] * s
                        idx += ch
                    }
                    outBuf[i * ch + c] = sa + t * (sb - sa)
                }
            }
            w.write(outBuf, count)
            o = o1
            pa = pb
            if (++n % 100 == 0) progress((o.toDouble() / max(1L, total)).toFloat())
        }
    }

    /** The shared polyphase kernel for speed [v] (anti-aliased when faster than 1x; 1/8 steps). */
    private fun kernelFor(v: Double): PolyphaseKernel {
        if (v <= 1.0) return PolyphaseKernel.forRates(rate, rate)
        val steps = ceil(min(v, PolyphaseKernel.MAX_DECIMATION.toDouble()) * 8.0).toLong()
        val srcRate = (rate.toLong() * steps / 8L).toInt()
        return PolyphaseKernel.forRates(srcRate, rate)
    }
}

/**
 * One moving run's output, exactly [begin]'s length: frames past the length are
 * dropped, the last [fade] real frames are held back and faded to 0 at [end], a
 * shortfall is padded with silence after that fade, and the first [fade] frames
 * fade in when asked (after a freeze).
 */
private class RunWriter(private val sink: FloatSink, private val ch: Int, private val fade: Int) {
    private var hold = FloatArray(0)
    private var held = 0
    private var written = 0L
    private var fadeIn = false
    private var length = 0L

    fun begin(fadeIn: Boolean, length: Long) {
        this.fadeIn = fadeIn
        this.length = length
        held = 0
        written = 0
    }

    fun write(buf: FloatArray, frames: Int) {
        val accept = min(frames.toLong(), length - written - held).toInt()
        if (accept <= 0) return
        if (hold.size < (held + accept) * ch) hold = hold.copyOf((held + accept + 4096) * ch)
        System.arraycopy(buf, 0, hold, held * ch, accept * ch)
        if (fadeIn) {
            for (f in 0 until accept) {
                val idx = written + held + f
                if (idx >= fade) break
                val g = idx.toFloat() / fade
                for (c in 0 until ch) hold[(held + f) * ch + c] *= g
            }
        }
        held += accept
        if (held > fade) emit(held - fade)
    }

    private fun emit(frames: Int) {
        if (frames <= 0) return
        sink.write(hold, 0, frames)
        written += frames
        System.arraycopy(hold, frames * ch, hold, 0, (held - frames) * ch)
        held -= frames
    }

    /** Fades the held real tail to 0, emits it, then pads silence to exactly the run length. */
    fun end() {
        val n = held
        for (f in 0 until n) {
            val g = (n - f).toFloat() / (n + 1)
            for (c in 0 until ch) hold[f * ch + c] *= g
        }
        emit(n)
        val z = FloatArray(4096 * ch)
        while (written < length) {
            val m = min(4096L, length - written).toInt()
            sink.write(z, 0, m)
            written += m
        }
    }
}
