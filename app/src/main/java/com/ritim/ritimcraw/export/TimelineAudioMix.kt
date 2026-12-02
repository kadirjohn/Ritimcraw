package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.timeline.AudioMixPlan
import com.ritim.ritimcraw.data.timeline.AudioPlan
import com.ritim.ritimcraw.data.timeline.AudioSkip
import com.ritim.ritimcraw.data.timeline.LimiterConfig
import com.ritim.ritimcraw.data.timeline.MasterAudioState
import com.ritim.ritimcraw.data.timeline.PcmBlockSource
import com.ritim.ritimcraw.data.timeline.StreamingAudioMixer
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TrackAudioState
import com.ritim.ritimcraw.data.timeline.TrackKind

/**
 * THE timeline mix recipe, shared by the export (WP 4.2, [AudioExportPlanner]) and the
 * real-time preview (WP 4.4, `ui/timeline/playback`). Preview = export by construction:
 * both sides call these functions — there is no second copy of the plan, the track
 * rules, the master state or the limiter settings anywhere (locked by
 * `PreviewExportParityTest`).
 *
 *  - [plan]: `AudioPlan.mixPlan` wired to the persisted [AudioProject] (per-clip rows,
 *    AUD-02 link gate: only ATTACHED places; DETACHED / REMOVED / LINKED_EDITED are
 *    silent) and the honest probe rate (no audio track = RATE_UNKNOWN skip, never a
 *    guessed 48 kHz).
 *  - [trackStates]: the WP 1.2 track flags (`muted`, `solo`) of the AUDIO tracks. The
 *    schema has no per-track gain yet, so every track is 0 dB; the UI that edits the
 *    flags lands in WP 3.1 — this only consumes them.
 *  - [mixer]: [StreamingAudioMixer] at 48 kHz stereo float with the default
 *    −1 dBFS look-ahead limiter and the master state from the audio project.
 */
object TimelineAudioMix {

    const val MIX_RATE_HZ = AudioPlan.DEFAULT_MIX_RATE_HZ

    /** The mix plan of [project]'s AUDIO tracks; [probe] answers each source's real audio facts (null = none). */
    fun plan(
        project: TimelineProject,
        audio: AudioProject,
        probe: (String) -> AudioTrackInfo?,
        mixRateHz: Int = MIX_RATE_HZ,
    ): AudioMixPlan = AudioPlan.mixPlan(
        project = project,
        audio = audio,
        sourceRateHz = { sid -> probe(sid)?.sampleRateHz },
        mixRateHz = mixRateHz,
    )

    /**
     * The mixer states of [project]'s AUDIO tracks from the WP 1.2 flags: `muted` and
     * `solo` as stored, gain 0 dB (no per-track gain in the schema yet). VIDEO tracks are
     * not listed (no audio clip sits on them).
     */
    fun trackStates(project: TimelineProject): List<TrackAudioState> =
        project.tracks
            .filter { it.kind == TrackKind.AUDIO }
            .map { TrackAudioState(trackId = it.id, gainDb = 0f, muted = it.muted, solo = it.solo) }

    /** The streaming mixer over [plan] with the shared master/limiter settings. */
    fun mixer(
        plan: AudioMixPlan,
        sources: (String) -> PcmBlockSource?,
        tracks: List<TrackAudioState>,
        audio: AudioProject,
        maxBlockFrames: Int,
    ): StreamingAudioMixer = StreamingAudioMixer(
        plan = plan,
        sources = sources,
        tracks = tracks,
        master = MasterAudioState.of(audio),
        limiter = LimiterConfig(),
        maxBlockFrames = maxBlockFrames,
    )

    /** The user-facing warnings for [plan]'s skips (deliberate detach/remove is not a problem: no line). */
    fun skipWarnings(plan: AudioMixPlan): List<String> = plan.skips.mapNotNull { s ->
        when (s.reason) {
            AudioSkip.Reason.RATE_UNKNOWN ->
                "audio clip ${s.clipId} (source ${s.sourceId}): no readable audio track — silent"
            AudioSkip.Reason.SOURCE_MISSING -> "audio clip ${s.clipId}: no source — silent"
            AudioSkip.Reason.LINK_NOT_ATTACHED -> null
        }
    }
}
