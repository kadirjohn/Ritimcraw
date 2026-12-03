package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.timeline.AudioMixPlan
import com.ritim.ritimcraw.data.timeline.AudioPlan
import com.ritim.ritimcraw.data.timeline.AudioSkip
import com.ritim.ritimcraw.data.timeline.LimiterConfig
import com.ritim.ritimcraw.data.timeline.MasterAudioState
import com.ritim.ritimcraw.data.timeline.PcmBlockSource
import com.ritim.ritimcraw.data.timeline.RetimeAudioCache
import com.ritim.ritimcraw.data.timeline.RetimeJob
import com.ritim.ritimcraw.data.timeline.RetimeSpec
import com.ritim.ritimcraw.data.timeline.StreamingAudioMixer
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TrackAudioState
import com.ritim.ritimcraw.data.timeline.TrackKind
import com.ritim.ritimcraw.data.timeline.TransitionAudio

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
 *    guessed 48 kHz). WP 4.8: a VIDEO clip with NO audio half
 *    ([AudioPlan.playsOwnAudio]) also places its source's own sound (same link gate;
 *    a linked pair plays only its audio half — never double audio).
 *    WP 2.4: [TransitionAudio.apply] then adds the transition audio crossfades — the
 *    one place both sides resolve them (a project without transitions: same plan).
 *  - [trackStates]: the WP 1.2 track flags (`muted`, `solo`) of the AUDIO tracks. The
 *    schema has no per-track gain yet, so every track is 0 dB; the UI that edits the
 *    flags lands in WP 3.1 — this only consumes them. WP 4.8: VIDEO tracks are listed
 *    too, with their `muted` flag only (a muted video track silences its clips' own
 *    sound); a video track's `solo` is NOT an audio solo (it never silences the audio
 *    tracks) — so a soloed AUDIO track silences the video clips' own sound like any
 *    other non-soloed track.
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
    ): AudioMixPlan = TransitionAudio.apply(
        AudioPlan.mixPlan(
            project = project,
            audio = audio,
            sourceRateHz = { sid -> probe(sid)?.sampleRateHz },
            mixRateHz = mixRateHz,
            videoOwnAudio = true,
            // WP 4.3: a retimed clip's cache keeps a mono source mono (the mono pan law).
            sourceChannels = { sid -> probe(sid)?.channels },
        ),
        project,
    )

    /**
     * The mixer states from the WP 1.2 flags, gain 0 dB (no per-track gain in the schema
     * yet): AUDIO tracks with `muted` and `solo` as stored; VIDEO tracks (WP 4.8: their
     * clips' own sound) with `muted` only — `solo` false, a picture solo is not an audio
     * solo. Other track kinds carry no sound and are not listed.
     */
    fun trackStates(project: TimelineProject): List<TrackAudioState> =
        project.tracks.mapNotNull {
            when (it.kind) {
                TrackKind.AUDIO -> TrackAudioState(trackId = it.id, gainDb = 0f, muted = it.muted, solo = it.solo)
                TrackKind.VIDEO -> TrackAudioState(trackId = it.id, gainDb = 0f, muted = it.muted, solo = false)
                else -> null
            }
        }

    /** The streaming mixer over [plan] with the shared master/limiter settings. */
    fun mixer(
        plan: AudioMixPlan,
        sources: (String) -> PcmBlockSource?,
        tracks: List<TrackAudioState>,
        audio: AudioProject,
        maxBlockFrames: Int,
        retime: RetimeAudioCache? = null,
    ): StreamingAudioMixer = StreamingAudioMixer(
        plan = plan,
        sources = sources,
        tracks = tracks,
        master = MasterAudioState.of(audio),
        limiter = LimiterConfig(),
        maxBlockFrames = maxBlockFrames,
        retimeSources = { key -> retime?.lookup(key) },
    )

    /**
     * WP 4.3: the render job of one retimed entry: its spec, and the clip's source
     * opened through [open] (closed by the cache after the render).
     */
    fun retimeJob(spec: RetimeSpec, open: (String) -> PcmBlockSource?): RetimeJob =
        RetimeJob(spec, openSource = { open(spec.key.sourceId) })

    /** The user-facing warnings for [plan]'s skips (deliberate detach/remove is not a problem: no line). */
    fun skipWarnings(plan: AudioMixPlan): List<String> = plan.skips.mapNotNull { s ->
        when (s.reason) {
            AudioSkip.Reason.RATE_UNKNOWN ->
                "audio clip ${s.clipId} (source ${s.sourceId}): no readable audio track — silent"
            AudioSkip.Reason.SOURCE_MISSING -> "audio clip ${s.clipId}: no source — silent"
            AudioSkip.Reason.LINK_NOT_ATTACHED -> null
            AudioSkip.Reason.RETIME_MUTED -> null
            AudioSkip.Reason.RETIME_SPEED_UNSUPPORTED ->
                "clip ${s.clipId}: pitch-kept audio supports 0.25x–4x only — this speed plays muted"
        }
    }
}
