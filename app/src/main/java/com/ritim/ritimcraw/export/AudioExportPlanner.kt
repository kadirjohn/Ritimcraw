package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.timeline.AudioMixPlan
import com.ritim.ritimcraw.data.timeline.AudioPlan
import com.ritim.ritimcraw.data.timeline.AudioSkip
import com.ritim.ritimcraw.data.timeline.RetimeAudioCache
import com.ritim.ritimcraw.data.timeline.StreamingAudioMixer
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TrackAudioState
import com.ritim.ritimcraw.data.timeline.TrackKind
import kotlinx.coroutines.runBlocking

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

    /**
     * WP 4.8: the REAL-TIME open (the preview's feeder thread): like [open], but a
     * source whose PCM must be loaded whole first (MCRAW) returns at once and reads
     * SILENCE until its background load lands, then joins (docs/PREVIEW_AUDIO.md §8).
     * Default = [open] (a streaming decoder opens fast enough).
     */
    fun openRealtime(sourceId: String): ClosablePcmBlockSource = open(sourceId)

    /**
     * WP 4.8: a non-blocking hint that [sourceId] will be read soon (the preview's
     * look-ahead), so a whole-PCM load can start early. Default: nothing to do.
     */
    fun prefetch(sourceId: String) {}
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
 * linked/bound AUDIO clip — or, WP 4.8, directly when the clip has no audio half), the window, and a bounded [PcmSourcePool] behind a
 * [StreamingAudioMixer] with the −1 dBFS master limiter.
 *
 * HONESTY: a clip whose source has no readable audio track is skipped by the plan
 * (RATE_UNKNOWN — never a guessed rate); a source whose decoder will not open is
 * detected up front by PREFLIGHT (open once, release) so "every source failed" falls
 * back to a clean video-only file BEFORE the muxer layout is chosen; a source that
 * fails later reads as silence with a warning. None of these fail the export.
 *
 * The plan, the track rules and the mixer come from [TimelineAudioMix] — the SAME
 * functions the real-time preview (WP 4.4) calls, so what you preview is what you
 * export. [tracks] null (the default) = the project's own WP 1.2 track flags
 * ([TimelineAudioMix.trackStates]); an explicit list overrides them (tests, WP 4.3).
 */
object AudioExportPlanner {

    const val MIX_RATE_HZ = TimelineAudioMix.MIX_RATE_HZ

    fun prepare(
        project: TimelineProject,
        audio: AudioProject,
        totalFrames: Int,
        fps: Int,
        sources: ExportAudioSources,
        tracks: List<TrackAudioState>? = null,
        mixRateHz: Int = MIX_RATE_HZ,
        inFrame: Int = 0,
        outFrame: Int = totalFrames,
        maxOpenDecoders: Int = 3,
        /** WP 3.0: the exact grid rate (the window's frame -> sample edges); default [fps]/1. */
        rate: com.ritim.ritimcraw.data.timeline.FrameRate = com.ritim.ritimcraw.data.timeline.FrameRate(maxOf(fps, 1)),
        /** WP 4.3: the retimed-audio cache; null = retimed clips export silent (with a warning). */
        retimeCache: RetimeAudioCache? = null,
    ): AudioExportPrep {
        val audioTrackIds = project.tracks.filter { it.kind == TrackKind.AUDIO }.map { it.id }.toSet()
        val hasAudioClips = project.clips.any { it.trackId in audioTrackIds }
        // WP 4.8: a video clip without an audio half carries its source's own sound.
        val hasOwnAudioVideo = project.clips.any { AudioPlan.playsOwnAudio(project, it) }
        if (!hasAudioClips && !hasOwnAudioVideo) {
            sources.close()
            return AudioExportPrep.VideoOnly(false, "the project has no audio clips", emptyList())
        }
        val plan = TimelineAudioMix.plan(project, audio, { sid -> sources.probe(sid) }, mixRateHz)
        val warnings = ArrayList<String>(TimelineAudioMix.skipWarnings(plan))
        if (plan.placed.isEmpty() && !hasAudioClips) {
            // Only video clips, none of whose sources has (attached) sound: a silent film, not a loss.
            sources.close()
            return AudioExportPrep.VideoOnly(false, "no clip carries sound", warnings)
        }
        if (plan.placed.isEmpty()) {
            sources.close()
            val onlyDeliberate = plan.skips.all {
                it.reason == AudioSkip.Reason.LINK_NOT_ATTACHED ||
                    it.reason == AudioSkip.Reason.RETIME_MUTED ||
                    it.reason == AudioSkip.Reason.RETIME_SPEED_UNSUPPORTED
            }
            return AudioExportPrep.VideoOnly(
                skipped = !onlyDeliberate,
                reason = if (onlyDeliberate) "all audio is detached/removed" else "no audio clip has a readable audio track",
                warnings = warnings,
            )
        }
        val window = AudioExportWindow.of(plan.totalMixSamples, totalFrames, rate, plan.mixRateHz, inFrame, outFrame)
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
        // WP 4.3: every retimed clip's cache is rendered BEFORE the mix starts (export waits).
        for (p in plan.placed) {
            val spec = p.retime ?: continue
            val ready = retimeCache != null && run {
                if (retimeCache.lookup(spec.key) == null) {
                    val job = TimelineAudioMix.retimeJob(spec) { sid -> runCatching { sources.open(sid) }.getOrNull() }
                    runBlocking { retimeCache.ensure(spec.key, job).join() }
                }
                retimeCache.lookup(spec.key) != null
            }
            if (!ready) warnings.add("retimed audio of clip ${p.clipId} could not be rendered — silent")
        }
        val mixer = TimelineAudioMix.mixer(
            plan = plan,
            sources = { sid -> pool.handle(sid) },
            tracks = tracks ?: TimelineAudioMix.trackStates(project),
            audio = audio,
            maxBlockFrames = AudioExportFeeder.BLOCK_FRAMES,
            retime = retimeCache,
        )
        return AudioExportPrep.Active(AudioExportSession(plan, window, mixer, pool, sources, warnings))
    }
}
