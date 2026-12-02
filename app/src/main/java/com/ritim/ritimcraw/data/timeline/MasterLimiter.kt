package com.ritim.ritimcraw.data.timeline

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

/** Master limiter settings (docs/AUDIO_MIXER_CORE.md §Limiter). */
data class LimiterConfig(
    /**
     * The ceiling in dBFS. Default -1 dBFS: headroom for the AAC encoder's
     * inter-sample overshoot (WP 4.2 "limiter + headroom"). 0 dBFS is legal.
     */
    val ceilingDb: Float = -1.0f,
    /** Look-ahead in ms: how early the gain starts to come down before a peak. */
    val lookaheadMs: Float = 5.0f,
    /** Release time constant in ms (how fast the gain recovers after a peak). */
    val releaseMs: Float = 60.0f,
) {
    init {
        require(ceilingDb <= 0f) { "ceiling $ceilingDb dB must be <= 0 dBFS" }
        require(lookaheadMs >= 0f) { "lookaheadMs must be >= 0" }
        require(releaseMs > 0f) { "releaseMs must be > 0" }
    }
}

/**
 * A look-ahead peak limiter over interleaved STEREO float frames (WP 4.1, D15;
 * algorithm reference only: core/src/Dynamics.cpp, which is not linked).
 *
 * ALGORITHM, per frame (no pow / exp / sin / cos in the loop; the release
 * coefficient is computed once):
 *  1. `g_req = min(1, ceiling / max(|L|, |R|))` — the gain this very frame needs
 *     (channels are linked, so the stereo image does not shift).
 *  2. `c = min g_req over the last lookahead+1 frames` (monotonic-deque
 *     sliding minimum): the gain must already be low `lookahead` frames BEFORE
 *     the peak it protects.
 *  3. release: `c' = min(c, prev + (1 - prev) * releaseStep)` — attack follows
 *     [c] at once, recovery is a first-order glide (never above [c], so step 4
 *     keeps its guarantee).
 *  4. `s = mean(c' over lookahead+1 frames)` — a moving average turns the hard
 *     steps of (2) into a linear ramp over the look-ahead (no click).
 *  5. the OUTPUT frame is the input delayed by [lookaheadFrames], times `s`.
 *
 * GUARANTEE: the gain applied to frame m averages `c'` over the frames
 * `m .. m + lookahead`, and every one of those minima covers m, so it is
 * `<= g_req[m]`: `|out| <= ceiling` exactly in real arithmetic (float rounding
 * leaves < 1e-6 relative; [StreamingAudioMixer] adds a final hard clamp at
 * full scale as the last safety). Below the ceiling `s == 1.0f` EXACTLY (the
 * running sum only ever adds and removes exact 1.0 values), so a quiet signal
 * passes bit-identically, merely delayed.
 *
 * LATENCY API: the output is DELAYED by [lookaheadFrames]. After construction
 * or [reset] the first [lookaheadFrames] output frames are priming silence;
 * input frame `m` appears as output frame `m + lookaheadFrames`. After the last
 * input call [flush] (repeatedly if the buffer is small) to drain the final
 * [lookaheadFrames] frames: a stream of N input frames yields exactly
 * `N + lookaheadFrames` output frames, of which `[lookaheadFrames, N +
 * lookaheadFrames)` are the processed input. (The mixer hides all of this by
 * pre-rolling; see [StreamingAudioMixer].)
 *
 * Allocation: construction only. Not thread-safe.
 */
