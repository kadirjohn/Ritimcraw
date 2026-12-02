package com.ritim.ritimcraw.ui.timeline.playback

import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.timeline.AudioMixPlan
import com.ritim.ritimcraw.data.timeline.StreamingAudioMixer
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.export.AudioTrackInfo
import com.ritim.ritimcraw.export.PcmSourcePool
import com.ritim.ritimcraw.export.TimelineAudioMix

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
) : PreviewMixSource {

    override val mixRateHz: Int get() = plan.mixRateHz
    override val endSample: Long get() = plan.totalMixSamples
    override val hasAudio: Boolean get() = plan.placed.isNotEmpty()

    /** Clip ids whose source could not be read so far (silent; reported once by the engine). */
    val missingClips: Set<String> get() = mixer.diagnostics.missingSources

    override fun reset() = mixer.reset()

    override fun render(startSample: Long, frames: Int, out: FloatArray) =
        mixer.renderBlock(startSample, frames, out, 0)

    companion object {
        /**
         * Builds the mix of [input] over [pool] (the engine's long-lived pool: decoders
         * stay warm across rebuilds; a failed source stays silent). [probe] answers the
         * real audio facts per source (the export's probe — cached by the provider).
         */
        fun build(
            input: PreviewMixInput,
            probe: (String) -> AudioTrackInfo?,
            pool: PcmSourcePool,
            maxBlockFrames: Int = PreviewFeederCore.BLOCK_FRAMES,
        ): PreviewMix {
            val plan = TimelineAudioMix.plan(input.project, input.audio, probe)
            val mixer = TimelineAudioMix.mixer(
                plan = plan,
                sources = { sid -> pool.handle(sid) },
                tracks = TimelineAudioMix.trackStates(input.project),
                audio = input.audio,
                maxBlockFrames = maxBlockFrames,
            )
            return PreviewMix(plan, mixer, TimelineAudioMix.skipWarnings(plan))
        }
    }
}
