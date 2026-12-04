package com.ritim.ritimcraw.ui.timeline.playback

import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.timeline.AudioMixPlan
import com.ritim.ritimcraw.data.timeline.PcmBlockSource
import com.ritim.ritimcraw.data.timeline.RetimeAudioCache
import com.ritim.ritimcraw.data.timeline.StreamingAudioMixer
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.export.AudioTrackInfo
import com.ritim.ritimcraw.export.PcmSourcePool
import com.ritim.ritimcraw.export.TimelineAudioMix
import kotlinx.coroutines.Job

/** What the preview mixes: the COMMITTED project + the persisted audio project (links, clip rows, master). */
data class PreviewMixInput(
    val project: TimelineProject,
    val audio: AudioProject,
)

/**
 * The preview's mix (WP 4.4): the SAME plan, track rules, master and limiter the export
 * builds ([TimelineAudioMix] — preview = export by construction), rendering through a
 * [StreamingAudioMixer] whose sources are the bounded decoder pool's lazy handles.
 */
class PreviewMix(
    val plan: AudioMixPlan,
    private val mixer: StreamingAudioMixer,
    /** Plan skips worth telling (no audio track / no source), logged once per build. */
    val warnings: List<String>,
    /** WP 4.8: the look-ahead hint (see [PREFETCH_AHEAD_SECONDS]); non-blocking. */
    private val prefetch: (String) -> Unit = {},
    /** WP 4.3: the background renders of this mix's retimed clips (empty = none needed). */
    private val retimeRenders: List<Job> = emptyList(),
) : PreviewMixSource {

    /**
     * WP 4.3 "ses hazırlanıyor": a retimed clip's audio is still rendering (that clip
     * plays silent until its cache lands; the mixer picks it up on the next block).
     */
    val preparingAudio: Boolean get() = retimeRenders.any { it.isActive }

    override val mixRateHz: Int get() = plan.mixRateHz
    override val endSample: Long get() = plan.totalMixSamples
    override val hasAudio: Boolean get() = plan.placed.isNotEmpty()

    /** Clip ids whose source could not be read so far (silent; reported once by the engine). */
    val missingClips: Set<String> get() = mixer.diagnostics.missingSources

    /** The mix sample at/after which the next look-ahead pass runs (Long.MIN_VALUE = at the next render). */
    private var nextPrefetchAt = Long.MIN_VALUE
    private var lastRendered = Long.MIN_VALUE

    override fun reset() {
        mixer.reset()
        nextPrefetchAt = Long.MIN_VALUE
        lastRendered = Long.MIN_VALUE
    }

    override fun render(startSample: Long, frames: Int, out: FloatArray) {
        if (startSample >= nextPrefetchAt || startSample < lastRendered) prefetchFrom(startSample)
        lastRendered = startSample
        mixer.renderBlock(startSample, frames, out, 0)
    }

    /**
     * WP 4.8 LOOK-AHEAD: hints every source whose clip sounds within
     * `[from, from + PREFETCH_AHEAD_SECONDS)`, so a whole-PCM source (MCRAW) starts
     * loading BEFORE the playhead reaches it. Runs at a start/seek and then once per
     * [PREFETCH_STEP_SECONDS] of rendered audio; indexed loop, no allocation (a hint
     * for a resident or loading source is a map lookup).
     */
    private fun prefetchFrom(from: Long) {
        val rate = plan.mixRateHz.toLong()
        val until = from + PREFETCH_AHEAD_SECONDS * rate
        val placed = plan.placed
        for (i in placed.indices) {
            val pl = placed[i].placement
            if (pl.mixEndSample > from && pl.mixStartSample < until) prefetch(placed[i].sourceId)
        }
        nextPrefetchAt = from + PREFETCH_STEP_SECONDS * rate
    }

    companion object {
        /**
         * Builds the mix of [input] over [pool] (the engine's long-lived pool: decoders
         * stay warm across rebuilds; a failed source stays silent). [probe] answers the
         * real audio facts per source (the export's probe — cached by the provider).
         */
        /** How far ahead of the render cursor sources are hinted (WP 4.8). */
        const val PREFETCH_AHEAD_SECONDS = 10L

        /** How often (in rendered audio) the look-ahead pass repeats. */
        const val PREFETCH_STEP_SECONDS = 1L

        fun build(
            input: PreviewMixInput,
            probe: (String) -> AudioTrackInfo?,
            pool: PcmSourcePool,
            maxBlockFrames: Int = PreviewFeederCore.BLOCK_FRAMES,
            prefetch: (String) -> Unit = {},
            /** WP 4.3: the project's retimed-audio cache (null = retimed clips stay silent). */
            retime: RetimeAudioCache? = null,
            /** WP 4.3: opens a source for a background retime render (its own decoder; closed after). */
            openForRetime: (String) -> PcmBlockSource? = { null },
        ): PreviewMix {
            val plan = TimelineAudioMix.plan(input.project, input.audio, probe)
            val mixer = TimelineAudioMix.mixer(
                plan = plan,
                sources = { sid -> pool.handle(sid) },
                tracks = TimelineAudioMix.trackStates(input.project),
                audio = input.audio,
                maxBlockFrames = maxBlockFrames,
                retime = retime,
            )
            // A missing cache renders in the background; the clip is silent meanwhile.
            val renders = if (retime == null) emptyList() else plan.placed.mapNotNull { p ->
                val spec = p.retime ?: return@mapNotNull null
                if (retime.lookup(spec.key) != null) null
                else retime.ensure(spec.key, TimelineAudioMix.retimeJob(spec, openForRetime))
            }
            return PreviewMix(plan, mixer, TimelineAudioMix.skipWarnings(plan), prefetch, renders)
        }
    }
}
