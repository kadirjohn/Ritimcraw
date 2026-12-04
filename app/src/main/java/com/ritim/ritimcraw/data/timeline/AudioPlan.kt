package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.audio.AudioClip
import com.ritim.ritimcraw.data.audio.AudioLinkState
import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.audio.AudioTrackOps
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * The PLACED-PCM reference model for timeline audio (C1, the model half
 * of docs/TIMELINE_AUDIO_PLAN.md): what a placed clip's audio IS on the
 * timeline's sample grid, the per-clip and master audio state, and the
 * exact arithmetic that maps between them. Pure Kotlin, no Android
 * imports — JVM-testable headless (the TimelineOps / AudioTrackOps
 * precedent). Nothing here is wired into playback or export yet; the
 * plan document proposes that wiring and the integrator owns it.
 *
 * OWNERSHIP (the boundary this file keeps): PLACEMENT lives in the
 * timeline core — a placed audio clip is a [TimelineClip] on an AUDIO
 * track, trimmed/split/moved by the SAME frame-grid rules as video
 * (TimelineModel's timebase contract; linked pairs follow via
 * TimelineOps' TL-05 rule). SETTINGS live in data/audio — [AudioClip]
 * rows join by clip id and ride every timeline edit untouched (the
 * PLACEMENT OWNERSHIP BOUNDARY in AudioTrackModel's KDoc). This file
 * adds the MISSING third piece: the sample-grid math that turns a
 * placed TimelineClip + its settings row into the source-sample
 * window, the mix-domain span, and the per-sample mix gains.
 *
 * TIME CONTRACT (reused, not forked): the project frame grid IS the
 * timebase. A grid position g (frames, project rate num/den) is the time
 * g * den / num seconds; in samples at rate R that is round(g * R * den / num)
 * (WP 3.0 — whole rates: den = 1, the old round(g * R / fps)).
 * The conversion goes THROUGH AudioTrackOps.exportStartMs +
 * msToSamples — the AUD-06 single conversion point — never through a
 * private multiply. [AudioPlan.sampleAt] is that composition; the
 * closed form round(g * R / fps) is its algebraic identity (pinned by
 * test), and TimelineExportPlan's video mapping round(pos * sourceFps
 * / projectFps) is its frame-domain twin. PtsTimeline's export pts
 * convention (sample k at k * 1e6 / rate us past the shared origin) is
 * the same clock read in microseconds: one origin, one rate, sample k
 * at time k / rate.
 */
object AudioPlan {

    /**
     * The default project mix rate (the plan doc §2.1): 48000 because
     * the camera's own sources are 48 kHz — the DOMINANT case is
     * passthrough, zero resampling, zero quality loss. It is a
     * PROJECT SETTING, not an assumption: 44.1 kHz sources resample
     * into it by timestamp (AUD-06), and a 44.1-only project can set
     * 44100 and never resample at all. Never DERIVE a time from a
     * sample count using this constant — a source's own rate comes
     * from its AudioClip row / metadata (the AUD-06 rule this default
     * must not quietly violate).
     */
    const val DEFAULT_MIX_RATE_HZ = 48000

    /**
     * THE MAPPING RULE (the plan doc §2.2): a project-grid position
     * [projectFrames] (the timebase — TimelineModel's contract) at
     * sample rate [rateHz] lands on sample round(g * R / fps).
     * Composed THROUGH the AUD-06 single conversion point —
     * exportStartMs (frames -> ms) then msToSamples (ms -> samples,
     * round) — so the future resample mission that slots into those
     * functions is inherited here for free. Monotonic non-decreasing
     * in [projectFrames]; EDGE-NEAREST (round), the audio twin of the
     * video export's frame-nearest mapping.
     */
    fun sampleAt(projectFrames: Double, rateHz: Int, projectFps: Int): Long =
        sampleAt(projectFrames, rateHz, gridRate(projectFps))

    /**
     * WP 3.0: [sampleAt] on the EXACT project rate — g frames are g * den / num
     * seconds, so a 29.97 project's audio never drifts against its video
     * (both read the same rational clock). Whole rates: identical numbers.
     */
    fun sampleAt(projectFrames: Double, rateHz: Int, projectRate: FrameRate): Long {
        require(rateHz > 0) { "rate $rateHz must be > 0 (AUD-06: never assumed)" }
        val ms = AudioTrackOps.exportStartMs(projectFrames, projectRate)
        return AudioTrackOps.msToSamples(ms, rateHz)
    }

    /** An Int fps as a rate; a non-positive one fails loud (never a guessed grid). */
    private fun gridRate(projectFps: Int): FrameRate {
        require(projectFps > 0) { "project fps $projectFps is not a usable timebase" }
        return FrameRate(projectFps)
    }

    /**
     * A placed clip's two windows (the plan doc §2.3): the SOURCE
     * window from sourceRange (which source samples the trims kept)
     * and the MIX span from timelineRange (where they land), both
     * HALF-OPEN, both mapped through [sampleAt] — the same
     * composition, two rates. EDGE-NEAREST: each edge maps
     * independently (round), the span is the difference; at 30 fps
     * both 44.1 kHz and 48 kHz divide the frame exactly (1470 / 1600
     * samples), so no edge ever rounds, at other fps the span is off
     * by at most one sample (honest, documented).
     *
     * The INTENDED window: the consumer clamps to the source's real
     * decoded PCM length (an unknown length is the consumer's gate,
     * the FRAME_COUNT_UNKNOWN twin — this model never guesses bounds).
     * A clip placed before the origin keeps its raw (negative) mix
     * start; intersecting with [0, totalMixSamples) is the consumer's
     * walk rule, the video walk's outStart/outEnd clamp twin.
     */
    fun placementOf(
        clip: TimelineClip,
        sourceRateHz: Int,
        mixRateHz: Int,
        projectFps: Int,
    ): AudioPlacement = placementOf(clip, sourceRateHz, mixRateHz, gridRate(projectFps))

    /** WP 3.0: [placementOf] on the exact project rate. */
    fun placementOf(
        clip: TimelineClip,
        sourceRateHz: Int,
        mixRateHz: Int,
        projectFps: FrameRate,
    ): AudioPlacement = AudioPlacement(
        sourceRateHz = sourceRateHz,
        mixRateHz = mixRateHz,
        sourceStartSample = sampleAt(clip.sourceRange.start, sourceRateHz, projectFps),
        sourceEndSample = sampleAt(clip.sourceRange.end, sourceRateHz, projectFps),
        mixStartSample = sampleAt(clip.timelineRange.start, mixRateHz, projectFps),
        mixEndSample = sampleAt(clip.timelineRange.end, mixRateHz, projectFps),
        sourceStartResidual =
            exactSampleAt(clip.sourceRange.start, sourceRateHz, projectFps) -
                sampleAt(clip.sourceRange.start, sourceRateHz, projectFps),
    )

    /**
     * The UNROUNDED twin of [sampleAt]: the same composition
     * (exportStartMs, then ms * rate / 1000) stopping before the round.
     * `sampleAt == round(exactSampleAt)` (pinned by test). It exists so the
     * sub-sample part of a trimmed source start survives into
     * [sourcePosition] (the streaming mixer's fractional read position), which
     * is how the mixer and [sourceSampleAtMixOffset] stop disagreeing by up
     * to one sample (inventory §7.4 G8).
     */
    fun exactSampleAt(projectFrames: Double, rateHz: Int, projectFps: Int): Double =
        exactSampleAt(projectFrames, rateHz, gridRate(projectFps))

    /** WP 3.0: [exactSampleAt] on the exact project rate. */
    fun exactSampleAt(projectFrames: Double, rateHz: Int, projectRate: FrameRate): Double {
        require(rateHz > 0) { "rate $rateHz must be > 0 (AUD-06: never assumed)" }
        val ms = AudioTrackOps.exportStartMs(projectFrames, projectRate)
        return ms * rateHz / 1000.0
    }

    /**
     * Within a placed clip: mix sample [mixOffset] (clip-local, 0 =
     * the first sample of the span) pulls which SOURCE sample. The
     * clip-local project-frame position is j = offset * fps / mixRate
     * (exact rational); the source sample is
     * sampleAt(sourceRange.start + j) — the same mapping as the window
     * edges, so offset 0 hits [AudioPlacement.sourceStartSample]
     * exactly and the offset stays honest to the trims.
     *
     * EQUAL RATES are the IDENTITY: source rate == mix rate gives
     * sourceStartSample + offset, sample for sample (passthrough, no
     * resampler runs — pinned by test). Unequal rates pull by
     * TIMESTAMP: the source sample at the same real time as the mix
     * sample (the v1 nearest-sample stand-in; the real interpolation
     * kernel is the later AUD-06 mission — the plan doc §2.1 — and it
     * slots in behind this same contract).
     */
    fun sourceSampleAtMixOffset(
        clip: TimelineClip,
        placement: AudioPlacement,
        mixOffset: Long,
        projectFps: Int,
    ): Long = sourceSampleAtMixOffset(clip, placement, mixOffset, gridRate(projectFps))

    /** WP 3.0: [sourceSampleAtMixOffset] on the exact project rate (j = offset * num / (den * mixRate)). */
    fun sourceSampleAtMixOffset(
        clip: TimelineClip,
        placement: AudioPlacement,
        mixOffset: Long,
        projectRate: FrameRate,
    ): Long {
        val j = if (projectRate.den == 1) mixOffset.toDouble() * projectRate.num / placement.mixRateHz
        else mixOffset.toDouble() * projectRate.num / projectRate.den / placement.mixRateHz
        return sampleAt(clip.sourceRange.start + j, placement.sourceRateHz, projectRate)
    }

    /**
     * THE CANONICAL FRACTIONAL READ POSITION (WP 4.1, D15): within a placed
     * clip, mix sample [mixOffset] reads the source at
     *
     *     sourceStartSample + sourceStartResidual + mixOffset * sourceRate / mixRate
     *
     * i.e. exactly the real number [sourceSampleAtMixOffset] ROUNDS
     * (|position - sourceSampleAtMixOffset| <= 0.5, pinned by test): both the
     * AUD-06 timestamp rule, one formula. The offset term is an exact
     * rational (Long arithmetic: quotient + remainder / mixRate, never a
     * Double product of two large numbers), so the position is stable for
     * absolute indices beyond 2^31 and any block cut reproduces it bit for
     * bit. EQUAL RATES are the identity (index = start + offset, fraction 0):
     * the residual is deliberately dropped there, which is what rounding does
     * too, so passthrough stays sample-exact.
     */
    fun sourcePositionAtMixOffset(placement: AudioPlacement, mixOffset: Long): SourcePosition =
        sourcePosition(
            placement.sourceStartSample,
            placement.sourceStartResidual,
            placement.sourceRateHz,
            placement.mixRateHz,
            mixOffset,
        )

    /** [sourcePositionAtMixOffset] on raw numbers (the legacy mixer passes the SOURCE's own rate). */
    fun sourcePosition(
        sourceStartSample: Long,
        sourceStartResidual: Double,
        sourceRateHz: Int,
        mixRateHz: Int,
        mixOffset: Long,
    ): SourcePosition {
        require(sourceRateHz > 0 && mixRateHz > 0) { "rates must be > 0 (AUD-06)" }
        if (sourceRateHz == mixRateHz) {
            return SourcePosition(Math.addExact(sourceStartSample, mixOffset), 0.0)
        }
        val num = Math.multiplyExact(mixOffset, sourceRateHz.toLong())
        val q = Math.floorDiv(num, mixRateHz.toLong())
        val r = Math.floorMod(num, mixRateHz.toLong())
        var index = Math.addExact(sourceStartSample, q)
        var frac = r.toDouble() / mixRateHz + sourceStartResidual
        if (frac < 0.0) {
            index -= 1
            frac += 1.0
        } else if (frac >= 1.0) {
            index += 1
            frac -= 1.0
        }
        return SourcePosition(index, frac)
    }

    /**
     * The CONSTANT-POWER pan law (the plan doc §3.2 — the choice and
     * the rejected alternatives): pan -1..1 maps to the angle
     * (pan + 1) * pi / 4; left = cos, right = sin. Center is
     * sqrt(2)/2 per channel (-3.01 dB) with UNITY POWER SUM
     * (left^2 + right^2 = 1 at EVERY pan — the perceived loudness
     * stays constant as the knob sweeps); full left / right hands one
     * channel 1.0 and the other 0.
     */
    fun panGains(pan: Float): StereoSample {
        require(pan in -1.0f..1.0f) { "pan $pan outside -1..1" }
        val angle = (pan + 1.0) * (PI / 4.0)
        return StereoSample(cos(angle).toFloat(), sin(angle).toFloat())
    }

    /** dBFS -> linear amplitude (the gain step of the render contract). */
    fun linearGain(db: Float): Float = 10f.pow(db / 20f)

    /**
     * The fade envelope at [mixOffset] (the plan doc §3.3): linear
     * ramps, STORED INTENT clamped to the placed span — a fade longer
     * than the clip fades across the whole clip, and trim never
     * rewrites the stored value (the AudioClip rule). ENDPOINTS: the
     * in-ramp is 0 at offset 0 and exactly 1 at the fade length; the
     * out-ramp is 1 until (end - fadeOut) and reaches 0 AT the end
     * edge — the last real sample keeps 1/fadeOutSamples, the curve
     * is continuous to zero at the exclusive end. The two envelopes
     * MULTIPLY where they overlap (each is an amplitude scalar).
     */
    fun fadeGain(state: ClipAudioState, placement: AudioPlacement, mixOffset: Long): Float {
        val span = placement.mixSampleCount
        if (span <= 0L) return 1f
        val env = placement.envelope
        if (env != null) {
            val core = env.coreSpan(span)
            return envelopedFade(
                minOf(AudioTrackOps.msToSamples(state.fadeInMs.toDouble(), placement.mixRateHz), core),
                minOf(AudioTrackOps.msToSamples(state.fadeOutMs.toDouble(), placement.mixRateHz), core),
                span,
                env,
                mixOffset,
            )
        }
        val fadeIn = minOf(
            AudioTrackOps.msToSamples(state.fadeInMs.toDouble(), placement.mixRateHz),
            span,
        )
        val fadeOut = minOf(
            AudioTrackOps.msToSamples(state.fadeOutMs.toDouble(), placement.mixRateHz),
            span,
        )
        val into = if (fadeIn <= 0L) 1f
        else (mixOffset.toDouble() / fadeIn).coerceIn(0.0, 1.0).toFloat()
        val outOf = if (fadeOut <= 0L) 1f
        else ((span - mixOffset).toDouble() / fadeOut).coerceIn(0.0, 1.0).toFloat()
        return into * outOf
    }

    /**
     * WP 2.4: the fade of a placement that carries a transition [env] — the ONE
     * formula the reference model ([fadeGain]) and [StreamingAudioMixer] share.
     * The user's linear fades ([fadeInLen] / [fadeOutLen], already clamped to the
     * core span) keep their place on the clip's OWN span (the placement minus the
     * transition's head / tail extension, so a crossfade never moves them) and the
     * envelope MULTIPLIES them: a user fade-out that reaches 0 at the cut keeps
     * the extended tail silent.
     */
    fun envelopedFade(fadeInLen: Long, fadeOutLen: Long, span: Long, env: GainEnvelope, mixOffset: Long): Float {
        val core = env.coreSpan(span)
        val c = mixOffset - env.headSamples
        val into = if (fadeInLen <= 0L) 1.0 else (c.toDouble() / fadeInLen).coerceIn(0.0, 1.0)
        val outOf = if (fadeOutLen <= 0L) 1.0 else ((core - c).toDouble() / fadeOutLen).coerceIn(0.0, 1.0)
        return (into * outOf * envelopeGain(env, span, mixOffset)).toFloat()
    }

    /**
     * The transition envelope alone at [mixOffset] of a [span]-sample placement:
     * fade-in progress `p = offset / fadeIn` (0 at the first sample, the linear
     * fade's endpoint rule), fade-out progress `p = 1 - (span - offset) / fadeOut`
     * (reaching 1 at the exclusive end). Gains per [GainEnvelope.Curve]: equal
     * power `g_in = sin(pi p / 2)`, `g_out = cos(pi p / 2)`; linear `p`, `1 - p`.
     */
    fun envelopeGain(env: GainEnvelope, span: Long, mixOffset: Long): Double {
        var g = 1.0
        if (env.fadeInSamples > 0L && mixOffset < env.fadeInSamples) {
            g *= rampIn(env.curve, mixOffset.toDouble() / env.fadeInSamples)
        }
        val rem = span - mixOffset
        if (env.fadeOutSamples > 0L && rem < env.fadeOutSamples) {
            // g_out(p) with p = 1 - rem / n: cos(pi p / 2) == sin(pi (1 - p) / 2).
            g *= rampIn(env.curve, rem.toDouble() / env.fadeOutSamples)
        }
        return g
    }

    /** The incoming gain at progress [p] (clamped to 0..1); the outgoing gain is `rampIn(1 - p)`. */
    fun rampIn(curve: GainEnvelope.Curve, p: Double): Double {
        val t = p.coerceIn(0.0, 1.0)
        return when (curve) {
            GainEnvelope.Curve.EQUAL_POWER -> sin(t * (PI / 2.0))
            GainEnvelope.Curve.LINEAR -> t
        }
    }

    /**
     * The per-clip stereo gain at one mix offset — the render
     * contract's per-clip chain, gain -> pan -> fade (all amplitude
     * scalars; the ORDER is the contract's, the product commutes).
     * Mute short-circuits to silence. This is the multiplier the
     * consumer applies to the pulled source sample pair.
     */
    fun clipGains(
        state: ClipAudioState,
        placement: AudioPlacement,
        mixOffset: Long,
    ): StereoSample {
        if (state.muted) return StereoSample(0f, 0f)
        val g = linearGain(state.gainDb)
        val p = panGains(state.pan)
        val f = fadeGain(state, placement, mixOffset)
        return StereoSample(g * p.left * f, g * p.right * f)
    }

    /**
     * The saturation rule (the plan doc §3.3): HARD CLIP at full
     * scale — a summed sample beyond +/-1.0 clamps, it never wraps and
     * no soft limiter runs (v1; AUD-07's loudness measurement is the
     * later mission). The consumer counts clamped samples (AUD-07's
     * clipping measurement) by comparing against the pre-saturation
     * [mixSum] value.
     */
    fun saturate(x: Float): Float = x.coerceIn(-1.0f, 1.0f)

    /**
     * The mix sum + master (the render contract's tail): sum every
     * contribution's channels, apply the master gain, return the
     * UNSATURATED pair — the caller saturates ([saturate]) and can
     * measure clipping against this value. Master mute short-circuits
     * to silence. Summed in double, narrowed once: a long mix's
     * accumulation stays honest.
     */
    fun mixSum(contributions: List<StereoSample>, master: MasterAudioState): StereoSample {
        if (master.muted) return StereoSample(0f, 0f)
        var left = 0.0
        var right = 0.0
        for (c in contributions) {
            left += c.left
            right += c.right
        }
        val m = linearGain(master.gainDb).toDouble()
        return StereoSample((left * m).toFloat(), (right * m).toFloat())
    }

    /**
     * The video clip this audio clip is BOUND to (some video clip's
     * linkedAudioId points here), or null when INDEPENDENT. The link
     * is BY ID, never position: move either half and the join survives
     * — QA-13's "bağlı sesin kesilip taşındığı" case (the plan doc
     * §4.2). Scans the project's clips; the mix plan calls it once per
     * placed clip.
     */
    fun boundVideoOf(project: TimelineProject, audioClipId: String): TimelineClip? =
        project.clips.firstOrNull { it.linkedAudioId == audioClipId }

    /** True when no video clip binds this audio clip (the independent shape). */
    fun isIndependent(project: TimelineProject, audioClipId: String): Boolean =
        boundVideoOf(project, audioClipId) == null

    /**
     * The clip-extras key under which the legacy migration keeps a cleared
     * dangling `linkedAudioId` (the same literal as LegacyTimelineMigration's
     * DROPPED_LINK_KEY). Its presence means the clip HAD an audio half.
     */
    const val DROPPED_LINK_EXTRA = "droppedLinkedAudioId"

    /**
     * WP 4.3 "Sesi ayır": the clip-extras key a VIDEO clip carries after its audio
     * half was detached (value = the detached audio clip's id). The audio clip lives
     * on as an independent clip; this marker keeps the video's OWN sound silent —
     * never double audio, in preview AND export (the shared [playsOwnAudio] rule).
     * Kept in extras (D17: written back verbatim, so it survives save/load), and
     * copied by split/duplicate (a piece of a detached clip is detached too).
     */
    const val DETACHED_AUDIO_EXTRA = "detachedAudioId"

    /**
     * THE OWN-AUDIO RULE (WP 4.8, the pre-refresh "ses ekli" behavior): true
     * when [clip] — a VIDEO-kind clip with a source on a VIDEO track — has NO
     * audio half and never had one, so its source's own sound plays with it:
     *  - `linkedAudioId == null` (a set link means the pair's AUDIO clip is the
     *    sound — never both, no double audio; a DANGLING link means the half was
     *    deleted on purpose — a deleted sound never resurrects);
     *  - no [DROPPED_LINK_EXTRA] (the migration's record of such a deleted half);
     *  - no [DETACHED_AUDIO_EXTRA] (WP 4.3: its sound was detached into an
     *    independent audio clip — that clip is the sound now);
     *  - not a still ([ClipKind.IMAGE]) or text clip.
     * The link-state gate (ATTACHED only) and the honest rate lookup still apply
     * in [mixPlan], exactly as for an audio clip.
     */
    fun playsOwnAudio(project: TimelineProject, clip: TimelineClip): Boolean =
        clip.kind == ClipKind.VIDEO &&
            clip.sourceId != null &&
            clip.linkedAudioId == null &&
            !clip.extras.containsKey(DROPPED_LINK_EXTRA) &&
            !clip.extras.containsKey(DETACHED_AUDIO_EXTRA) &&
            project.tracks.firstOrNull { it.id == clip.trackId }?.kind == TrackKind.VIDEO

    /**
     * The mix plan for [project]'s AUDIO tracks (the plan doc §5.3's
     * recipe): every AUDIO-track clip in timeline order — bound and
     * independent place IDENTICALLY (boundness is the join fact
     * [PlacedClipAudio.boundVideoId], not a placement rule). HONESTY
     * GATES (never guess): a clip with no source id is skipped
     * SOURCE_MISSING; a source whose rate the lookup cannot answer is
     * skipped RATE_UNKNOWN — NEVER a 48000 substitution (AUD-06). A
     * skipped clip's span renders SILENT (the audio twin of a black
     * skip span); a clip whose window rounds EMPTY contributes
     * nothing (no entry, no skip — the zero-duration rule's twin).
     *
     * [AudioMixPlan.totalMixSamples] is ceil(resolveLength) mapped
     * through [sampleAt] — the TL-17 resolver is the length
     * authority, so an audio tail beyond the last video frame runs
     * the movie to its resolved end (QA-12's "ses sonuna kadar
     * sürer": the sound lasts to its own end).
     *
     * @param states the per-clip settings by clip id — the join into
     *   data/audio (an absent row is UNITY;
     *   ClipAudioState.of(AudioProject.clip(id)) is the wired form).
     * @param sourceRateHz the honest rate lookup: the source's REAL
     *   rate or null when unknown — a null skips the clip, never a
     *   guess (the fpsMeasured twin).
     * @param linkState the AUD-02 link-state gate (TIMELINE_AUDIO_PLAN
     *   §4.2 / §6.3 item 3, landed 2026-11-23): the source's ORIGINAL
     *   audio link state by sourceId. Only ATTACHED places; DETACHED and
     *   REMOVED skip LINK_NOT_ATTACHED (silent in preview AND export —
     *   "kaldırılmış ses tekrar oluşmaz", QA-13), and LINKED_EDITED
     *   skips too: the edited recording replaces the original, and this
     *   plan has no edited-recording source to place (never the original
     *   as a stand-in). Default = every source ATTACHED (the pre-gate
     *   behavior, byte-identical plans for unmanaged projects).
     * @param videoOwnAudio WP 4.8: also place the OWN sound of every video
     *   clip that [playsOwnAudio] (no audio half). Such a clip places exactly
     *   like an audio clip (its range, source offset, the same link gate and
     *   rate lookup), with `boundVideoId` = its own id and its VIDEO track as
     *   `trackId`. A video source without a readable audio track simply has no
     *   sound: no entry and NO skip (nothing was asked for — not a warning).
     *   Default false = the pre-4.8 plan (audio-track clips only); the shared
     *   recipe (TimelineAudioMix) passes true for preview AND export.
     */
    fun mixPlan(
        project: TimelineProject,
        states: (String) -> ClipAudioState,
        sourceRateHz: (String) -> Int?,
        mixRateHz: Int = DEFAULT_MIX_RATE_HZ,
        linkState: (String) -> AudioLinkState = { AudioLinkState.ATTACHED },
        videoOwnAudio: Boolean = false,
        sourceChannels: (String) -> Int? = { null },
    ): AudioMixPlan {
        require(mixRateHz > 0) { "mix rate $mixRateHz must be > 0" }
        require(project.output.fps > 0) { "project fps ${project.output.fps} is not a usable timebase" }
        // WP 3.0: the exact rate (29.97 = 30000/1001), the video's own clock.
        val fps = project.output.rate
        val audioTrackIds = project.tracks
            .filter { it.kind == TrackKind.AUDIO }
            .map { it.id }
            .toSet()
        val totalMixSamples =
            sampleAt(ceil(TimelineOps.resolveLength(project)), mixRateHz, fps)

        val placed = ArrayList<PlacedClipAudio>()
        val skips = ArrayList<AudioSkip>()
        // Stable sort: the audio-track clips keep their pre-4.8 relative order.
        for (clip in project.clips
            .filter { it.trackId in audioTrackIds || (videoOwnAudio && playsOwnAudio(project, it)) }
            .sortedBy { it.timelineRange.start }) {
            if (clip.trackId !in audioTrackIds) {
                // A video clip's own sound (WP 4.8): gate + rate, silent on any "no".
                val vsid = clip.sourceId ?: continue
                if (linkState(vsid) != AudioLinkState.ATTACHED) continue
                val vrate = sourceRateHz(vsid)?.takeIf { it > 0 } ?: continue
                val vmap = ClipTimeMapWire.decode(clip.timeMap)
                if (vmap != null) {
                    retimedEntry(clip, vsid, vmap, mixRateHz, fps, sourceChannels(vsid), skips)?.let { (pl, spec) ->
                        placed.add(PlacedClipAudio(clip.id, vsid, clip.id, pl, states(clip.id), clip.trackId, spec))
                    }
                    continue
                }
                val vpl = placementOf(clip, vrate, mixRateHz, fps)
                if (vpl.mixSampleCount <= 0L || vpl.sourceSampleCount <= 0L) continue
                placed.add(
                    PlacedClipAudio(
                        clipId = clip.id,
                        sourceId = vsid,
                        boundVideoId = clip.id,
                        placement = vpl,
                        state = states(clip.id),
                        trackId = clip.trackId,
                    ),
                )
                continue
            }
            val sid = clip.sourceId
            if (sid == null) {
                skips.add(AudioSkip(clip.id, null, AudioSkip.Reason.SOURCE_MISSING))
                continue
            }
            if (linkState(sid) != AudioLinkState.ATTACHED) {
                skips.add(AudioSkip(clip.id, sid, AudioSkip.Reason.LINK_NOT_ATTACHED))
                continue
            }
            val rate = sourceRateHz(sid)
            if (rate == null || rate <= 0) {
                skips.add(AudioSkip(clip.id, sid, AudioSkip.Reason.RATE_UNKNOWN))
                continue
            }
            val map = ClipTimeMapWire.decode(clip.timeMap)
            if (map != null) {
                // WP 4.3: a retimed clip plays its rendered cache (identity mapping).
                retimedEntry(clip, sid, map, mixRateHz, fps, sourceChannels(sid), skips)?.let { (pl, spec) ->
                    placed.add(
                        PlacedClipAudio(clip.id, sid, boundVideoOf(project, clip.id)?.id, pl, states(clip.id), clip.trackId, spec),
                    )
                }
                continue
            }
            val placement = placementOf(clip, rate, mixRateHz, fps)
            if (placement.mixSampleCount <= 0L || placement.sourceSampleCount <= 0L) {
                continue // rounds empty: contributes nothing, honestly
            }
            placed.add(
                PlacedClipAudio(
                    clipId = clip.id,
                    sourceId = sid,
                    boundVideoId = boundVideoOf(project, clip.id)?.id,
                    placement = placement,
                    state = states(clip.id),
                    trackId = clip.trackId,
                ),
            )
        }
        return AudioMixPlan(mixRateHz, totalMixSamples, placed, skips)
    }

    /**
     * WP 4.3: the placement of a RETIMED clip (a readable time map): its sound is
     * the rendered retime cache ([RetimeAudio], D6), read with the IDENTITY mapping —
     * source rate = mix rate, cache sample i = clip-local mix sample i, so the
     * window is `[0, N_total)`. MUTE (the user's choice) and a PRESERVE_PITCH speed
     * outside 0.25x..4x (the D6 fallback, said in the warnings) place nothing and
     * record the honest skip. Clips without a time map never come here.
     */
    private fun retimedEntry(
        clip: TimelineClip,
        sourceId: String,
        map: ClipTimeMap,
        mixRateHz: Int,
        fps: FrameRate,
        channels: Int?,
        skips: MutableList<AudioSkip>,
    ): Pair<AudioPlacement, RetimeSpec>? {
        when {
            map.audio == AudioRetime.MUTE -> {
                skips.add(AudioSkip(clip.id, sourceId, AudioSkip.Reason.RETIME_MUTED))
                return null
            }
            RetimeAudio.algoFor(map) == RetimeAudio.ALGO_MUTE -> {
                skips.add(AudioSkip(clip.id, sourceId, AudioSkip.Reason.RETIME_SPEED_UNSUPPORTED))
                return null
            }
        }
        val spec = RetimeAudio.spec(clip, sourceId, map, fps, mixRateHz, channels ?: 2)
        val placement = AudioPlacement(
            sourceRateHz = mixRateHz,
            mixRateHz = mixRateHz,
            sourceStartSample = 0L,
            sourceEndSample = spec.totalSamples,
            mixStartSample = sampleAt(clip.timelineRange.start, mixRateHz, fps),
            mixEndSample = sampleAt(clip.timelineRange.end, mixRateHz, fps),
        )
        if (placement.mixSampleCount <= 0L || spec.totalSamples <= 0L) return null
        return placement to spec
    }

    /**
     * The WIRED form of [mixPlan]: the per-clip states and the link gate
     * both read the persisted [audio] project (ClipAudioState.of on its
     * rows, AudioProject.link for the gate) — the one join a preview
     * mixer and the export mix pass must share so what you preview is
     * what you export. The master state is [MasterAudioState.of].
     */
    fun mixPlan(
        project: TimelineProject,
        audio: AudioProject,
        sourceRateHz: (String) -> Int?,
        mixRateHz: Int = DEFAULT_MIX_RATE_HZ,
        videoOwnAudio: Boolean = false,
        sourceChannels: (String) -> Int? = { null },
    ): AudioMixPlan = mixPlan(
        project = project,
        states = { id -> ClipAudioState.of(audio.clip(id)) },
        sourceRateHz = sourceRateHz,
        mixRateHz = mixRateHz,
        linkState = { sid -> audio.link(sid).state },
        videoOwnAudio = videoOwnAudio,
        sourceChannels = sourceChannels,
    )
}

/**
 * One stereo sample pair in the NORMALIZED float domain: -1.0..1.0 is
 * the full-scale span. The mix sums these; [AudioPlan.saturate] clamps
 * the result back into the span (the render contract's saturation
 * rule). The consumer converts to PCM shorts at the edge.
 */
data class StereoSample(val left: Float, val right: Float)

/**
 * The per-clip audio state the mix renders (the reference shape of
 * AUD-07's "klip gain, stereo pan, track mute"): gain dBFS, pan -1..1,
 * mute, and the stored-intent fades. All five mirror
 * [com.ritim.ritimcraw.data.audio.AudioClip]'s persisted fields (pan/mute
 * landed on the row 2026-11-23 — the plan doc §3.1 / §6.3 item 4).
 */
data class ClipAudioState(
    /** Gain in dBFS. 0 = unity; positive boosts, negative attenuates. */
    val gainDb: Float = 0f,
    /**
     * Stereo pan, -1 (full left) .. 0 (center) .. +1 (full right),
     * rendered by the CONSTANT-POWER law ([AudioPlan.panGains]):
     * center = -3.01 dB per channel, unity POWER — the loudness stays
     * constant as the knob sweeps (the plan doc §3.2 states the law
     * and the rejected alternatives).
     */
    val pan: Float = 0f,
    /** Mute: the clip contributes silence (both channels' gain 0). */
    val muted: Boolean = false,
    /** Fade-in duration in ms. 0 = none. STORED INTENT: clamped at render. */
    val fadeInMs: Int = 0,
    /** Fade-out duration in ms. 0 = none. Same stored-intent rule. */
    val fadeOutMs: Int = 0,
) {
    init {
        require(pan in -1.0f..1.0f) { "pan $pan outside -1..1" }
        require(fadeInMs >= 0) { "fadeInMs must be >= 0" }
        require(fadeOutMs >= 0) { "fadeOutMs must be >= 0" }
    }

    companion object {

        /** Unity: no gain, center, unmuted, no fades (the absent-row default). */
        val UNITY = ClipAudioState()

        /**
         * The persisted [row] -> the reference state. An ABSENT row is
         * UNITY (AudioProject's absent-row rule); pan/muted ride the row
         * (pre-field rows load as center/unmuted in AudioStore).
         */
        fun of(row: AudioClip?): ClipAudioState =
            if (row == null) UNITY else ClipAudioState(
                gainDb = row.gainDb,
                pan = row.pan,
                muted = row.muted,
                fadeInMs = row.fadeInMs,
                fadeOutMs = row.fadeOutMs,
            )
    }
}

/**
 * The master mix state (AUD-07's master dBFS): applied AFTER the sum,
 * BEFORE saturation (the render contract, the plan doc §3.4).
 * Proposed to live on AudioProject, persisted omit-when-default —
 * AudioStore's fadeInMs/fadeOutMs precedent.
 */
data class MasterAudioState(
    /** Master gain in dBFS. 0 = unity. */
    val gainDb: Float = 0f,
    /** Master mute: the whole mix renders silence. */
    val muted: Boolean = false,
) {
    companion object {
        /** The persisted master fields of [project] (AudioProject, 2026-11-23). */
        fun of(project: AudioProject): MasterAudioState =
            MasterAudioState(gainDb = project.masterGainDb, muted = project.masterMuted)
    }
}

/**
 * A placed clip's audio mapped onto the two grids: the SOURCE-domain
 * window (at the source's own rate) and the MIX-domain span (at the
 * project mix rate). Both HALF-OPEN [start, end) — the sample-grid twin
 * of FrameRange. Built by [AudioPlan.placementOf]; see its KDoc for
 * the edge-nearest and consumer-clamp rules.
 */
data class AudioPlacement(
    /** The source's own sample rate (its AudioClip row / metadata — never assumed). */
    val sourceRateHz: Int,
    /** The project mix rate (the setting whose default is 48000). */
    val mixRateHz: Int,
    /** First source sample used (inclusive), at [sourceRateHz]. */
    val sourceStartSample: Long,
    /** End of the source window (EXCLUSIVE), at [sourceRateHz]. */
    val sourceEndSample: Long,
    /** First mix sample (inclusive), ABSOLUTE on the project mix grid. */
    val mixStartSample: Long,
    /** End of the mix span (EXCLUSIVE), absolute. */
    val mixEndSample: Long,
    /**
     * The sub-sample part dropped when [sourceStartSample] was rounded
     * (exact start minus rounded start, within +-0.5; 0 for hand-built
     * placements). Only unequal-rate reads use it ([AudioPlan.sourcePosition]).
     */
    val sourceStartResidual: Double = 0.0,
    /**
     * WP 2.4: the transition audio envelope ([TransitionAudio]); null = none
     * (every project without an audio crossfade — the mix is byte-identical).
     */
    val envelope: GainEnvelope? = null,
) {
    val sourceSampleCount: Long get() = sourceEndSample - sourceStartSample
    val mixSampleCount: Long get() = mixEndSample - mixStartSample
}

/**
 * WP 2.4: a transition's gain envelope on one [AudioPlacement], in mix samples
 * of the (already extended) placement span. [fadeInSamples] ramp in from the
 * span's first sample, [fadeOutSamples] ramp out to its exclusive end.
 * [headSamples] / [tailSamples] are how far [TransitionAudio] extended the span
 * into the clip's audio handle before its start / past its end; the user's own
 * fades stay on the span between them ([AudioPlan.envelopedFade]).
 */
data class GainEnvelope(
    val fadeInSamples: Long = 0L,
    val fadeOutSamples: Long = 0L,
    val curve: Curve = Curve.EQUAL_POWER,
    val headSamples: Long = 0L,
    val tailSamples: Long = 0L,
) {
    init {
        require(fadeInSamples >= 0L && fadeOutSamples >= 0L) { "fade lengths must be >= 0" }
        require(headSamples >= 0L && tailSamples >= 0L) { "extensions must be >= 0" }
    }

    /** The clip's own span inside a [span]-sample extended placement. */
    fun coreSpan(span: Long): Long = (span - headSamples - tailSamples).coerceAtLeast(0L)

    enum class Curve { EQUAL_POWER, LINEAR }
}

/**
 * One clip the mix plan placed: the placement plus the joined state.
 * boundVideoId is the JOIN FACT, not a placement rule — bound and
 * independent audio clips place IDENTICALLY (the walk's uniformity);
 * null = independent (no video clip's linkedAudioId points here).
 */
data class PlacedClipAudio(
    /** The audio TimelineClip's stable id (the join key everywhere). */
    val clipId: String,
    /** The MediaSource the audio came from (the timeline clip's sourceId). */
    val sourceId: String,
    /** The bound video clip's id, or null when independent. */
    val boundVideoId: String?,
    val placement: AudioPlacement,
    val state: ClipAudioState,
    /**
     * The timeline track this clip sits on — the join key for
     * [TrackAudioState] (track gain / mute / solo, WP 4.1). Null for
     * hand-built plans; such a clip follows the default track state.
     */
    val trackId: String? = null,
    /**
     * WP 4.3: set on a RETIMED clip — its sound is the retime cache of this spec
     * (the mixer reads `RetimeAudioCache.lookup(retime.key)`, not [sourceId]);
     * [placement] is then the identity window `[0, N_total)` at the mix rate.
     * Null for every clip without a time map (the mix is byte-identical).
     */
    val retime: RetimeSpec? = null,
)

/** A clip the mix plan refused to guess about (the honesty gates). */
data class AudioSkip(
    /** The timeline clip's stable id. */
    val clipId: String,
    /** The clip's source id, or null for a clip with no source. */
    val sourceId: String?,
    val reason: Reason,
) {
    enum class Reason {
        /** The clip has no source id — nothing to decode. */
        SOURCE_MISSING,

        /**
         * The source's sample rate is UNKNOWN — the plan NEVER assumes
         * 48000 (AUD-06); the clip is skipped and its span renders
         * SILENT (the audio twin of a black skip span).
         */
        RATE_UNKNOWN,

        /**
         * The source's original audio is not ATTACHED (DETACHED, REMOVED
         * or LINKED_EDITED — AUD-02): the clip renders SILENT; a removed
         * audio never resurrects in the mix (QA-13).
         */
        LINK_NOT_ATTACHED,

        /** WP 4.3: a retimed clip whose audio mode is MUTE (the user's choice): silent, no cache. */
        RETIME_MUTED,

        /**
         * WP 4.3 (D6): a PRESERVE_PITCH retimed clip with a speed outside 0.25x..4x:
         * pitch-kept stretching is not offered there, the clip falls back to MUTE and
         * the warnings say so.
         */
        RETIME_SPEED_UNSUPPORTED,
    }
}

/**
 * The whole project's audio side in mix-domain terms: every placed
 * AUDIO-track clip (bound and independent, in timeline order) plus the
 * honest skips. The mix pass's recipe — the audio twin of
 * TimelineExportPlan: the consumer walks [totalMixSamples] of the mix
 * grid, and for each placed clip pulls source samples per
 * [AudioPlan.sourceSampleAtMixOffset], applies [AudioPlan.clipGains],
 * sums ([AudioPlan.mixSum]), saturates ([AudioPlan.saturate]).
 */
data class AudioMixPlan(
    /** The project mix rate — one grid for preview AND export (the plan doc §2.1). */
    val mixRateHz: Int,
    /** The movie's audio length: ceil(resolveLength) mapped to mix samples. */
    val totalMixSamples: Long,
    /** The placed clips, in timeline order. */
    val placed: List<PlacedClipAudio>,
    /** Clips skipped with the honest reason each (their spans render silent). */
    val skips: List<AudioSkip>,
)

/**
 * A fractional source position split into a whole sample [index] (Long: no
 * Int overflow at any realistic length) and a fraction [frac] in [0, 1). The
 * split keeps the sub-sample part at full Double precision however large the
 * index is (a single Double would lose bits past ~2^40 samples).
 */
data class SourcePosition(val index: Long, val frac: Double) {
    /** index + frac as one Double (display / small-range comparisons only). */
    fun toDouble(): Double = index + frac
}
