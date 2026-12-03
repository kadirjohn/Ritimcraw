package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.audio.AudioTrackOps
import kotlin.math.max
import kotlin.math.min

/**
 * One timeline TRACK's audio state in the mix (WP 4.1, plan D15 / WP 4.3):
 * track gain (dB), mute and solo. Joined to clips by [PlacedClipAudio.trackId].
 *
 * RULES: a track is AUDIBLE iff it is not muted AND (no track is soloed OR this
 * track is soloed). MUTE ALWAYS WINS: a muted track stays silent even when it
 * is also soloed ("solo varken mute'lu şerit sessiz"). A clip whose track is
 * not listed (or has no trackId) is a unity, non-solo track: audible while no
 * track is soloed, silent while one is.
 */
data class TrackAudioState(
    val trackId: String,
    /** Track gain in dBFS, applied after the clip chain, before the sum. */
    val gainDb: Float = 0f,
    val muted: Boolean = false,
    val solo: Boolean = false,
)

/** Optional dither (default OFF, docs/AUDIO_MIXER_CORE.md §Dither). */
enum class DitherMode {
    OFF,

    /**
     * TPDF noise of +-1 LSB of a 16-bit word, added to the FLOAT output
     * before the consumer rounds it to 16 bit ([PcmQuantizer.toPcm16]).
     * Deterministic: the noise is a hash of (seed, absolute sample index,
     * channel), so any block size or seek renders the same values. STUB: not
     * listened to; the AAC path (WP 4.2) consumes float and does not need it.
     */
    TPDF_16,
}

/** What the mixer could NOT render honestly (the runtime twin of [AudioSkip]); never silently guessed. */
class MixDiagnostics {
    /** Clip ids whose source could not be opened (rendered silent). */
    val missingSources: MutableSet<String> = LinkedHashSet()

    /** Clip id -> channel count of a source layout the mixer does not fold (rendered silent). */
    val unsupportedLayouts: MutableMap<String, Int> = LinkedHashMap()

    /** Clip ids whose source reports a rate different from the plan's `sourceRateHz` (rendered silent). */
    val rateMismatches: MutableSet<String> = LinkedHashSet()

    /** Clip ids whose rate pair exceeds [PolyphaseKernel.MAX_DECIMATION] (rendered silent). */
    val unsupportedRates: MutableSet<String> = LinkedHashSet()

    /**
     * WP 4.3: retimed clip ids whose audio cache is not rendered yet — silent for
     * now and retried every block (the preview's "preparing audio"); not a failure.
     */
    val retimePending: MutableSet<String> = LinkedHashSet()

    fun clear() {
        missingSources.clear()
        unsupportedLayouts.clear()
        rateMismatches.clear()
        unsupportedRates.clear()
        retimePending.clear()
    }

    val isClean: Boolean
        get() = missingSources.isEmpty() && unsupportedLayouts.isEmpty() &&
            rateMismatches.isEmpty() && unsupportedRates.isEmpty()
}

/** Float -> 16-bit conversion at the consumer's edge (WP 4.2's legacy path, tests). */
object PcmQuantizer {
    /** Rounds `x * 32768` and clamps to the 16-bit range — the same rule as [AudioMixer.toPcm]. */
    fun toPcm16(src: FloatArray, srcOffset: Int, dst: ShortArray, dstOffset: Int, count: Int) {
        for (i in 0 until count) dst[dstOffset + i] = AudioMixer.toPcm(src[srcOffset + i])
    }
}

/** Deterministic TPDF noise in (-1, 1) from a counter hash (SplitMix64 finalizer). */
object TpdfDither {
    private const val INV_2_24 = 1f / 16777216f
    private val GOLDEN = 0x9E3779B97F4A7C15uL.toLong()
    private val MIX1 = 0xBF58476D1CE4E5B9uL.toLong()
    private val MIX2 = 0x94D049BB133111EBuL.toLong()

    fun noise(seed: Long, sampleIndex: Long, channel: Int): Float {
        var z = seed + (sampleIndex * 2 + channel) * GOLDEN
        z = (z xor (z ushr 30)) * MIX1
        z = (z xor (z ushr 27)) * MIX2
        z = z xor (z ushr 31)
        val u1 = (z ushr 40).toInt() * INV_2_24
        val u2 = ((z ushr 16) and 0xFFFFFFL).toInt() * INV_2_24
        return u1 + u2 - 1f
    }
}

