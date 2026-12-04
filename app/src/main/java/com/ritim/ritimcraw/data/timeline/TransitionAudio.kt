package com.ritim.ritimcraw.data.timeline

/**
 * Transition audio (plan F1, WP 2.4): the audio crossfade of every transition
 * with `audioCrossfade = true`, resolved ONCE on the [AudioMixPlan] that both
 * the preview and the export mix consume (`TimelineAudioMix.plan`) — so what you
 * hear in preview is what you export. Pure.
 *
 * A cut transition over the interval `[start, end)` (cut c, [TransitionGeometry]):
 *  - the LEFT clip's audio is extended past its end into its handle up to `end`
 *    and fades OUT over `[start, end)` with `g_out = cos(pi p / 2)`;
 *  - the RIGHT clip's audio is extended before its start into its handle from
 *    `start` and fades IN over `[start, end)` with `g_in = sin(pi p / 2)`;
 *  both with the same linear progress `p` per mix sample, so the summed power
 *  stays 1 across the crossfade. A handle the source does not have reads as
 *  SILENCE (the mixer's source window rule) while the fade still applies. The
 *  envelope multiplies the user's own clip fades ([AudioPlan.envelopedFade]).
 *  The visual easing is NOT applied to audio (an eased equal-power curve would
 *  break the constant-power sum).
 * An edge transition (from / to black) fades its one clip's audio in / out over
 * the interval, without extension.
 *
 * Which audio follows a clip: every placed entry of the clip itself (its own
 * sound, an audio-track clip) or bound to it (its linked audio half), and only
 * when that audio's edge sits on the clip's edge on the mix grid — a split edit
 * (audio running past or short of the picture cut) is the user's own audio edit
 * and is left untouched.
 */
object TransitionAudio {

    /** [plan] with the audio crossfades of [transitions]; the SAME object when none applies. */
    fun apply(
        plan: AudioMixPlan,
        project: TimelineProject,
        transitions: List<TimelineTransition> = project.transitions,
    ): AudioMixPlan {
        if (transitions.none { it.audioCrossfade } || plan.placed.isEmpty()) return plan
        val rate = plan.mixRateHz
        val fps = project.output.rate
        val edits = HashMap<Int, GainEnvelope>()
        fun merge(i: Int, e: GainEnvelope) {
            val o = edits[i] ?: GainEnvelope()
            edits[i] = GainEnvelope(
                fadeInSamples = maxOf(o.fadeInSamples, e.fadeInSamples),
                fadeOutSamples = maxOf(o.fadeOutSamples, e.fadeOutSamples),
                curve = e.curve,
                headSamples = maxOf(o.headSamples, e.headSamples),
                tailSamples = maxOf(o.tailSamples, e.tailSamples),
            )
        }
        for (t in transitions) {
            if (!t.audioCrossfade) continue
            val iv = TransitionGeometry.interval(project, t) ?: continue
            val start = AudioPlan.sampleAt(iv.start.toDouble(), rate, fps)
            val end = AudioPlan.sampleAt(iv.end.toDouble(), rate, fps)
            if (end <= start) continue
            val n = end - start
            t.leftClipId?.let { project.clip(it) }?.let { left ->
                val edge = AudioPlan.sampleAt(left.timelineRange.end, rate, fps)
                for (i in followers(plan, project, left)) {
                    if (plan.placed[i].placement.mixEndSample != edge) continue
                    merge(i, GainEnvelope(fadeOutSamples = n, tailSamples = (end - edge).coerceAtLeast(0L)))
                }
            }
            t.rightClipId?.let { project.clip(it) }?.let { right ->
                val edge = AudioPlan.sampleAt(right.timelineRange.start, rate, fps)
                for (i in followers(plan, project, right)) {
                    if (plan.placed[i].placement.mixStartSample != edge) continue
                    merge(i, GainEnvelope(fadeInSamples = n, headSamples = (edge - start).coerceAtLeast(0L)))
                }
            }
        }
        if (edits.isEmpty()) return plan
        val placed = plan.placed.mapIndexed { i, p ->
            val env = edits[i] ?: return@mapIndexed p
            val rt = p.retime
            if (rt == null) {
                p.copy(placement = extend(p.placement, env))
            } else {
                // WP 4.3: a retimed side renders its handle INTO its cache (the map's edge
                // speeds, D5): a new spec / key, still read with the identity mapping.
                val spec = rt.withHandles(env.headSamples, env.tailSamples)
                p.copy(
                    retime = spec,
                    placement = p.placement.copy(
                        sourceStartSample = 0L,
                        sourceEndSample = spec.totalSamples,
                        mixStartSample = p.placement.mixStartSample - env.headSamples,
                        mixEndSample = p.placement.mixEndSample + env.tailSamples,
                        sourceStartResidual = 0.0,
                        envelope = env,
                    ),
                )
            }
        }
        return plan.copy(placed = placed)
    }

    /**
     * The crossfade's (outgoing, incoming) gains at progress [p]: equal power
     * `(cos(pi p / 2), sin(pi p / 2))`, linear `(1 - p, p)`.
     */
    fun crossfadeGains(p: Double, curve: GainEnvelope.Curve = GainEnvelope.Curve.EQUAL_POWER): Pair<Double, Double> =
        AudioPlan.rampIn(curve, 1.0 - p) to AudioPlan.rampIn(curve, p)

    /**
     * The placed entries whose sound follows [clip]: its own entry or one bound to
     * it. WP 4.3: a retimed side crossfades too — its entry carries a
     * [PlacedClipAudio.retime] spec and the handle is rendered into its cache at
     * the time map's edge speed (see [apply]).
     */
    @Suppress("UNUSED_PARAMETER")
    private fun followers(plan: AudioMixPlan, project: TimelineProject, clip: TimelineClip): List<Int> =
        plan.placed.indices.filter { i ->
            val p = plan.placed[i]
            p.clipId == clip.id || p.boundVideoId == clip.id
        }

    /**
     * [pl] grown by [env]'s head / tail. The head moves the source start by the
     * exact rational `head * sourceRate / mixRate` ([AudioPlan.sourcePosition] at a
     * negative offset), so the clip's own samples read exactly as before; a source
     * start below 0 or an end past the source's length is the missing handle and
     * reads silent.
     */
    private fun extend(pl: AudioPlacement, env: GainEnvelope): AudioPlacement {
        var srcStart = pl.sourceStartSample
        var residual = pl.sourceStartResidual
        if (env.headSamples > 0L) {
            val pos = AudioPlan.sourcePosition(
                pl.sourceStartSample, pl.sourceStartResidual, pl.sourceRateHz, pl.mixRateHz, -env.headSamples,
            )
            srcStart = pos.index
            if (pl.sourceRateHz != pl.mixRateHz) residual = pos.frac
        }
        val srcEnd = if (env.tailSamples <= 0L) pl.sourceEndSample
        else pl.sourceEndSample + Math.floorDiv(env.tailSamples * pl.sourceRateHz + pl.mixRateHz - 1, pl.mixRateHz.toLong()) + 1
        return pl.copy(
            sourceStartSample = srcStart,
            sourceEndSample = srcEnd,
            mixStartSample = pl.mixStartSample - env.headSamples,
            mixEndSample = pl.mixEndSample + env.tailSamples,
            sourceStartResidual = residual,
            envelope = env,
        )
    }
}
