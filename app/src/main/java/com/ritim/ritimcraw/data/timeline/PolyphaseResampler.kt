package com.ritim.ritimcraw.data.timeline

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The band-limited resampling kernel of the audio mix core (WP 4.1, D15,
 * docs/AUDIO_MIXER_CORE.md §Resampler): a Kaiser-windowed sinc, tabulated as a
 * polyphase bank and shared by every voice that converts between the same two
 * rates. Building it (sin / Bessel evaluations) happens ONCE per rate pair
 * ([forRates] caches); the per-sample path only multiplies table rows.
 *
 * PARAMETERS (and why):
 *  - cutoff `0.4875 * s` cycles per source sample, `s = min(1, target/source)`:
 *    the -6 dB point sits at 97.5 % of the LOWER Nyquist (23.4 kHz of a 48 kHz
 *    output, 21.5 kHz of a 44.1 kHz source), so up-sampling keeps the audible
 *    band (to ~19.6 kHz at 44.1 kHz) within ~0.1 dB, and down-sampling cuts
 *    what would alias into the audible band while content between the cutoff
 *    and the target Nyquist is merely rolled off. The anti-alias filter of a
 *    down-conversion IS this kernel stretched by `1/s` (inventory §7.4 G6).
 *  - Kaiser beta 8.6 (~87 dB stop-band): the first sidelobes of a plain sinc
 *    are only -21 dB; 87 dB puts folded energy below the 16-bit noise floor
 *    (-96 dB) for typical programme level.
 *  - `halfTaps = ceil(32 / s)` source taps per side: 64 taps total for
 *    up-conversion (transition band ~0.086 of the source rate, i.e. 3.8 kHz
 *    wide at 44.1 kHz), 128 for 96 -> 48 kHz (the same transition, relative to
 *    the output rate). The kernel is stretched, never truncated, so the
 *    stop-band does not degrade with the ratio.
 *  - 512 phases + one wrap row, adjacent rows linearly interpolated:
 *    interpolation error of a row pair is below -100 dB (about 4e-6), so ANY
 *    rational ratio is handled with one table (44.1 -> 48 needs 160 exact
 *    phases, 22.05 -> 48 needs 320, an odd rate needs more than a table could
 *    hold).
 *  - every row is renormalised to sum to exactly 1: DC passes at unity in
 *    every phase.
 *
 * LAYOUT: [table] holds `PHASES + 1` rows of [taps] floats. Row `p` holds the
 * weights for fractional position `p / PHASES`: for a read position `n0 + f`
 * the tap `i` multiplies the source sample `n0 - (halfTaps - 1) + i` by
 * `table[row * taps + i]`.
 */