/**
 * THE streaming mix core (WP 4.1, D15, docs/AUDIO_MIXER_CORE.md): renders an
 * [AudioMixPlan] block by block as interleaved STEREO FLOAT32 at the plan's mix
 * rate, from [PcmBlockSource]s read on demand (no whole-PCM in memory).
 * Preview (WP 4.4), export (WP 4.2) and the waveform (WP 4.5) share it, so
 * what you preview is what you export.
 *
 * PER-CLIP CHAIN (each stage a scalar or a matrix, all constants computed once
 * per clip / per [setTracks], none per sample):
 *   source read -> channel fold (5.1/7.1 -> stereo, BS.775) -> band-limited
 *   resample to the mix rate (identity when equal) -> clip gain -> pan (mono:
 *   constant-power; stereo: balance, centre = unity) -> fade in/out
 *   (sample-exact envelope) -> track gain -> track mute/solo gate -> SUM
 * then, once per block: master gain/mute -> look-ahead limiter (optional) ->
 * optional TPDF dither -> final hard clamp to +-1 (the last safety only).
 *
 * POSITIONS: a clip's mix sample `k` reads the source at
 * [AudioPlan.sourcePosition] (the one AUD-06 formula, shared with
 * [AudioPlan.sourceSampleAtMixOffset]); EQUAL RATES copy source samples
 * exactly. Outside the clip's source window `[sourceStartSample,
 * sourceEndSample)` (and the source's own `[0, frameCount)`) the contribution is
 * SILENCE — never wrapped or repeated. Samples before 0 or at/after
 * [AudioMixPlan.totalMixSamples] render silent.
 *
 * LIMITER LATENCY IS COMPENSATED: with a limiter, output frame `i` of
 * `renderBlock(start, n)` IS mix time `start + i` — the mixer pre-rolls the
 * limiter's look-ahead from the plan (frames past the movie's end are silence,
 * so the tail needs no flush). A non-sequential `start` (seek) re-primes.
 *
 * BLOCK INDEPENDENCE: any partition of the same range, in order, yields the
 * same floats bit for bit (resampler and envelope are functions of the absolute
 * index; the limiter/dither state advances identically however frames are
 * grouped). A seek re-primes the limiter's recovery state, so seek + render
 * equals the sequential render only where the limiter is not in release.
 *
 * ALLOCATION: voices (a resampler window per ACTIVE clip) are created when a
 * clip first sounds and dropped when it ends; the per-block path allocates
 * nothing. Pass a [maxBlockFrames] at least as large as the typical request (a
 * larger request is simply chunked). NOT THREAD-SAFE: one render thread; call
 * [setTracks] / [setMaster] from it (or between renders).
 *
 * WP 4.2/4.4 must supply: the `sources` provider (decoder-backed
 * [PcmBlockSource]s, bounded pool, trim/priming handled inside), the transport
 * clock, and the sink.
 */