class LookaheadLimiter(
    val sampleRateHz: Int,
    val config: LimiterConfig = LimiterConfig(),
) {
    /** Output delay in frames (`round(lookaheadMs * rate / 1000)`). */
    val lookaheadFrames: Int = (config.lookaheadMs * sampleRateHz / 1000f).roundToInt()

    /** The linear ceiling. */
    val ceiling: Float = 10f.pow(config.ceilingDb / 20f)

    private val window = lookaheadFrames + 1
    private val releaseStep: Double = 1.0 - exp(-1.0 / (config.releaseMs / 1000.0 * sampleRateHz))

    // Audio delay line (stereo), `lookaheadFrames` frames deep.
    private val delay = FloatArray(maxOf(lookaheadFrames, 1) * 2)
    private var delayPos = 0

    // Sliding minimum of g_req over the last `window` frames (monotonic deque, ring).
    private val dqValue = FloatArray(window + 1)
    private val dqIndex = LongArray(window + 1)
    private var dqHead = 0
    private var dqCount = 0

    // Moving average of the released minimum over `window` frames.
    private val avgRing = FloatArray(window)
    private var avgPos = 0
    private var avgSum = 0.0

    private var prevGain = 1.0 // Double: a float gain stalls ~1e-4 short of unity (the increment rounds away)
    private var frameNumber = 0L
    private var flushRemaining = 0

    /** Smallest gain applied since the last [resetMeter] (1 = untouched); for diagnostics. */
    var minGain: Float = 1f
        private set

    init {
        require(sampleRateHz > 0) { "rate must be > 0" }
        reset()
    }

    fun resetMeter() {
        minGain = 1f
    }

    /** Clears all state: the next frames are a fresh stream (priming silence first). */
    fun reset() {
        java.util.Arrays.fill(delay, 0f)
        delayPos = 0
        dqHead = 0
        dqCount = 0
        java.util.Arrays.fill(avgRing, 1f)
        avgPos = 0
        avgSum = window.toDouble()
        prevGain = 1.0
        frameNumber = 0L
        flushRemaining = 0
    }

    /**
     * Limits [frames] interleaved stereo frames of [input] into [output]
     * (delayed by [lookaheadFrames]; in-place use, `input === output` with equal
     * offsets, is fine).
     */
    fun process(input: FloatArray, inOffset: Int, output: FloatArray, outOffset: Int, frames: Int) {
        var i = inOffset
        var o = outOffset
        val cap = dqValue.size
        for (f in 0 until frames) {
            val l = input[i]
            val r = input[i + 1]
            // 1. required gain for this frame
            val peak = maxOf(abs(l), abs(r))
            val g = if (peak > ceiling) ceiling / peak else 1f
            // 2. sliding minimum over the last `window` frames
            while (dqCount > 0) {
                val tail = (dqHead + dqCount - 1) % cap
                if (dqValue[tail] >= g) dqCount-- else break
            }
            val put = (dqHead + dqCount) % cap
            dqValue[put] = g
            dqIndex[put] = frameNumber
            dqCount++
            while (dqIndex[dqHead] <= frameNumber - window) {
                dqHead = (dqHead + 1) % cap
                dqCount--
            }
            val c = dqValue[dqHead]
            // 3. release
            // Snap to unity once within 1e-9 so a recovered signal is bit-exact again.
            val rising = if (1.0 - prevGain < 1e-9) 1.0 else prevGain + (1.0 - prevGain) * releaseStep
            val released = if (c < rising) c.toDouble() else rising
            prevGain = released
            val releasedF = released.toFloat()
            // 4. moving average
            avgSum += releasedF.toDouble() - avgRing[avgPos].toDouble()
            avgRing[avgPos] = releasedF
            avgPos = if (avgPos + 1 == window) 0 else avgPos + 1
            if ((frameNumber and 0xFFFFL) == 0L) {
                // Re-sum exactly now and then: the running sum must not drift over hours.
                var exact = 0.0
                for (v in avgRing) exact += v.toDouble()
                avgSum = exact
            }
            val s = (avgSum / window).toFloat()
            if (s < minGain) minGain = s
            // 5. delayed audio times the gain
            if (lookaheadFrames == 0) {
                output[o] = l * s
                output[o + 1] = r * s
            } else {
                val d = delayPos * 2
                val dl = delay[d]
                val dr = delay[d + 1]
                delay[d] = l
                delay[d + 1] = r
                delayPos = if (delayPos + 1 == lookaheadFrames) 0 else delayPos + 1
                output[o] = dl * s
                output[o + 1] = dr * s
            }
            i += 2
            o += 2
            frameNumber++
        }
        if (frames > 0) flushRemaining = lookaheadFrames
    }

    private val silence = FloatArray(2)

    /**
     * Drains the delayed tail by feeding silence: writes up to [maxFrames]
     * frames into [output] and returns how many (at most [lookaheadFrames] in
     * total after the last [process]; 0 once drained).
     */
    fun flush(output: FloatArray, outOffset: Int, maxFrames: Int): Int {
        val n = minOf(maxFrames, flushRemaining)
        val left = flushRemaining - n
        var o = outOffset
        for (f in 0 until n) {
            process(silence, 0, output, o, 1)
            o += 2
        }
        flushRemaining = left // process() re-arms it; flushing must not
        return n
    }
}