class PolyphaseKernel private constructor(
    val sourceRateHz: Int,
    val targetRateHz: Int,
    val halfTaps: Int,
    val table: FloatArray,
) {
    /** Taps per output sample. */
    val taps: Int get() = 2 * halfTaps

    companion object {
        /** Phase rows (a wrap row `PHASES` follows). */
        const val PHASES = 512

        /** Source taps per side at ratio >= 1 (scaled up by `1/s` when decimating). */
        const val BASE_HALF_TAPS = 32

        /** Cutoff as a fraction of the lower Nyquist, cycles/source-sample before the `s` scale. */
        const val CUTOFF = 0.4875

        /** Kaiser window shape (~87 dB stop-band). */
        const val KAISER_BETA = 8.6

        /** Largest supported source/target ratio (beyond it the table would be huge). */
        const val MAX_DECIMATION = 32

        private val cache = HashMap<Long, PolyphaseKernel>()

        /** The shared kernel for a rate pair (built on first use, then cached). */
        @Synchronized
        fun forRates(sourceRateHz: Int, targetRateHz: Int): PolyphaseKernel {
            require(sourceRateHz > 0 && targetRateHz > 0) { "rates must be > 0 (AUD-06)" }
            val key = (sourceRateHz.toLong() shl 32) or targetRateHz.toLong()
            return cache.getOrPut(key) { build(sourceRateHz, targetRateHz) }
        }

        /** True when [forRates] can build this pair (ratio limit). */
        fun supports(sourceRateHz: Int, targetRateHz: Int): Boolean =
            sourceRateHz > 0 && targetRateHz > 0 &&
                sourceRateHz.toLong() <= targetRateHz.toLong() * MAX_DECIMATION

        private fun build(sourceRateHz: Int, targetRateHz: Int): PolyphaseKernel {
            require(supports(sourceRateHz, targetRateHz)) {
                "ratio $sourceRateHz -> $targetRateHz exceeds ${MAX_DECIMATION}:1"
            }
            val s = min(1.0, targetRateHz.toDouble() / sourceRateHz)
            val fc = CUTOFF * s
            val halfTaps = ceil(BASE_HALF_TAPS / s).toInt()
            val taps = 2 * halfTaps
            val i0Beta = bessel0(KAISER_BETA)
            val table = FloatArray((PHASES + 1) * taps)
            val tmp = DoubleArray(taps)
            for (row in 0..PHASES) {
                val phi = row.toDouble() / PHASES
                var sum = 0.0
                for (i in 0 until taps) {
                    val x = phi - (i - (halfTaps - 1))
                    val r = x / halfTaps
                    val w = if (r <= -1.0 || r >= 1.0) 0.0
                    else bessel0(KAISER_BETA * sqrt(1.0 - r * r)) / i0Beta
                    val u = 2.0 * fc * x
                    val sinc = if (kotlin.math.abs(u) < 1e-12) 1.0 else sin(PI * u) / (PI * u)
                    val v = 2.0 * fc * sinc * w
                    tmp[i] = v
                    sum += v
                }
                for (i in 0 until taps) table[row * taps + i] = (tmp[i] / sum).toFloat()
            }
            return PolyphaseKernel(sourceRateHz, targetRateHz, halfTaps, table)
        }

        /** Modified Bessel function of the first kind, order 0 (power series). */
        private fun bessel0(x: Double): Double {
            var sum = 1.0
            var term = 1.0
            val q = x * x / 4.0
            var k = 1
            while (k < 200) {
                term *= q / (k.toDouble() * k)
                sum += term
                if (term < sum * 1e-18) break
                k++
            }
            return sum
        }
    }
}

/**
 * A STATEFUL band-limited resampler over a [PcmBlockSource] (WP 4.1, D15):
 * renders output samples at [targetRateHz] by reading the source at its own
 * rate through a sliding window — only a few hundred source frames are ever
 * held, never the whole clip. Used per voice by [StreamingAudioMixer] and
 * usable on its own.
 *
 * POSITION RULE (the AUD-06 rule, ONE formula): output index `o` (0 = the
 * first output sample) reads the source at
 * `startSample + startResidual + o * sourceRate / targetRate` — exactly
 * [AudioPlan.sourcePosition]; the offset term is an exact Long rational, never
 * accumulated floating point. EQUAL RATES are the exact identity: no kernel
 * runs, the source samples are copied (the residual is dropped, as in
 * [AudioPlan.sourcePosition]).
 *
 * STATE & BLOCK INDEPENDENCE: each output depends only on its own absolute
 * index and the source samples around its position, and the dot product runs in
 * a fixed tap order, so rendering the same index range with ANY block sizes —
 * or after a seek, or after [reset] — gives the same floats, bit for bit
 * (pinned by test). The state kept between calls is the window of source frames
 * (history + lookahead) so consecutive blocks do not re-read the overlap.
 *
 * SILENCE (the plan's consumer-clamp rule): source frames outside
 * `[windowStart, windowEnd)` (the clip's trim window, intersected with the
 * source's own `[0, frameCount)`) are ZERO — to the kernel as input and, for an
 * output whose own position lies outside the window, as output. Never a wrap,
 * a repeat, a hold.
 *
 * No allocation in [render]; the window buffer is sized at construction for
 * [maxChunkFrames] outputs (bigger requests are processed in chunks).
 * Not thread-safe.
 */
