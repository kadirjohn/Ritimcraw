package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.timeline.AudioMixPlan
import com.ritim.ritimcraw.data.timeline.AudioPlan
import com.ritim.ritimcraw.data.timeline.AudioSkip
import com.ritim.ritimcraw.data.timeline.LimiterConfig
import com.ritim.ritimcraw.data.timeline.MasterAudioState
import com.ritim.ritimcraw.data.timeline.StreamingAudioMixer
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TrackAudioState
import com.ritim.ritimcraw.data.timeline.TrackKind

/**
 * The export's window onto its source audio (WP 4.2): the cheap [probe] the mix plan
 * needs BEFORE any decoder exists, and [open] for a decoder-backed
 * [ClosablePcmBlockSource]. The device implementation is MediaExtractor + MediaCodec
 * ([MediaCodecExportAudioSources]); the host tests use fakes. [close] releases anything
 * the provider itself caches (probe extractors etc.).
 */
interface ExportAudioSources : AutoCloseable {
    /** The audio track's real rate/channels/length, or null (no audio track / unreadable). */
    fun probe(sourceId: String): AudioTrackInfo?

    /** Opens a decoder for [sourceId]; throws when it cannot. */
    fun open(sourceId: String): ClosablePcmBlockSource
}

/** One export's live audio resources: the mixer, its window and the decoder pool. */
class AudioExportSession internal constructor(
    val mixPlan: AudioMixPlan,
    val window: AudioExportWindow,
    private val mixer: StreamingAudioMixer,
    private val pool: PcmSourcePool,
    private val provider: ExportAudioSources,
    /** Plan skips + open failures, in order — surfaced in the export log/report. */
    val warnings: MutableList<String>,
) : AutoCloseable {

    val mixRateHz: Int get() = mixPlan.mixRateHz

    /** The encoded layout: always interleaved stereo (the mixer's output format). */
    val channels: Int get() = 2

    val failedSources: Set<String> get() = pool.failedSources

    /** The feeder that writes this session's window into [sink]. */
    fun newFeeder(sink: AudioBlockSink): AudioExportFeeder =
        AudioExportFeeder(mixer, window, sink, onWarning = { warnings.add(it) })

    /** Closes every decoder and the provider. Idempotent; safe after a cancel or failure. */
    override fun close() {
        try {
            pool.close()
        } finally {
            try {
                provider.close()
            } catch (_: Throwable) {
            }
        }
    }
}

/** The outcome of [AudioExportPlanner.prepare]. */
sealed interface AudioExportPrep {
    /** Audio will be mixed and muxed. The caller owns [session] (close it). */
    class Active(val session: AudioExportSession) : AudioExportPrep

    /**
     * The export proceeds VIDEO-ONLY. [skipped] is the honest flag: true when the
     * project WANTED audio (it has audio-track clips) but none could be produced;
     * false when the project simply has no audio. [warnings] says why.
     */
    class VideoOnly(
        val skipped: Boolean,
        val reason: String,
        val warnings: List<String>,
    ) : AudioExportPrep
}

/**
 * Builds the audio side of a timeline export (WP 4.2, docs/AUDIO_EXPORT.md §2): the mix
 * plan from the project's AUDIO-track clips (a video clip's own sound enters as its
 * linked/bound AUDIO clip), the window, and a bounded [PcmSourcePool] behind a
 * [StreamingAudioMixer] with the −1 dBFS master limiter.
 *
 * HONESTY: a clip whose source has no readable audio track is skipped by the plan
 * (RATE_UNKNOWN — never a guessed rate); a source whose decoder will not open is
 * detected up front by PREFLIGHT (open once, release) so "every source failed" falls
 * back to a clean video-only file BEFORE the muxer layout is chosen; a source that
 * fails later reads as silence with a warning. None of these fail the export.
 *
 * Track states are passed in ([tracks], default: every track open at 0 dB) so WP 4.3's
 * mute/solo reach the export without touching this code.
 */
object AudioExportPlanner {

    const val MIX_RATE_HZ = AudioPlan.DEFAULT_MIX_RATE_HZ

    fun prepare(
        project: TimelineProject,
        audio: AudioProject,
        totalFrames: Int,
        fps: Int,
        sources: ExportAudioSources,
        tracks: List<TrackAudioState> = emptyList(),
        mixRateHz: Int = MIX_RATE_HZ,
        inFrame: Int = 0,
        outFrame: Int = totalFrames,
        maxOpenDecoders: Int = 3,
    ): AudioExportPrep {
        val audioTrackIds = project.tracks.filter { it.kind == TrackKind.AUDIO }.map { it.id }.toSet()
        val wanted = project.clips.any { it.trackId in audioTrackIds }
        if (!wanted) {
            sources.close()
            return AudioExportPrep.VideoOnly(false, "the project has no audio clips", emptyList())
        }
        val warnings = ArrayList<String>()
        val plan = AudioPlan.mixPlan(
            project = project,
            audio = audio,
            sourceRateHz = { sid -> sources.probe(sid)?.sampleRateHz },
            mixRateHz = mixRateHz,
        )
        for (s in plan.skips) {
            when (s.reason) {
                AudioSkip.Reason.RATE_UNKNOWN ->
                    warnings.add("audio clip ${s.clipId} (source ${s.sourceId}): no readable audio track — silent")
                AudioSkip.Reason.SOURCE_MISSING ->
                    warnings.add("audio clip ${s.clipId}: no source — silent")
                // The user detached/removed this audio on purpose: silence is the request, not a problem.
                AudioSkip.Reason.LINK_NOT_ATTACHED -> Unit
            }
        }
        if (plan.placed.isEmpty()) {
            sources.close()
            val onlyDeliberate = plan.skips.all { it.reason == AudioSkip.Reason.LINK_NOT_ATTACHED }
            return AudioExportPrep.VideoOnly(
                skipped = !onlyDeliberate,
                reason = if (onlyDeliberate) "all audio is detached/removed" else "no audio clip has a readable audio track",
                warnings = warnings,
            )
        }
        val window = AudioExportWindow.of(plan.totalMixSamples, totalFrames, fps, plan.mixRateHz, inFrame, outFrame)
        if (window.frames <= 0) {
            sources.close()
            return AudioExportPrep.VideoOnly(false, "the audio window is empty", warnings)
        }
        val pool = PcmSourcePool(
            maxOpen = maxOpenDecoders,
            probe = { sources.probe(it) },
            factory = { sources.open(it) },
            onWarning = { warnings.add(it) },
        )
        // Preflight: every distinct placed source must open once, or the export knows now.
        var anyOpened = false
        for (sid in plan.placed.map { it.sourceId }.distinct()) {
            if (pool.preflight(sid)) anyOpened = true
        }
        if (!anyOpened) {
            pool.close()
            sources.close()
            return AudioExportPrep.VideoOnly(true, "no audio source could be decoded", warnings)
        }
        val mixer = StreamingAudioMixer(
            plan = plan,
            sources = { sid -> pool.handle(sid) },
            tracks = tracks,
            master = MasterAudioState.of(audio),
            limiter = LimiterConfig(),
            maxBlockFrames = AudioExportFeeder.BLOCK_FRAMES,
        )
        return AudioExportPrep.Active(AudioExportSession(plan, window, mixer, pool, sources, warnings))
    }
}