class StreamingAudioMixer(
    val plan: AudioMixPlan,
    private val sources: (String) -> PcmBlockSource?,
    tracks: List<TrackAudioState> = emptyList(),
    master: MasterAudioState = MasterAudioState(),
    limiter: LimiterConfig? = LimiterConfig(),
    private val dither: DitherMode = DitherMode.OFF,
    private val ditherSeed: Long = 0x5DEECE66DL,
    val maxBlockFrames: Int = 4096,
    /** WP 4.3: a retimed clip's rendered cache ([RetimeAudioCache.lookup]); null = not ready yet. */
    private val retimeSources: (RetimeKey) -> PcmBlockSource? = { null },
) {
    init {
        require(maxBlockFrames > 0) { "maxBlockFrames must be > 0" }
    }

    /** What could not be rendered honestly so far (cleared by [reset]). */
    val diagnostics = MixDiagnostics()

    private val limiter: LookaheadLimiter? = limiter?.let { LookaheadLimiter(plan.mixRateHz, it) }

    /** The limiter's look-ahead in frames (already compensated; informational, 0 without a limiter). */
    val lookaheadFrames: Int get() = this.limiter?.lookaheadFrames ?: 0

    /** Smallest limiter gain since the last [resetLimiterMeter] (1 = never limited). */
    val limiterMinGain: Float get() = this.limiter?.minGain ?: 1f

    fun resetLimiterMeter() {
        this.limiter?.resetMeter()
    }

    private val placed = plan.placed
    private val acc = FloatArray(maxBlockFrames * 2)
    private val discard = FloatArray(maxBlockFrames * 2)

    private val voices = arrayOfNulls<Voice>(placed.size)
    private val failed = BooleanArray(placed.size)
    private val audible = BooleanArray(placed.size)
    private val trackGain = FloatArray(placed.size)

    private var trackStates: Map<String, TrackAudioState> = emptyMap()
    private var masterGain = 1f
    private var primed = false
    private var expectedStart = 0L

    init {
        setTracks(tracks)
        setMaster(master)
    }

    /** Replaces the track states (gain/mute/solo); takes effect from the next block. */
    fun setTracks(tracks: List<TrackAudioState>) {
        trackStates = tracks.associateBy { it.trackId }
        // "Solo active" = ANY track has solo set, muted or not: a muted+soloed track is
        // silent but still silences the non-soloed ones (the usual console rule).
        val anySolo = tracks.any { it.solo }
        for (i in placed.indices) {
            val clip = placed[i]
            val ts = clip.trackId?.let { trackStates[it] }
            val muted = ts?.muted == true
            val solo = ts?.solo == true
            audible[i] = !muted && (!anySolo || solo) && !clip.state.muted
            trackGain[i] = if (ts == null) 1f else AudioPlan.linearGain(ts.gainDb)
            if (!audible[i]) voices[i] = null
        }
    }

    /** Sets the master gain/mute; takes effect from the next block. */
    fun setMaster(master: MasterAudioState) {
        masterGain = if (master.muted) 0f else AudioPlan.linearGain(master.gainDb)
    }

    /** Forgets all voices, the limiter state and the diagnostics (a new session over the same plan). */
    fun reset() {
        java.util.Arrays.fill(voices, null)
        java.util.Arrays.fill(failed, false)
        this.limiter?.reset()
        primed = false
        diagnostics.clear()
    }

    /** Convenience: allocates the result; prefer the buffer overload on a hot path. */
    fun renderBlock(mixStartSample: Long, frames: Int): FloatArray {
        val out = FloatArray(frames * 2)
        renderBlock(mixStartSample, frames, out, 0)
        return out
    }

    /**
     * Renders [frames] stereo frames of mix time `[mixStartSample, +frames)`
     * into [out] from [outOffset] (interleaved L, R floats, nominally -1..1).
     */
    fun renderBlock(mixStartSample: Long, frames: Int, out: FloatArray, outOffset: Int = 0) {
        require(frames >= 0) { "frames must be >= 0" }
        require(outOffset >= 0 && out.size >= outOffset + frames * 2) { "out too small" }
        if (frames == 0) return
        val lim = this.limiter
        val la = lim?.lookaheadFrames ?: 0
        if (lim != null && (!primed || mixStartSample != expectedStart)) prime(lim, la, mixStartSample)

        var done = 0
        while (done < frames) {
            val m = min(maxBlockFrames, frames - done)
            val t = mixStartSample + done
            mixRaw(t + la, m)
            if (masterGain != 1f) {
                for (i in 0 until m * 2) acc[i] *= masterGain
            }
            val o = outOffset + done * 2
            if (lim != null) lim.process(acc, 0, out, o, m) else System.arraycopy(acc, 0, out, o, m * 2)
            finish(out, o, m, t)
            done += m
        }
        if (lim != null) {
            primed = true
            expectedStart = mixStartSample + frames
        }
    }

    /** Resets the limiter and feeds it the look-ahead frames that precede [start] + lookahead. */
    private fun prime(lim: LookaheadLimiter, la: Int, start: Long) {
        lim.reset()
        var done = 0
        while (done < la) {
            val m = min(maxBlockFrames, la - done)
            mixRaw(start + done, m)
            if (masterGain != 1f) {
                for (i in 0 until m * 2) acc[i] *= masterGain
            }
            lim.process(acc, 0, discard, 0, m)
            done += m
        }
        primed = true
    }

    /** Dither + the last-safety hard clamp, in place. */
    private fun finish(out: FloatArray, o: Int, m: Int, startSample: Long) {
        if (dither == DitherMode.TPDF_16) {
            val lsb = 1f / 32768f
            for (f in 0 until m) {
                val idx = startSample + f
                out[o + f * 2] += TpdfDither.noise(ditherSeed, idx, 0) * lsb
                out[o + f * 2 + 1] += TpdfDither.noise(ditherSeed, idx, 1) * lsb
            }
        }
        for (i in o until o + m * 2) {
            val v = out[i]
            if (v > 1f) out[i] = 1f else if (v < -1f) out[i] = -1f
        }
    }

    /** Sums every audible clip's contribution to mix samples `[chunkStart, +m)` into [acc]. */
    private fun mixRaw(chunkStart: Long, m: Int) {
        java.util.Arrays.fill(acc, 0, m * 2, 0f)
        val chunkEnd = chunkStart + m
        val total = plan.totalMixSamples
        for (i in placed.indices) {
            val pl = placed[i].placement
            val lo = max(chunkStart, max(pl.mixStartSample, 0L))
            val hi = min(chunkEnd, min(pl.mixEndSample, total))
            if (lo >= hi || !audible[i] || failed[i]) {
                if (lo >= hi) voices[i] = null // the clip is not sounding here: free its window
                continue
            }
            var v = voices[i]
            if (v == null) {
                v = openVoice(i)
                if (v == null) {
                    // A retimed clip whose cache is still rendering retries next block.
                    if (placed[i].retime == null || placed[i].clipId !in diagnostics.retimePending) failed[i] = true
                    continue
                }
                voices[i] = v
            }
            v.mixInto(acc, chunkStart, lo, hi, trackGain[i])
        }
    }

    private fun openVoice(i: Int): Voice? {
        val clip = placed[i]
        val pl = clip.placement
        val rt = clip.retime
        val src = if (rt != null) retimeSources(rt.key) else sources(clip.sourceId)
        if (src == null) {
            if (rt != null) diagnostics.retimePending.add(clip.clipId)
            else diagnostics.missingSources.add(clip.clipId)
            return null
        }
        if (rt != null) diagnostics.retimePending.remove(clip.clipId)
        if (src.sampleRateHz != pl.sourceRateHz) {
            diagnostics.rateMismatches.add(clip.clipId)
            return null
        }
        val layout = ChannelLayout.ofChannelCount(src.channels)
        if (layout == null) {
            diagnostics.unsupportedLayouts[clip.clipId] = src.channels
            return null
        }
        if (!PolyphaseKernel.supports(src.sampleRateHz, plan.mixRateHz)) {
            diagnostics.unsupportedRates.add(clip.clipId)
            return null
        }
        val work: PcmBlockSource =
            if (AudioChannelMap.stereoDownmix(layout) != null) StereoDownmixSource(src, layout, maxBlockFrames) else src
        val gain = AudioPlan.linearGain(clip.state.gainDb)
        val pan = if (layout == ChannelLayout.MONO) AudioChannelMap.monoPan(clip.state.pan)
        else AudioChannelMap.balance(clip.state.pan)
        val span = pl.mixSampleCount
        val rate = plan.mixRateHz
        // WP 2.4: a transition envelope keeps the user's fades on the clip's own span.
        val fadeRoom = pl.envelope?.coreSpan(span) ?: span
        val fadeIn = min(AudioTrackOps.msToSamples(clip.state.fadeInMs.toDouble(), rate), fadeRoom)
        val fadeOut = min(AudioTrackOps.msToSamples(clip.state.fadeOutMs.toDouble(), rate), fadeRoom)
        val resampler = StreamResampler(
            source = work,
            targetRateHz = rate,
            startSample = pl.sourceStartSample,
            startResidual = pl.sourceStartResidual,
            windowStart = pl.sourceStartSample,
            windowEnd = min(pl.sourceEndSample, src.frameCount),
            maxChunkFrames = maxBlockFrames,
        )
        return Voice(
            resampler = resampler,
            mono = layout == ChannelLayout.MONO,
            gainLeft = gain * pan.left,
            gainRight = gain * pan.right,
            mixStart = pl.mixStartSample,
            span = span,
            fadeInLen = fadeIn,
            fadeOutLen = fadeOut,
            envelope = pl.envelope,
            buffer = FloatArray(maxBlockFrames * (if (layout == ChannelLayout.MONO) 1 else 2)),
        )
    }

    /** One sounding clip: its resampler, constants and scratch (created at first sound). */
    private class Voice(
        val resampler: StreamResampler,
        val mono: Boolean,
        val gainLeft: Float,
        val gainRight: Float,
        val mixStart: Long,
        val span: Long,
        val fadeInLen: Long,
        val fadeOutLen: Long,
        val envelope: GainEnvelope?,
        val buffer: FloatArray,
    ) {
        private val invIn: Float = if (fadeInLen > 0) (1.0 / fadeInLen).toFloat() else 0f
        private val invOut: Float = if (fadeOutLen > 0) (1.0 / fadeOutLen).toFloat() else 0f

        /** Adds mix samples `[lo, hi)` (inside this chunk) to [acc], the chunk starting at [chunkStart]. */
        fun mixInto(acc: FloatArray, chunkStart: Long, lo: Long, hi: Long, trackGain: Float) {
            val n = (hi - lo).toInt()
            val first = lo - mixStart // clip-local offset of the first sample
            resampler.render(first, n, buffer, 0)
            val gl = gainLeft * trackGain
            val gr = gainRight * trackGain
            var d = (lo - chunkStart).toInt() * 2
            for (i in 0 until n) {
                val off = first + i
                // Sample-exact linear fades from the absolute offset (a multiply, not an
                // accumulated ramp: no drift, and block cuts cannot change a bit).
                var e = 1f
                val env = envelope
                if (env == null) {
                    if (off < fadeInLen) e = off * invIn
                    val rem = span - off
                    if (rem < fadeOutLen) e *= rem * invOut
                } else {
                    e = AudioPlan.envelopedFade(fadeInLen, fadeOutLen, span, env, off)
                }
                if (mono) {
                    val x = buffer[i] * e
                    acc[d] += x * gl
                    acc[d + 1] += x * gr
                } else {
                    acc[d] += buffer[i * 2] * e * gl
                    acc[d + 1] += buffer[i * 2 + 1] * e * gr
                }
                d += 2
            }
        }
    }
}