class StreamResampler(
    private val source: PcmBlockSource,
    val targetRateHz: Int,
    private val startSample: Long,
    private val startResidual: Double = 0.0,
    windowStart: Long = 0L,
    windowEnd: Long = source.frameCount,
    private val maxChunkFrames: Int = 2048,
) {
    init {
        require(maxChunkFrames > 0) { "maxChunkFrames must be > 0" }
        require(targetRateHz > 0) { "target rate must be > 0 (AUD-06)" }
        require(PolyphaseKernel.supports(source.sampleRateHz, targetRateHz)) {
            "ratio ${source.sampleRateHz} -> $targetRateHz is not supported (max ${PolyphaseKernel.MAX_DECIMATION}:1)"
        }
    }

    val sourceRateHz: Int = source.sampleRateHz
    val channels: Int = source.channels

    private val identity = sourceRateHz == targetRateHz
    private val wLo = max(windowStart, 0L)
    private val wHi = min(windowEnd, source.frameCount)

    // Step of the exact rational position per output: q whole + r/target.
    private val stepQ: Long = (sourceRateHz / targetRateHz).toLong()
    private val stepR: Long = (sourceRateHz % targetRateHz).toLong()

    private val kernel: PolyphaseKernel? =
        if (identity) null else PolyphaseKernel.forRates(sourceRateHz, targetRateHz)
    private val taps = kernel?.taps ?: 0
    private val half = kernel?.halfTaps ?: 0
    private val table = kernel?.table ?: FloatArray(0)

    private val capFrames: Int =
        if (identity) 0
        else (((maxChunkFrames.toLong() * sourceRateHz + targetRateHz - 1) / targetRateHz) + taps + 4).toInt()
    private val win = FloatArray(capFrames * channels)
    private var winStart = 0L
    private var winLen = 0

    /** Drops the cached window (a seek needs no call: [render] re-reads on demand). */
    fun reset() {
        winLen = 0
    }

    /**
     * Renders [frames] output samples starting at output index [firstOutput]
     * into [out] (interleaved, [channels] per frame, from [outOffset]).
     */
    fun render(firstOutput: Long, frames: Int, out: FloatArray, outOffset: Int) {
        require(frames >= 0) { "frames must be >= 0" }
        var done = 0
        while (done < frames) {
            val n = min(maxChunkFrames, frames - done)
            if (identity) {
                renderIdentity(firstOutput + done, n, out, outOffset + done * channels)
            } else {
                renderChunk(firstOutput + done, n, out, outOffset + done * channels)
            }
            done += n
        }
    }

    private fun renderIdentity(firstOutput: Long, n: Int, out: FloatArray, off: Int) {
        val ch = channels
        val p0 = Math.addExact(startSample, firstOutput)
        val lo = max(p0, wLo)
        val hi = min(p0 + n, wHi)
        if (lo >= hi) {
            java.util.Arrays.fill(out, off, off + n * ch, 0f)
            return
        }
        val head = (lo - p0).toInt()
        val mid = (hi - lo).toInt()
        java.util.Arrays.fill(out, off, off + head * ch, 0f)
        source.read(lo, mid, out, off + head * ch)
        java.util.Arrays.fill(out, off + (head + mid) * ch, off + n * ch, 0f)
    }

    private fun renderChunk(firstOutput: Long, n: Int, out: FloatArray, off: Int) {
        val ch = channels
        val dst = targetRateHz.toLong()
        val num = Math.multiplyExact(firstOutput, sourceRateHz.toLong())
        var q = Math.floorDiv(num, dst)
        var r = Math.floorMod(num, dst)

        // The window the whole chunk needs: first tap of the first output to
        // last tap of the last output (positions are non-decreasing).
        val first = AudioPlan.sourcePosition(startSample, startResidual, sourceRateHz, targetRateHz, firstOutput)
        val last = AudioPlan.sourcePosition(startSample, startResidual, sourceRateHz, targetRateHz, firstOutput + n - 1)
        val needLo = first.index - (half - 1)
        val needHi = last.index + half + 1
        ensureWindow(needLo, needHi)

        var o = off
        for (i in 0 until n) {
            var index = startSample + q
            var frac = r.toDouble() / dst + startResidual
            if (frac < 0.0) {
                index -= 1
                frac += 1.0
            } else if (frac >= 1.0) {
                index += 1
                frac -= 1.0
            }
            r += stepR
            q += stepQ
            if (r >= dst) {
                r -= dst
                q++
            }
            if (index < wLo || index >= wHi) {
                for (c in 0 until ch) out[o + c] = 0f
                o += ch
                continue
            }
            val x = frac * PolyphaseKernel.PHASES
            var row = x.toInt()
            var t = (x - row).toFloat()
            if (row >= PolyphaseKernel.PHASES) {
                row = PolyphaseKernel.PHASES - 1
                t = 1f
            }
            val a = row * taps
            val b = a + taps
            val w0 = (index - (half - 1) - winStart).toInt() * ch
            when (ch) {
                1 -> {
                    var sa = 0f
                    var sb = 0f
                    var w = w0
                    if (t == 0f) {
                        for (k in 0 until taps) sa += table[a + k] * win[w++]
                        out[o] = sa
                    } else {
                        for (k in 0 until taps) {
                            val v = win[w++]
                            sa += table[a + k] * v
                            sb += table[b + k] * v
                        }
                        out[o] = sa + t * (sb - sa)
                    }
                }
                2 -> {
                    var al = 0f
                    var ar = 0f
                    var bl = 0f
                    var br = 0f
                    var w = w0
                    if (t == 0f) {
                        for (k in 0 until taps) {
                            val ka = table[a + k]
                            al += ka * win[w]
                            ar += ka * win[w + 1]
                            w += 2
                        }
                        out[o] = al
                        out[o + 1] = ar
                    } else {
                        for (k in 0 until taps) {
                            val ka = table[a + k]
                            val kb = table[b + k]
                            val vl = win[w]
                            val vr = win[w + 1]
                            al += ka * vl
                            ar += ka * vr
                            bl += kb * vl
                            br += kb * vr
                            w += 2
                        }
                        out[o] = al + t * (bl - al)
                        out[o + 1] = ar + t * (br - ar)
                    }
                }
                else -> {
                    for (c in 0 until ch) {
                        var sa = 0f
                        var sb = 0f
                        var w = w0 + c
                        for (k in 0 until taps) {
                            val v = win[w]
                            sa += table[a + k] * v
                            sb += table[b + k] * v
                            w += ch
                        }
                        out[o + c] = if (t == 0f) sa else sa + t * (sb - sa)
                    }
                }
            }
            o += ch
        }
    }

    /** Makes the window cover source frames [needLo, needHi), reusing any overlap. */
    private fun ensureWindow(needLo: Long, needHi: Long) {
        val ch = channels
        val span = needHi - needLo
        check(span <= capFrames) { "window span $span exceeds capacity $capFrames" }
        val winEnd = winStart + winLen
        if (winLen > 0 && needLo >= winStart && needLo <= winEnd) {
            val drop = (needLo - winStart).toInt()
            if (drop > 0) {
                System.arraycopy(win, drop * ch, win, 0, (winLen - drop) * ch)
                winLen -= drop
                winStart = needLo
            }
        } else {
            winStart = needLo
            winLen = 0
        }
        val have = winStart + winLen
        if (needHi > have) fill(have, needHi)
    }

    /** Appends source frames [from, to) at the window's end; outside the trim window they are zero. */
    private fun fill(from: Long, to: Long) {
        val ch = channels
        val n = (to - from).toInt()
        val off = winLen * ch
        val lo = max(from, wLo)
        val hi = min(to, wHi)
        if (lo >= hi) {
            java.util.Arrays.fill(win, off, off + n * ch, 0f)
        } else {
            val head = (lo - from).toInt()
            val mid = (hi - lo).toInt()
            java.util.Arrays.fill(win, off, off + head * ch, 0f)
            source.read(lo, mid, win, off + head * ch)
            java.util.Arrays.fill(win, off + (head + mid) * ch, off + n * ch, 0f)
        }
        winLen += n
    }
}
