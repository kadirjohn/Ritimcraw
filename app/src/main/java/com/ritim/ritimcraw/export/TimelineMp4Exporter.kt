package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.RotationState
import com.ritim.ritimcraw.data.text.SubtitleGrid
import com.ritim.ritimcraw.engine.NativeSource
import com.ritim.ritimcraw.data.timeline.CanvasCompositor
import com.ritim.ritimcraw.data.timeline.CanvasPlacement
import com.ritim.ritimcraw.data.timeline.ClipTransform
import com.ritim.ritimcraw.data.timeline.ClipTransformWire
import com.ritim.ritimcraw.data.timeline.RenderGraph
import com.ritim.ritimcraw.data.timeline.ProjectGrades
import com.ritim.ritimcraw.data.timeline.ProjectStagePlan
import com.ritim.ritimcraw.data.timeline.SourceFrame
import com.ritim.ritimcraw.data.timeline.SourceOrientation
import com.ritim.ritimcraw.data.timeline.StageFrame
import com.ritim.ritimcraw.data.timeline.TimelineExportPlan
import com.ritim.ritimcraw.data.timeline.RenderPath
import com.ritim.ritimcraw.data.timeline.RenderPathSelector
import com.ritim.ritimcraw.data.timeline.TimelineRenderPlan
import com.ritim.ritimcraw.data.timeline.TimelineSourceFacts
import com.ritim.ritimcraw.data.timeline.TransformMath
import com.ritim.ritimcraw.data.timeline.TimelineStore
import com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots
import com.ritim.ritimcraw.data.timeline.ClipRenderGrade
import com.ritim.ritimcraw.data.timeline.GradeLibrary
import com.ritim.ritimcraw.data.grade2.LibraryGrade
import com.ritim.ritimcraw.data.grade2.toClipGradeV2
import com.ritim.ritimcraw.data.grade2.toGradeKLenient
import com.ritim.ritimcraw.ui.editor.ExposureKeyframeUi
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Exports a TIMELINE as an SDR H.264 MP4 (the timeline's first export,
 * TL-EX): walks the [TimelineExportPlan] built from the job's snapshotted
 * project ([ExportJob.timeline], captured at enqueue — a later edit must
 * not change an in-flight export), rendering the VIDEO track clip by clip
 * in timeline order, honoring trims/splits/order, with BLACK frames for
 * gaps and skipped clips.
 *
 * THE PLAN IS THE RECIPE: [TimelineExportPlan.build] already decided
 * which source frame each output frame shows (frame-nearest mapping, NO
 * resampling — v1, documented there), where the black runs are, and
 * what was honestly skipped ([fpsMeasured] is the ONLY source rate; a
 * source that went missing or UNKNOWN after enqueue skips honestly,
 * never guesses). This exporter only executes it: decode, rotate, scale,
 * convert, submit at the output grid's pts.
 *
 * V1 LIMITS (honest, KDoc'd — the scope of THIS milestone):
 *  - AUDIO (WP 4.2, docs/AUDIO_EXPORT.md): when [audioSources] is wired the
 *    export is AUDIBLE — the project's AUDIO-track clips (a video clip's own
 *    sound is its linked/bound AUDIO clip) are mixed OFFLINE at 48 kHz stereo by
 *    the streaming mixer (−1 dBFS master limiter), AAC-LC encoded and muxed as a
 *    second track, fed in lock-step with the video (AudioInterleavingWriter).
 *    Audio PTS come from the SAMPLE INDEX (PcmTime), video PTS from the frame
 *    grid; both clocks start at project t=0. A source that cannot be decoded is
 *    silence + a warning; if none can, the export falls back to VIDEO-ONLY and
 *    says so ([AudioExportPrep.VideoOnly.skipped]). Without the seam (JVM tests,
 *    pre-4.2 wiring) the export stays video-only and logs the plan's
 *    [TimelineExportPlan.audioSkipped] marker as before.
 *  - TIMING: output pts are the OUTPUT grid's — frame i lands at
 *    i * 1_000_000 us / plan.fps — because the movie's timebase is the
 *    project's frame grid (TimelineModel's TIMEBASE contract), not any
 *    source's. Frame-nearest mapping already preserved real time; the
 *    pts spacing carries it to the muxer.
 *  - ORIENTATION: each source's frames are rotated UPRIGHT by the
 *    session's container orientation (the per-clip export's pixel
 *    rotation, owner request 2026-11-11 section 5 — even players that
 *    ignore rotation metadata see it right-side up). TimelineOutput
 *    .orientationDeg is NOT applied on top (v1: the output is upright
 *    per source; a whole-timeline turn is a later milestone).
 *  - COLOR: 709 SDR projects: SDR Rec.709 limited range, unchanged.
 *    (WP 5.9, docs/HDR_DELIVERY.md) An HLG/PQ delivery profile
 *    (TimelineOutput.hdr/.transfer) exports 10-bit HEVC Main10 with
 *    BT.2020/HLG|PQ/limited tags: the project stage always runs, its ONE
 *    output is the delivery's (OpenDRT at Hlg1000/Pq1000, the legacy
 *    output's BT.2408 scene-light twin, a film print at 203 nits), and the
 *    16-bit signal goes through [Yuv10] into the writer's P010 input.
 *  - FRAME SIZE / FRAMING (WP 3.3, docs/CLIP_TRANSFORM.md): each clip is
 *    placed on the project canvas by its [ClipTransform] through
 *    [TransformMath.place] — the same placement the timeline preview draws.
 *    The DEFAULT transform (FILL — every pre-3.3 clip) keeps the old
 *    byte-exact rotate + aspect-fill seam ([RgbRotateScale]: native twin,
 *    [RgbScale] fallback), so old projects export bit-identically; any
 *    other transform is sampled by [CanvasCompositor] (pure Kotlin, black
 *    outside the clip, one reused canvas buffer per export).
 *  - BACKEND: CPU only. The packed writeVideoFrame path — no encoder
 *    Surface, no planes, no GPU members. The per-clip export's GPU
 *    affordance does not apply to the timeline's multi-source walk v1.
 *
 * FAILURE SEMANTICS (the honest-completion rule): a source that fails to
 * OPEN renders its entry's frames BLACK with the failure in the stage
 * log — the export COMPLETES and reports, it never dies whole over one
 * clip (the plan's skip philosophy, extended to open-time failures; a
 * mid-render frame failure is the same: that frame renders black and
 * the walk continues). Only failures of the OUTPUT (writer start,
 * write, finish, finalize) fail the job.
 *
 * THE SEAMS (the app wires real ones, tests fakes — the Mp4Exporter
 * pattern): [session] is the shared native boundary; [sourceFdFor]
 * turns a sourceId into its fd, called ONCE per DISTINCT source per
 * run (a timeline may place the same source many times — one open, one
 * session, closed at the end); [sources]/[fpsMeasured]/[frameCount]/[gradeFor]
 * resolve the WORLD at run time (the snapshot froze user intent, not
 * the world — the same live-world semantics as the per-clip export's
 * fps/frame metadata); [writerFactory] builds the MP4 writer;
 * [converter] is the RGB -> I420 step (native twin, Kotlin fallback —
 * byte-identical either way).
 *
 * The whole pipeline runs on the shared export engine thread
 * ([ExportEngine]) — one motioncam decoder is not concurrency-safe and
 * the bridge's error state is thread-local. One job at a time.
 * Staging per the spec: the muxer writes to `out.partial`; only a
 * finished export is renamed to [out] (ExportStaging).
 */
class TimelineMp4Exporter(
    private val session: Mp4Session = NativeMp4Session,
    private val writerFactory: () -> Mp4MediaWriter = { MediaCodecMp4Writer() },
    private val engine: ExecutorService = ExportEngine.thread,
    private val sourceFdFor: (String) -> Int,
    private val sources: () -> Map<String, MediaSource>,
    private val fpsMeasured: (String) -> Double?,
    private val frameCount: (String) -> Int?,
    /**
     * The source's CURRENT library grade as a flat GradeK (GradeStore.get). Since WP 5.1 a clip renders its
     * OWN snapshot (docs/CLIP_GRADE_SNAPSHOT.md); this is only the fallback for a clip without one when
     * [libraryGradeFor] is not wired (its v2 twin: no node chain).
     */
    private val gradeFor: (String) -> GradeK,
    /** The LUT path seam (the per-clip export's lutPathFor pattern); null = the LUT file is missing. */
    private val lutPathFor: (String?) -> String? = { null },
    /**
     * (WP 5.1, D14) The source's CURRENT library grade as the FULL v2 value (GradeStore.libraryGrade) — what a
     * clip without a (readable) snapshot renders, live. Null = derived from [gradeFor].
     */
    private val libraryGradeFor: ((String) -> LibraryGrade)? = null,
    /**
     * The image-stabilization analysis seam (S7, brif 2026-11-27): the
     * COMPLETE analysis file path of a source whose grade selects the
     * image engine, or null = none (the entry renders unstabilized and
     * the stage log says so — a grade that ASKS for the image engine with
     * no analysis never silently renders unstabilized, the pre-stage's
     * contract: the app wires this to the service's ensure + analysisPath
     * so the timeline export waits for the run like the per-clip export).
     */
    private val imageAnalysisFor: (suspend (String) -> String?) = { null },
    /** Per-export stage log sink; null = no logging. */
    private val stageLog: ((String) -> Unit)? = null,
    /**
     * The RGB888 -> I420 conversion seam (the per-clip export's
     * [ExportPipeline.converter] pattern): non-null (a JVM test's fake)
     * wins and the walk never replaces it; null (the default, production)
     * defers to [converterFactory], resolved ONCE from the verified plan's
     * color standard (BUG-05: a BT.2020-tagged timeline — HLG — converts
     * with BT.2020 weights; SDR keeps BT.709, byte-identical to every
     * pre-BUG-05 timeline export). The conversion's BYTES are identical
     * either way — that is the seam's whole contract (core/src/Yuv.cpp).
     */
    private val converter: RgbToI420? = null,
    /**
     * (BUG-05) The plan -> converter fold, consulted only when
     * [converter] is null (production): the resolved plan's color
     * standard picks the matrix. The default is [converterFor]; JVM
     * tests inject a recording fake to pin the fold's inputs.
     */
    private val converterFactory: (Int) -> RgbToI420 = ::converterFor,
    /**
     * The rotate + aspect-fill seam (the [converter] pattern, for the two
     * Kotlin passes the frame loop ran before the conversion): the default
     * dispatches to the fused native twin with the unchanged Kotlin pair
     * RotationState.rotateRgb888 + RgbScale.aspectFill as fallback (see
     * [NativeRgbRotateScale]); JVM tests inject a pure fake. The BYTES are
     * identical either way — that is the seam's whole contract.
     */
    private val rotateScale: RgbRotateScale = NativeRgbRotateScale,
    /** (E1b) The live encoder facts the plan resolves against (the device layer; JVM tests inject). */
    private val encoderFacts: () -> List<EncoderFacts> = { DeviceEncoderFacts.all() },
    /** (E1b) Where the plan trail goes: the "ritim-export" log. A failing sink never fails an export. */
    private val planLog: (String) -> Unit = { line -> runCatching { android.util.Log.i("ritim-export", line) } },
    /**
     * (G4/E2) The device's API level — the HLG gate's guard data. The
     * default reads Build.VERSION.SDK_INT (JVM tests inject a fixed value;
     * the Mp4Exporter seam's twin).
     */
    private val apiLevel: () -> Int = { android.os.Build.VERSION.SDK_INT },
    /**
     * (F4-1) The caption BURN-IN seam: the draw that paints the
     * project's styled cues onto each composed output frame, AFTER
     * rotate/scale and BEFORE the I420 conversion — the packed-write
     * path's own back seat (the chain/slot structure untouched, the
     * plan's rule). NULL = no burn-in (a project without cues, or a
     * pre-captions build's behavior): the frame loop never calls it
     * and every frame is byte-identical to before.
     *
     * INJECTABLE so JVM tests assert the CALLS (which frames, which
     * cues) with a fake that records; the real draw (SubtitleBurnIn)
     * is the device leg — android.graphics does not run on the JVM.
     */
    private val captionBurnIn: ((rgb: ByteArray, width: Int, height: Int, frame: Int, fps: com.ritim.ritimcraw.data.timeline.FrameRate, cues: List<com.ritim.ritimcraw.data.text.StyledCue>) -> Unit)? = null,
    /**
     * (WP 4.2) The audio seam: a FRESH [ExportAudioSources] per export attempt (the
     * exporter closes it — and every decoder it opened — on success, failure and
     * cancel). Null = no audio decoding wired: video-only, exactly the pre-4.2 export.
     */
    private val audioSources: (() -> ExportAudioSources)? = null,
    /** (WP 4.2) The persisted audio project (link states, per-clip settings, master), read live at run time. */
    private val audioProject: () -> com.ritim.ritimcraw.data.audio.AudioProject = {
        com.ritim.ritimcraw.data.audio.AudioProject()
    },
    /**
     * (WP 4.2) The per-track mix states. Null (the default) = the project's own WP 1.2
     * track flags (mute/solo, 0 dB) through [TimelineAudioMix.trackStates] — the same
     * rule the real-time preview (WP 4.4) applies; WP 4.3 may override through this seam.
     */
    private val audioTracks: () -> List<com.ritim.ritimcraw.data.timeline.TrackAudioState>? = { null },
    /**
     * (WP 4.3) The retimed-audio cache of the job's project (`projects/<pid>/cache/retime`,
     * shared with the preview); null = retimed clips export silent with a warning.
     */
    private val retimeCacheFor: (projectId: String?) -> com.ritim.ritimcraw.data.timeline.RetimeAudioCache? = { null },
    /**
     * (WP 3.5) The render graph's stage slots (docs/CLIP_TRANSFORM.md): the
     * POST_CLIP stages run once per decoded frame, the POST_COMPOSITE stages
     * once per composed canvas frame, before the caption burn-in. The
     * default is the EMPTY graph — no stage runs, the frames are
     * byte-identical to before (the timeline preview walks the same graph).
     */
    renderGraph: RenderGraph = RenderGraph.IDENTITY,
    /**
     * (WP 3.2) The STILL decode seam: an IMAGE source decoded UPRIGHT (EXIF
     * applied once, docs/STILL_CLIPS.md) and sized to cover the export canvas
     * ([canvasW] x [canvasH]), as RGB888 — or null when it cannot be read (the
     * entry renders black with a stage line). Called at most ONCE per source
     * per export run. Null seam = stills render black (JVM default).
     */
    private val stillFor: ((sourceId: String, canvasW: Int, canvasH: Int) -> com.ritim.ritimcraw.data.timeline.StillRaster?)? = null,
    /**
     * (WP 5.2, docs/PROJECT_GRADE.md) The project stage's native boundary: used ONLY when the timeline
     * carries an engaged project grade (then clips render without their output transform into 16-bit
     * working frames, compose in that space, and this applies the project nodes + the ONE output
     * transform). A timeline without one never calls it: its frames stay byte-identical to before.
     */
    private val projectStage: ProjectStageSession = NativeProjectStage,
    /**
     * (WP 6.3, docs/FILM_STAGE.md) Where clip/project films find their tables (the user's imported packs,
     * D13). A film whose pack/pair is missing is skipped with a report note; the default has no packs.
     */
    private val filmLuts: FilmLutSource = FilmLutSource.NONE,
    /**
     * (WP 1.3, plan D2) The layered compositor for a LAYERED project ([RenderPathSelector]): created on the
     * export engine thread, closed at the end of the run. A LEGACY project never calls it. JVM tests inject a
     * fake; the default is the native GLES TimelineCompositor (RGBA32F accumulation when the device has it).
     */
    private val layerCompositorFactory: (canvasW: Int, canvasH: Int, maxSlots: Int) -> LayerCompositor = { w, h, n ->
        NativeLayerCompositor(com.ritim.ritimcraw.engine.NativeCompositor.create(w, h, n, preferFloat32 = true))
    },
    /**
     * (WP 5.3, plan F2/D4) The title rasterizer of a LAYERED project with titles: its sprites go through
     * [TitleGraphicsSource] -> [NativeGraphicsOverStage] over the delivery signal. Null (JVM default) or a
     * plan without titles = no graphics stage at all: the frames are byte-identical to before.
     */
    private val titleRasterizer: TitleRasterizer? = null,
    /**
     * (WP 3.3) Whether a source is an encoded (compressed MP4) clip. Only the LAYERED walk reads it: an encoded
     * source opens through [encodedSessionFor] on the [decoderAllocator]'s codec choice. The default (false) opens
     * every source through [session] exactly as before; the LEGACY walk never reads it.
     */
    private val isEncoded: (String) -> Boolean = { false },
    /** (WP 3.3) One encoded source's session, its decoder opened on [preferredCodecName] (null = the platform's pick). */
    private val encodedSessionFor: (sourceId: String, preferredCodecName: String?) -> Mp4Session = { _, codec ->
        EncodedMp4Session(newSource = { com.ritim.ritimcraw.engine.EncodedSource(preferredCodecName = codec) })
    },
    /** (WP 3.3) An encoded source's stream shape (mime + size), read once per export; null = unknown. */
    private val encodedStreamFor: (String) -> DecoderStream? = { id -> DecoderAllocator.readStream(sourceFdFor(id)) },
    /** (WP 3.3) The layered export's concurrent decoder budget (device profile + software decoder lookup). */
    private val decoderAllocator: DecoderAllocator = DecoderAllocator(),
    /** (WP 8.2) The writer of a job whose settings pick [ExportCodec.PRORES] (the .mov writer). */
    private val proResWriterFactory: () -> Mp4MediaWriter = { ProResMediaWriter() },
    /** (WP 8.3) The writer of an APV job whose device verdict is the OpenAPV encoder. */
    private val apvSoftWriterFactory: () -> Mp4MediaWriter = { ApvSoftMediaWriter() },
    /**
     * (WP 11.3) Opens the ML denoiser of a job whose [ExportJob.mlDenoise] is set: the quality mode's
     * [com.ritim.ritimcraw.ml.MlDenoiseStage] goes FIRST in the POST_CLIP slot of the selected clips for that
     * run only. Null (JVM default) = the mode cannot run; the report says so and the frames are unchanged.
     */
    private val mlDenoiser: com.ritim.ritimcraw.ml.MlDenoiseOpener? = null,
) {

    /** The constructor's graph: every run without the ML quality mode walks exactly this. */
    private val baseGraph: RenderGraph = renderGraph

    /**
     * The graph of the run in progress — [baseGraph], or [baseGraph] + the job's ML stage. Set and reset
     * INSIDE the engine-thread block of [export], so a still render queued behind it never sees a job's stage.
     */
    @Volatile private var activeGraph: RenderGraph = renderGraph

    /**
     * Exports the job's timeline as an MP4 at [out]. Returns the updated
     * job: DONE on success (detail = output file name), FAILED with a
     * stage + cause + recovery detail on failure. Never throws; a failure
     * leaves neither [out] nor its partial behind.
     *
     * [onProgress] hears (framesDone, framesTotal = plan.totalFrames) per
     * frame; the queue owns the throttled persistence.
     */
    suspend fun export(
        job: ExportJob,
        out: File,
        onProgress: ((framesDone: Int, framesTotal: Int) -> Unit)? = null,
    ): ExportJob {
        val ref = job.timeline
            ?: return failed(
                job,
                "plan", "the job has no timeline snapshot",
                "re-queue the export from the timeline",
            )
        val partial = ExportStaging.partial(out)
        // (WP 5.9, docs/HDR_DELIVERY.md) The project's delivery profile owns the range: HLG/PQ force HEVC
        // Main10 10-bit on the user's MP4 settings (a settings-less job gets the defaults — an HDR file
        // always has a resolved plan). 709 SDR keeps the job's settings untouched.
        val delivery = try {
            HdrDelivery.of(TimelineStore.parseTimeline(ref.projectJson).output)
        } catch (e: IllegalArgumentException) {
            HdrDelivery.NONE
        }
        val runSettings = if (delivery == HdrDelivery.NONE) job.settings
        else HdrDelivery.settingsFor(job.settings ?: ExportSettings(), delivery)
        val run = runSettings?.let { ExportPlanRun(it, encoderFacts, ExportContext(), planLog) }
        // S7 (brif 2026-11-27): every source whose grade selects the image
        // engine resolves its COMPLETE analysis BEFORE the engine runs (the
        // suspend context; the service's urgent ensure runs through the
        // seam). A source without an analysis marks its entries honestly
        // (black frames + the stage log) — never a silently unstabilized
        // render.
        val stabAnalyses = HashMap<String, String?>()
        if (com.ritim.ritimcraw.util.FeatureFlags.IMAGE_STABILIZATION_ENABLED) {
            // WP 5.1: the clip's OWN grade (its snapshot) decides, not the source's.
            val placed = try {
                TimelineStore.parseTimeline(ref.projectJson)
                    .clips.filter { it.sourceId != null }
            } catch (e: IllegalArgumentException) {
                emptyList()
            }
            val library = gradeLibrary()
            for (clip in placed) {
                val sourceId = clip.sourceId!!
                if (stabAnalyses.containsKey(sourceId)) continue
                val grade = ClipGradeSnapshots.renderGrade(clip, library).gradeK
                if (!grade.stabilization ||
                    grade.stabilizationEngine != com.ritim.ritimcraw.engine.StabilizationGate.ENGINE_IMAGE
                ) continue
                stabAnalyses[sourceId] = imageAnalysisFor(sourceId)
            }
        }
        // (WP 11.3) The ML quality mode: one stage per run, opened lazily on the engine thread.
        val mlSettings = job.mlDenoise?.takeIf { !it.isIdentity }
        val mlStage = if (mlSettings == null) null else mlDenoiser?.let { com.ritim.ritimcraw.ml.MlDenoiseStage(it, mlSettings) }
        val startedNs = System.nanoTime()
        val outcome: Result<Unit> = suspendCoroutine { cont ->
            try {
                engine.execute {
                    activeGraph = com.ritim.ritimcraw.ml.MlDenoiseStage.graph(baseGraph, mlSettings, mlStage)
                    val res = try {
                        while (true) {
                            try {
                                exportOnce(ref, partial, onProgress, run, stabAnalyses, delivery)
                                break
                            } catch (e: VideoConfigRejected) {
                                // E1b: the encoder refused the plan's format in
                                // start(), before any frame. AT MOST ONE plan-fix
                                // retry with a fresh writer; otherwise the job
                                // fails with the encoder's own reason. (The
                                // timeline has no Surface path, so no Surface->CPU
                                // step precedes it.)
                                if (run == null || !run.fixAfterRejection(e.message ?: "rejected")) throw e
                                ExportStaging.discard(partial)
                            }
                        }
                        if (ExportStaging.finalize(partial, out)) {
                            Result.success(Unit)
                        } else {
                            ExportStaging.discard(partial)
                            Result.failure<Unit>(
                                IllegalStateException(
                                    kotlinMessage(
                                        Mp4ExportErrors.STAGE_FINALIZE,
                                        "the finished movie could not be moved",
                                        "check free space and retry",
                                    )
                                )
                            )
                        }
                    } catch (e: Throwable) {
                        ExportStaging.discard(partial)
                        Result.failure<Unit>(e)
                    } finally {
                        activeGraph = baseGraph
                        mlStage?.close()
                    }
                    cont.resume(res)
                }
            } catch (e: RejectedExecutionException) {
                cont.resume(
                    Result.failure<Unit>(
                        IllegalStateException(
                            kotlinMessage(
                                "open",
                                "export engine unavailable",
                                "retry the export",
                            )
                        )
                    )
                )
            }
        }
        val wallMs = (System.nanoTime() - startedNs) / 1_000_000L
        return outcome.fold(
            onSuccess = {
                job.copy(
                    state = State.DONE,
                    detail = out.name,
                    report = run?.plan?.let { ExportReport.from(it, run, out.length().takeIf { n -> n > 0 }, wallMs) }
                        ?.let { r -> if (mlSettings == null) r else withMl(r, mlStage) },
                )
            },
            onFailure = { e -> job.copy(state = State.FAILED, detail = e.message) },
        )
    }

    /** (WP 11.3) [r] with the ML quality mode's record: backend + delegated ops, or why it did not run. */
    private fun withMl(r: ExportReport, stage: com.ritim.ritimcraw.ml.MlDenoiseStage?): ExportReport {
        if (stage == null) return r.copy(mlNote = "no ML runtime is wired in this build")
        val ml = stage.run() ?: return r.copy(mlNote = "no frame reached the selected clips")
        // (WP 13.2) The denoise ran inside the clip develop: its own "ml" stage, out of develop.
        val stages = r.stageTimings?.carvedOut(ExportStage.ML, ExportStage.DEVELOP, stage.denoiseNanos / 1_000_000.0)
        return r.copy(
            mlBackend = ml.backend, mlDelegatedOps = ml.delegatedOps, mlTotalOps = ml.totalOps, mlNote = ml.note,
            stageTimings = stages,
        )
    }

    /** One whole-pipeline attempt: plan, walk, encode, finish, release. */
    private fun exportOnce(
        ref: TimelineRef,
        partial: File,
        onProgress: ((framesDone: Int, framesTotal: Int) -> Unit)?,
        planRun: ExportPlanRun? = null,
        stabAnalyses: Map<String, String?> = emptyMap(),
        delivery: HdrDelivery = HdrDelivery.NONE,
    ) {
        // The snapshot back to a project (row-tolerant parse upstream; a
        // null here is a degraded row — fail honestly, never guess).
        val project = try {
            TimelineStore.parseTimeline(ref.projectJson)
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException(
                kotlinMessage(
                    "plan",
                    "the queued timeline snapshot could not be read",
                    "re-queue the export from the timeline",
                    e.message,
                )
            )
        }
        val plan = TimelineExportPlan.build(
            project = project,
            sources = sources(),
            fpsMeasured = fpsMeasured,
            frameCount = frameCount,
        )
        if (plan.totalFrames <= 0) {
            throw IllegalStateException(
                kotlinMessage(
                    "plan",
                    "the timeline resolves to zero frames (no video clips)",
                    "place a clip on the video track, then retry",
                )
            )
        }
        stageLog?.invoke(
            "timeline plan: frames=${plan.totalFrames} fps=${plan.fps}" + (if (plan.rate.den != 1) " (${plan.rate.num}/${plan.rate.den})" else "") + " " +
                "size=${plan.width}x${plan.height} entries=${plan.entries.size} " +
                "skips=${plan.skips.size} audioSkipped=${plan.audioSkipped}"
        )
        // (WP 1.3, plan D2) A LAYERED project (a second video layer, a solo...) renders through the layered
        // executor; LEGACY (every single-layer project) keeps the walk below untouched, byte for byte.
        val layeredPlan: TimelineRenderPlan? = if (RenderPathSelector.select(project) == RenderPath.LAYERED) {
            TimelineRenderPlan.build(project, TimelineSourceFacts(sources(), fpsMeasured, frameCount))
        } else {
            null
        }
        if (layeredPlan != null) {
            stageLog?.invoke(
                "timeline layered: runs=${layeredPlan.runs.size} " +
                    "maxLayers=${layeredPlan.runs.maxOfOrNull { it.layers.size } ?: 0} " +
                    "skips=${layeredPlan.skips.size} — layered compositor"
            )
        }
        for (s in plan.skips) {
            stageLog?.invoke(
                "timeline skip: clip=${s.clipId} source=${s.sourceId} reason=${s.reason}"
            )
        }
        // (WP 5.2) The project stage: null = not engaged (no project grade) -> the pre-5.2 path, untouched.
        // (WP 5.9) An HDR delivery always runs the stage: its ONE output must be the delivery's.
        val hdr = delivery != HdrDelivery.NONE
        val stagePlan: ProjectStagePlan? =
            if (layeredPlan != null) TimelineColorParams.layeredStagePlan(project, layeredPlan, gradeLibrary(), lutPathFor)
            else TimelineColorParams.stagePlan(project, plan.entries, gradeLibrary(), lutPathFor, force = hdr)
        if (hdr) {
            if (stagePlan == null) throw IllegalStateException(kotlinMessage("plan", "the HDR project stage could not be planned", "retry the export"))
            val how = when {
                stagePlan.film != null -> "project film: the print is placed at the BT.2408 203-nit reference white"
                stagePlan.output.mode == com.ritim.ritimcraw.data.grade2.OutputTransformV2.MODE_OPENDRT ->
                    "OpenDRT at its ${delivery.name} 1000-nit display"
                else -> "legacy Rec.709 output -> its BT.2408 scene-light twin (SDR white = 203 nits)"
            }
            val line = "hdr delivery: ${delivery.name} — 10-bit HEVC Main10, BT.2020/${delivery.name}/limited; output: $how"
            stageLog?.invoke("timeline $line")
            planRun?.note(line)
        }
        if (stagePlan != null) {
            stageLog?.invoke(
                "timeline project grade: nodes=${stagePlan.nodes.size} output=${stagePlan.output.mode} " +
                    "(${stagePlan.outputOrigin}) — clips render in the working space, ONE output transform after the composite"
            )
            stagePlan.notes.forEach { stageLog?.invoke("timeline $it"); planRun?.note(it) }
        } else if (ProjectGrades.readOnly(project)) {
            stageLog?.invoke("timeline project grade: unreadable — not rendered (each clip keeps its own output)")
        }
        // (WP 6.3) The run's film tables (uploaded once per pair, released at the end). The project film's
        // arguments: null = no project film, or it cannot run (noted).
        val films = FilmRunTables(filmLuts, projectStage) { note ->
            stageLog?.invoke("timeline $note")
            planRun?.note(note)
        }
        val projectFilm: FilmStageArgs? = stagePlan?.film?.let { films.args(it) }
        // (WP 4.2) The audio leg is prepared BEFORE the writer starts: the writer's
        // track layout (audio track or not) is decided by what can really be mixed.
        val audioPrep: AudioExportPrep? = prepareAudio(project, plan, ref.projectId)
        val audioSession = (audioPrep as? AudioExportPrep.Active)?.session
        if (audioPrep is AudioExportPrep.VideoOnly) {
            // The honest report: a wanted-but-impossible audio leg is a NOTE in the trail
            // (the file is video-only and says why), never a silent drop.
            if (audioPrep.skipped) planRun?.note("audio skipped: ${audioPrep.reason}")
            audioPrep.warnings.take(MAX_AUDIO_WARNINGS).forEach { planRun?.note("audio warning: $it") }
        }
        if (audioSources == null && plan.audioSkipped) {
            stageLog?.invoke("timeline audio: skipped (no audio decoder wired — video track only)")
        }
        // (F4-1) The movie's caption track: EVERY clip's styled cues,
        // flattened in timeline order. The cues are PROJECT-RELATIVE by
        // the model's contract (TimelineClip's CAPTIONS rule — a clip
        // move never shifts them), so flattening is a plain concat: the
        // cue list IS the movie's caption track, the clip only carries
        // the editing handle. Empty = no burn-in call at all (the frame
        // loop's own gate), byte-identical to a pre-captions export.
        val projectCues: List<com.ritim.ritimcraw.data.text.StyledCue> =
            project.clips
                .sortedBy { it.timelineRange.start }
                .flatMap { it.subtitleCues ?: emptyList() }
        if (projectCues.isNotEmpty()) {
            stageLog?.invoke(
                "timeline captions: ${projectCues.size} cue(s) — burn-in on the composed frames"
            )
        }
        // (E5, night D2) A loudness target in the job's settings has
        // nothing to normalize here: the timeline export carries NO
        // audio track in v1 (the mix pass is AUD-05/07, a later
        // milestone), so the honest line says the target was not
        // applied — the report stays without an audioLufs pair, never a
        // guessed measurement. When the timeline mix lands, the
        // audio-preparation hook is the Mp4Exporter's shape (plan §4.2's
        // timeline leg); until then a targeted job exports exactly what
        // an untargeted one does, and says so.
        // (E5-B, night G1) The same honesty for the audio shape choices:
        // a rate/channel choice has no PCM to reshape in a v1 timeline
        // export — the honest line says so, and the report carries no
        // output audio shape.
        val settings = planRun?.settings
        val audioNote = if (audioSession != null) {
            "the timeline mix has no loudness/shape pass yet — fixed 48 kHz stereo AAC"
        } else {
            "timeline has no audio track in this export"
        }
        if (settings?.loudnessTargetLufs != null) {
            stageLog?.invoke("timeline loudness: not applied ($audioNote)")
            planRun?.note("loudness: not applied ($audioNote)")
        }
        if (settings?.audioSampleRateHz != null || settings?.audioChannels != null) {
            stageLog?.invoke("timeline audio shape: not applied ($audioNote)")
            planRun?.note("audio shape: not applied ($audioNote)")
        }

        // (WP 2.5) The gap frame: the project background. Black keeps the old
        // packed Y=16 frame byte for byte; a colour is converted once the
        // converter is resolved (below), through the same RGB -> I420 seam.
        var black = blackI420(plan.width, plan.height)
        val rawWriter = try {
            when {
                planRun?.settings?.codec == ExportCodec.PRORES -> proResWriterFactory()
                // (WP 8.3) APV: the OpenAPV writer when that is the verdict, else the MediaCodec writer (P210 mode).
                planRun?.settings?.codec == ExportCodec.APV && ApvEncoderRegistry.software() -> apvSoftWriterFactory()
                else -> writerFactory()
            }
        } catch (e: Throwable) {
            audioSession?.close()
            films.close()
            throw e
        }
        // (WP 4.2) The video loop talks to [writer]; with audio it is the lock-step
        // decorator whose feeder writes the mix into the RAW writer's audio track.
        val audioFeeder = audioSession?.newFeeder { ptsUs, pcm -> rawWriter.writeAudioBlock(ptsUs, pcm) }
        val writer: Mp4MediaWriter =
            if (audioFeeder != null) AudioInterleavingWriter(rawWriter, audioFeeder) else rawWriter
        // (BUG-05) The converter the walk runs: the constructor's injected
        // seam when present (JVM tests — never replaced), else the
        // factory's pick from the resolved plan's color standard. SDR and
        // plan-less (settings-less) timelines resolve BT.709 —
        // byte-identical to every pre-BUG-05 timeline export; a
        // BT.2020-tagged plan (HLG) resolves BT.2020.
        var effectiveConverter: RgbToI420 = converter ?: converterFactory(1)
        try {
            if (planRun != null) {
                // E1b: the project fps and the timeline's output size are the
                // plan's inputs (never settings).
                // G4 (E2 wiring): the HLG gate's probed facts for THIS
                // timeline's shape, the same fold the per-clip export runs
                // (null when the request is not HLG or the facts are empty
                // — the E1 wall then stands, today's behavior).
                val ctx = if (hdr) {
                    // (WP 5.9) The delivery's gate (HLG or HDR10), the library export's same probe fold;
                    // the 10-bit render path exists here (the project stage's 16-bit signal).
                    HdrDelivery.context(delivery, planRun.currentFacts(), plan.width, plan.height, plan.rate.value, apiLevel())
                } else {
                    val hlgGate = if (planRun.current.dynamicRange == ExportDynamicRange.HLG) {
                        val facts = planRun.currentFacts()
                        if (facts.isEmpty()) null else HevcProbeSource.fromFacts(
                            facts, plan.width, plan.height, plan.rate.value, apiLevel(),
                        )
                    } else {
                        null
                    }
                    ExportContext(tenBitPathAvailable = false, hlgGate = hlgGate)
                }
                val ep = planRun.planFor(plan.width, plan.height, plan.rate.value, ctx)
                planRun.durationSec = plan.rate.frameToSeconds(plan.totalFrames.toDouble())
                if (!ep.ok) throw IllegalStateException(ep.errorMessage())
                if (hdr && !HdrDelivery.planDelivers(ep, delivery)) {
                    // Never a silent SDR file for an HDR project: the SDR fallback is the user's choice,
                    // confirmed BEFORE the export is queued (the timeline's export button).
                    throw IllegalStateException(
                        kotlinMessage(
                            "plan",
                            "this device cannot encode the project's ${delivery.name} delivery as 10-bit HEVC " +
                                "at ${plan.width}x${plan.height} (resolved ${ep.effective.dynamicRange} ${ep.bitDepth}-bit ${ep.mime})",
                            "export again and confirm the 709 SDR fallback, or set the project delivery to 709 SDR",
                        )
                    )
                }
                if (hdr) writer.requestTenBitBufferInput()
                // (BUG-05) The plan resolved: the converter now carries the
                // plan's OWN color standard (BT.2020 weights for the
                // BT.2020-tagged HLG tags; BT.709 for SDR, byte-identical).
                effectiveConverter = converter ?: converterFactory(ep.colorTags.colorStandard)
                writer.expectVideoConfig()
                writer.configureVideo(ep)
            }
            // Video-only: 0/0 sample rate/channels (the writer contract); with the
            // audio leg active: the mix's 48 kHz stereo (AAC-LC at the plan's kbps).
            writer.start(
                partial.absolutePath, plan.width, plan.height,
                0,
                audioSession?.mixRateHz ?: 0,
                audioSession?.channels ?: 0,
            )
            if (audioSession != null) {
                planRun?.audioOutSampleRateHz = audioSession.mixRateHz
                planRun?.audioOutChannels = audioSession.channels
            }
            planRun?.encoder = writer.encoderIdentity()
            if (plan.backgroundRgb != 0) {
                black = convertFrame(effectiveConverter, solidRgb(plan.width, plan.height, plan.backgroundRgb), plan.width, plan.height)
                    .i420.copyOf()
            }
            // Open-once cache: a source placed N times opens ONCE. The
            // handles map also REMEMBERS failures (-1 sentinel), the
            // geometry map holds each opened source's session info.
            val handles = HashMap<String, Long>()
            val geometry = HashMap<String, Mp4SessionInfo>()
            // (WP 3.3) Each clip's transform, decoded once (missing -> FILL,
            // the legacy geometry); the canvas buffer the compositor path
            // reuses for every frame of the export (allocated on first use).
            val transforms = project.clips.associate { it.id to ClipTransformWire.decode(it.transform) }
            // (WP 5.1, D14) Each clip's grade: its OWN snapshot, rendered with the full v2 chain (the
            // library export's exact parameters — see [clipRenderInputs]); resolved once per clip.
            val library = gradeLibrary()
            val clipGrades = HashMap<String, ClipRenderInputs>()
            // Per-source pts, only for clips whose exposure lane is not empty (the lane's time axis).
            val sourcePts = HashMap<String, LongArray>()
            var canvasBuf: ByteArray? = null
            // (WP 3.2) Decoded stills of this run, by source (null = unreadable).
            val stills = HashMap<String, com.ritim.ritimcraw.data.timeline.StillRaster?>()
            // (WP 5.2) Gap frames under a project grade: the graded black canvas, once (null = plain black).
            val gapRgb: ByteArray? = stagePlan?.takeIf {
                !hdr && plan.entries.any { e -> e is TimelineExportPlan.Entry.Black }
            }?.let { sp ->
                projectStage.projectToDisplay(
                    ShortArray(plan.width * plan.height * 3) { projectStage.blackCode },
                    plan.width, plan.height, sp.chainWire, projectFilm, false,
                ) ?: null.also { stageLog?.invoke("timeline project grade: the gap frame failed — plain black") }
            }
            val gapI420: ByteArray = gapRgb?.let { convertFrame(effectiveConverter, it, plan.width, plan.height).i420 } ?: black
            // (WP 5.9) The HDR tail: 16-bit signal RGB -> captions -> 10-bit 4:2:0 -> the P010 input. SDR never
            // touches any of it.
            val black10: ShortArray? = if (hdr) Yuv10.black(plan.width, plan.height) else null
            val captionOverlay = if (hdr) HdrCaptionOverlay(delivery) else null
            val rgbWriter = writer.takesRgbFrames()
            // (WP 13.2) The walk's stage spans; the totals land on the report (systrace sections only when on).
            val clock = ExportStageClock(ExportStageClock.systraceEnabled())
            fun writeBlack(i: Int) {
                // Every caller is a frame whose render failed (the gap writes its own frame).
                clock.frameDropped()
                clock.span(ExportStage.ENCODE) {
                    if (black10 != null) writer.writeVideoFrame10(pts(i, plan.rate), black10)
                    else writer.writeVideoFrame(pts(i, plan.rate), black)
                }
            }
            fun writeHdr(rgb16: ShortArray, i: Int) {
                val burn = captionBurnIn
                if (burn != null && projectCues.isNotEmpty() && SubtitleGrid.cuesAt(projectCues, i, plan.rate).isNotEmpty()) {
                    clock.span(ExportStage.GRAPHICS) {
                        captionOverlay!!.apply(rgb16, plan.width, plan.height) { buf ->
                            burn(buf, plan.width, plan.height, i, plan.rate, projectCues)
                        }
                    }
                }
                // (WP 8.2) A writer that converts the delivery frame itself (ProRes) takes the 16-bit signal.
                if (rgbWriter && clock.span(ExportStage.ENCODE) {
                        writer.writeVideoFrameRgb16(pts(i, plan.rate), rgb16, plan.width, plan.height)
                    }
                ) return
                val yuv10 = clock.span(ExportStage.YUV) { Yuv10.fromRgb16(rgb16, plan.width, plan.height) }
                clock.span(ExportStage.ENCODE) { writer.writeVideoFrame10(pts(i, plan.rate), yuv10) }
            }
            // (WP 8.2) The SDR delivery frame: the RGB itself to a writer that converts it (ProRes), else the
            // converter's I420 exactly as before.
            fun writeSdr(rgb: ByteArray, i: Int) {
                if (rgbWriter && clock.span(ExportStage.ENCODE) {
                        writer.writeVideoFrameRgb(pts(i, plan.rate), rgb, plan.width, plan.height)
                    }
                ) return
                val i420 = clock.span(ExportStage.YUV) { convertFrame(effectiveConverter, rgb, plan.width, plan.height).i420 }
                clock.span(ExportStage.ENCODE) { writer.writeVideoFrame(pts(i, plan.rate), i420) }
            }
            val gapRgb16: ShortArray? = if (hdr && plan.entries.any { e -> e is TimelineExportPlan.Entry.Black }) {
                projectStage.projectToHdr(
                    ShortArray(plan.width * plan.height * 3) { projectStage.blackCode },
                    plan.width, plan.height, stagePlan?.chainWire, projectFilm, false, 0, delivery,
                ) ?: null.also { stageLog?.invoke("timeline hdr: the gap frame failed — plain black") }
            } else {
                null
            }
            val gap10: ShortArray? = gapRgb16?.let { Yuv10.fromRgb16(it, plan.width, plan.height) } ?: black10
            var workCanvas: ShortArray? = null
            try {
                var done = 0
                onProgress?.invoke(0, plan.totalFrames)
                clock.startLoop()
                if (layeredPlan != null) {
                    // (WP 1.3) The layered walk: every output frame composed by the executor, then the same
                    // caption / YUV / P010 tail as the walk below. A failed frame is black (logged).
                    val sp = stagePlan ?: throw IllegalStateException(
                        kotlinMessage("plan", "the layered project stage could not be planned", "retry the export"),
                    )
                    val layered = openLayered(
                        layeredPlan, project, library, films, stabAnalyses,
                        LayeredOutput(sp.chainWire, projectFilm, delivery),
                        clock = clock,
                    )
                    try {
                        for (i in 0 until plan.totalFrames) {
                            when (val o = layered.renderOutputFrame(done)) {
                                is LayeredFrameOutcome.Hdr -> writeHdr(o.rgb16, done)
                                is LayeredFrameOutcome.Sdr -> {
                                    val burn = captionBurnIn
                                    if (burn != null && projectCues.isNotEmpty()) {
                                        clock.span(ExportStage.GRAPHICS) {
                                            burn(o.rgb, plan.width, plan.height, done, plan.rate, projectCues)
                                        }
                                    }
                                    writeSdr(o.rgb, done)
                                }
                                is LayeredFrameOutcome.Failed -> {
                                    stageLog?.invoke("timeline layered: frame=$done ${o.reason} — black")
                                    writeBlack(done)
                                }
                            }
                            done++
                            onProgress?.invoke(done, plan.totalFrames)
                        }
                    } finally {
                        layered.close()
                    }
                }
                for (entry in if (layeredPlan != null) emptyList() else plan.entries) {
                    when (entry) {
                        is TimelineExportPlan.Entry.Black -> {
                            if (hdr) {
                                // (WP 5.9) The graded gap in the delivery's signal; a cue-covered frame burns
                                // its captions on a copy.
                                val burn = captionBurnIn
                                for (i in 0 until entry.frameCount) {
                                    if (burn != null && projectCues.isNotEmpty() &&
                                        SubtitleGrid.cuesAt(projectCues, done, plan.rate).isNotEmpty()
                                    ) {
                                        writeHdr(gapRgb16?.copyOf() ?: ShortArray(plan.width * plan.height * 3), done)
                                    } else {
                                        clock.span(ExportStage.ENCODE) { writer.writeVideoFrame10(pts(done, plan.rate), gap10!!) }
                                    }
                                    done++
                                    onProgress?.invoke(done, plan.totalFrames)
                                }
                                continue
                            }
                            // (F4-1) The caption track rides the BLACK
                            // runs too: a cue whose window covers a gap
                            // frame paints on the gap's own frame — the
                            // movie's caption track, every output frame
                            // the same rule. The packed black I420 is
                            // converted from RGB first (a fresh solid
                            // Y=16 frame), painted, converted back — the
                            // straight-black fast path stays for cueless
                            // projects (byte-identical, no allocation).
                            val burnIn = captionBurnIn
                            val cueCovered = burnIn != null && projectCues.isNotEmpty() &&
                                SubtitleGrid.cuesAt(projectCues, done, plan.rate).isNotEmpty()
                            if (!cueCovered) {
                                for (i in 0 until entry.frameCount) {
                                    clock.span(ExportStage.ENCODE) { writer.writeVideoFrame(pts(done, plan.rate), gapI420) }
                                    done++
                                    onProgress?.invoke(done, plan.totalFrames)
                                }
                            } else {
                                // The slow-but-honest path: per-frame RGB
                                // paint for the frames whose cues show,
                                // straight black write for the rest.
                                var f = 0
                                while (f < entry.frameCount) {
                                    if (SubtitleGrid.cuesAt(projectCues, done, plan.rate).isNotEmpty()) {
                                        // (WP 5.2) graded gap under a project grade, else (WP 2.5) the project background
                                        val rgb = gapRgb?.copyOf() ?: if (plan.backgroundRgb != 0) {
                                            solidRgb(plan.width, plan.height, plan.backgroundRgb)
                                        } else {
                                            ByteArray(plan.width * plan.height * 3).also { java.util.Arrays.fill(it, 16.toByte()) }
                                        }
                                        clock.span(ExportStage.GRAPHICS) { burnIn!!(rgb, plan.width, plan.height, done, plan.rate, projectCues) }
                                        writeSdr(rgb, done)
                                    } else {
                                        clock.span(ExportStage.ENCODE) { writer.writeVideoFrame(pts(done, plan.rate), gapI420) }
                                    }
                                    done++
                                    f++
                                    onProgress?.invoke(done, plan.totalFrames)
                                }
                            }
                        }
                        is TimelineExportPlan.Entry.Still -> {
                            done = writeStill(
                                entry, stills, transforms, plan, projectCues,
                                effectiveConverter, writer, black, done, onProgress, stagePlan, projectFilm,
                                delivery,
                            )
                        }
                        is TimelineExportPlan.Entry.Clip -> {
                            val handle = openCached(handles, geometry, entry.sourceId)
                            if (handle == null) {
                                // Failed open: the entry's frames render
                                // BLACK (the honest-completion rule — the
                                // entry's span is never skipped, the
                                // movie keeps its length and timing).
                                for (i in 0 until entry.frameCount) {
                                    writeBlack(done)
                                    done++
                                    onProgress?.invoke(done, plan.totalFrames)
                                }
                                continue
                            }
                            val inputs = clipGrades.getOrPut(entry.clipId) {
                                clipRenderInputs(project.clip(entry.clipId), entry.clipId, entry.sourceId, library, stagePlan != null, films)
                            }
                            // (WP 6.3/6.5) The clip film (null = none / cannot run) and D5: a clip with its own
                            // film skips the project film; any film -> the display-encode output.
                            val clipFilm = inputs.film
                            val entryProjectFilm = if (clipFilm != null) null else projectFilm
                            var clipFilmFailed = false
                            val grade = inputs.gradeK
                            val lutPath = inputs.lutPath
                            val chainWire = inputs.chainWire
                            val lane = inputs.render.grade.develop.exposureKeys
                            val laneNeutral = ExposureKeyframeUi.laneIsNeutral(lane)
                            val lanePts: LongArray? = if (laneNeutral) null else sourcePts.getOrPut(entry.sourceId) {
                                val n = geometry[entry.sourceId]?.frameCount ?: 0
                                LongArray(n) { session.framePts(handle, it) }
                            }
                            // S7 (brif 2026-11-27): the image engine rides
                            // the renderFrame gyroPath slot as the image
                            // argument (the per-clip pipeline's rule). The
                            // analysis resolves ONCE per source here, BEFORE
                            // the frame loop (the service's urgent ensure runs
                            // through the seam); a grade that asks for the
                            // image engine with no analysis FAILS this entry
                            // honestly (black frames + the stage log), never
                            // a silently unstabilized render.
                            var stabArg: String? = null
                            var stabFailed = false
                            if (com.ritim.ritimcraw.util.FeatureFlags.IMAGE_STABILIZATION_ENABLED &&
                                grade.stabilization &&
                                grade.stabilizationEngine == com.ritim.ritimcraw.engine.StabilizationGate.ENGINE_IMAGE
                            ) {
                                val analysis = stabAnalyses[entry.sourceId]
                                val code = if (analysis == null) 1 else session.loadImageStab(handle, analysis)
                                if (code == 0 && analysis != null) {
                                    stabArg = com.ritim.ritimcraw.engine.WarpResolver.imageArg()
                                } else {
                                    stabFailed = true
                                    stageLog?.invoke(
                                        "timeline stab: source=${entry.sourceId} " +
                                            "the image analysis is not ready (code $code) " +
                                            "— its frames render black"
                                    )
                                }
                            }
                            var lastFrame: Int = -1
                            var lastRgb: ByteArray? = null
                            var lastWorking: ShortArray? = null
                            // (WP 3.3) The clip's placement, once per entry:
                            // null or legacyFill = the old rotate + fill seam.
                            val placement = placementFor(
                                transforms[entry.clipId] ?: ClipTransform.DEFAULT,
                                geometry[entry.sourceId], plan.width, plan.height,
                            )
                            if (placement != null && !placement.legacyFill) {
                                stageLog?.invoke(
                                    "timeline transform: clip=${entry.clipId} " +
                                        "${transforms[entry.clipId]?.mode?.wire} " +
                                        "orient=${placement.effective.degrees}" +
                                        (if (placement.effective.mirror) "m" else "") +
                                        " — canvas compositor"
                                )
                            }
                            // (WP 3.5) Skip the stage plumbing entirely for the
                            // empty graph (no per-frame wrapper either).
                            val stagesActive = !activeGraph.isIdentityFor(entry.clipId)
                            for (f in entry.sourceFrames) {
                                if (stabFailed) {
                                    // The entry's frames render black: the
                                    // honest-completion rule (the analysis
                                    // contract: never unstabilized by accident).
                                    writeBlack(done)
                                    done++
                                    onProgress?.invoke(done, plan.totalFrames)
                                    continue
                                }
                                if (stagePlan != null || clipFilm != null) {
                                    // (WP 5.2) The project stage path: working frame -> POST_CLIP ->
                                    // working composite -> POST_COMPOSITE -> project nodes + ONE output.
                                    // (WP 6.3) A clip film runs on the working frame right after the clip's
                                    // nodes (before POST_CLIP and the composite, plan D4); a clip film alone
                                    // (no project grade) takes this path too, with no project nodes.
                                    val gi = geometry[entry.sourceId]
                                    val working = if (f == lastFrame && lastWorking != null) {
                                        lastWorking
                                    } else {
                                        val frameGrade = if (laneNeutral) grade
                                        else ExposureKeyframeUi.gradeAtFrame(grade, lane, f, lanePts)
                                        val w = clock.span(ExportStage.DEVELOP) {
                                            renderWorking(handle, f, frameGrade, lutPath, stabArg, inputs, entry.clipId)
                                        }
                                        // (WP 6.4) The real frame dims (the spatial passes) and the output
                                        // frame index (the grain).
                                        val dims = placement?.takeIf { p ->
                                            w != null && p.bufferWidth > 0 && w.size == p.bufferWidth * p.bufferHeight * 3
                                        }?.let { it.bufferWidth to it.bufferHeight }
                                        // (WP 13.2) The clip film + POST_CLIP count as the clip's develop (as on the
                                        // layered path, where the session runs them inside develop).
                                        val tPost = clock.begin(ExportStage.DEVELOP)
                                        if (w != null && clipFilm != null && !clipFilmFailed &&
                                            !projectStage.applyFilm(w, dims?.first ?: (w.size / 3), dims?.second ?: 1, clipFilm, done)
                                        ) {
                                            clipFilmFailed = true
                                            stageLog?.invoke("timeline film: clip=${entry.clipId} the film stage failed — rendered without it")
                                        }
                                        if (w != null && stagesActive) {
                                            activeGraph.runPostClip(
                                                entry.clipId,
                                                StageFrame.Working16(w, dims?.first ?: gi?.width ?: 0, dims?.second ?: gi?.height ?: 0),
                                            )
                                        }
                                        clock.end(ExportStage.DEVELOP, tPost)
                                        lastFrame = if (w == null) -1 else f
                                        lastWorking = w
                                        w
                                    }
                                    val canvas = workCanvas
                                        ?: ShortArray(plan.width * plan.height * 3).also { workCanvas = it }
                                    val composed = if (working == null || placement == null) {
                                        false
                                    } else {
                                        clock.span(ExportStage.GEOMETRY) {
                                            CanvasCompositor.composeWorking16(
                                                working, placement.bufferWidth, placement.bufferHeight,
                                                placement, canvas, plan.width, plan.height, projectStage.blackCode,
                                            )
                                        }
                                        if (stagesActive && activeGraph.compositeStages.any { !it.isIdentity }) {
                                            clock.span(ExportStage.PROJECT) {
                                                activeGraph.runPostComposite(StageFrame.Working16(canvas, plan.width, plan.height))
                                            }
                                        }
                                        true
                                    }
                                    if (hdr) {
                                        // (WP 5.9) The ONE output at the delivery: 16-bit signal -> 10-bit.
                                        val out16 = if (!composed) null else clock.span(ExportStage.PROJECT) {
                                            projectStage.projectToHdr(
                                                canvas, plan.width, plan.height, stagePlan?.chainWire,
                                                entryProjectFilm, clipFilm != null && !clipFilmFailed, done, delivery,
                                            )
                                        }
                                        if (out16 == null) {
                                            stageLog?.invoke(
                                                "timeline render: clip=${entry.clipId} frame=$f hdr project stage " +
                                                    "failed code=${session.code()} stage=${session.stage()} — black"
                                            )
                                            writeBlack(done)
                                        } else {
                                            writeHdr(out16, done)
                                        }
                                        done++
                                        onProgress?.invoke(done, plan.totalFrames)
                                        continue
                                    }
                                    val out: ByteArray? = if (!composed) {
                                        null
                                    } else {
                                        clock.span(ExportStage.PROJECT) {
                                            projectStage.projectToDisplay(
                                                canvas, plan.width, plan.height, stagePlan?.chainWire,
                                                entryProjectFilm, clipFilm != null && !clipFilmFailed, done,
                                            )
                                        }
                                    }
                                    if (out == null) {
                                        stageLog?.invoke(
                                            "timeline render: clip=${entry.clipId} frame=$f project stage " +
                                                "failed code=${session.code()} stage=${session.stage()} — black"
                                        )
                                        writeBlack(done)
                                        done++
                                        onProgress?.invoke(done, plan.totalFrames)
                                        continue
                                    }
                                    val burnInW = captionBurnIn
                                    if (burnInW != null && projectCues.isNotEmpty()) {
                                        burnInW(out, plan.width, plan.height, done, plan.rate, projectCues)
                                    }
                                    writeSdr(out, done)
                                    done++
                                    onProgress?.invoke(done, plan.totalFrames)
                                    continue
                                }
                                val rgb = if (f == lastFrame && lastRgb != null) {
                                    // Repeated source frame (frame-nearest
                                    // mapping repeats): reuse the decoded
                                    // frame — decode once per DISTINCT frame.
                                    // (The warp is per-frame too: a repeated
                                    // source frame repeats its warp verdict.)
                                    lastRgb
                                } else {
                                    // F-16 parity: the lane folds per frame through the SAME pure
                                    // function the library export uses (an empty lane keeps the grade).
                                    val frameGrade = if (laneNeutral) grade
                                    else ExposureKeyframeUi.gradeAtFrame(grade, lane, f, lanePts)
                                    val rendered = clock.span(ExportStage.DEVELOP) {
                                        session.renderFrame(handle, f, frameGrade, lutPath, stabArg, chainWire)
                                    }
                                    if (rendered == null) {
                                        // Mid-render failure: this frame
                                        // renders black, the walk continues
                                        // (the honest-completion rule).
                                        stageLog?.invoke(
                                            "timeline render: clip=${entry.clipId} " +
                                                "frame=$f failed code=${session.code()} " +
                                                "stage=${session.stage()} — black"
                                        )
                                        lastFrame = -1
                                        lastRgb = null
                                        writeBlack(done)
                                        done++
                                        onProgress?.invoke(done, plan.totalFrames)
                                        continue
                                    }
                                    if (stagesActive) {
                                        // POST_CLIP: once per DECODED frame (the
                                        // cached buffer below already carries it).
                                        val gi = geometry[entry.sourceId]
                                        clock.span(ExportStage.DEVELOP) {
                                            activeGraph.runPostClip(
                                                entry.clipId,
                                                StageFrame.Rgb888(rendered, gi?.width ?: 0, gi?.height ?: 0),
                                            )
                                        }
                                    }
                                    lastFrame = f
                                    lastRgb = rendered
                                    rendered
                                }
                                val info = geometry[entry.sourceId]
                                val tGeo = clock.begin(ExportStage.GEOMETRY)
                                val composed: ByteArray = if (placement == null || placement.legacyFill) {
                                    rotateScaleFrame(
                                        rgb,
                                        info?.width ?: 0,
                                        info?.height ?: 0,
                                        info?.orientationDeg ?: 0,
                                        plan.width, plan.height,
                                    ).rgb
                                } else {
                                    val buf = canvasBuf
                                        ?: ByteArray(plan.width * plan.height * 3).also { canvasBuf = it }
                                    CanvasCompositor.composeRgb888(
                                        rgb, placement.bufferWidth, placement.bufferHeight,
                                        placement, buf, plan.width, plan.height, plan.backgroundRgb,
                                    )
                                    buf
                                }
                                clock.end(ExportStage.GEOMETRY, tGeo)
                                val scaled = if (stagesActive && activeGraph.compositeStages.any { !it.isIdentity }) {
                                    // POST_COMPOSITE mutates in place: never the
                                    // cached decode (the fill seam's same-size
                                    // fast path can hand the input back).
                                    val target = if (composed === rgb) composed.copyOf() else composed
                                    clock.span(ExportStage.PROJECT) {
                                        activeGraph.runPostComposite(StageFrame.Rgb888(target, plan.width, plan.height))
                                    }
                                    target
                                } else {
                                    composed
                                }
                                // (F4-1) Caption burn-in: the cues that
                                // cover THIS output frame paint onto the
                                // composed frame, BEFORE the I420
                                // conversion — the packed-write path's
                                // own back seat, one draw call per frame,
                                // never touching the render/rotate/scale
                                // seams above (the chain/slot structure
                                // rule). A project without cues (or a
                                // burnIn seam that is null) skips the
                                // call entirely — byte-identical frames.
                                val burnIn = captionBurnIn
                                if (burnIn != null && projectCues.isNotEmpty()) {
                                    clock.span(ExportStage.GRAPHICS) {
                                        burnIn(
                                            scaled, plan.width, plan.height,
                                            done, plan.rate, projectCues,
                                        )
                                    }
                                }
                                writeSdr(scaled, done)
                                done++
                                onProgress?.invoke(done, plan.totalFrames)
                            }
                        }
                    }
                }
                // (WP 13.2) The walk's stage totals onto the report (+ one stage-log line).
                clock.endLoop()
                clock.frameDone(done)
                val timings = clock.snapshot(if (layeredPlan != null) "layered" else "timeline")
                planRun?.stageTimings = timings
                stageLog?.invoke(timings.line(plan.rate.value))
            } finally {
                // Close only REAL handles: a -1 sentinel is a remembered
                // failure, never an opened session — closing it would hand
                // a bogus handle to native.
                for (h in handles.values) {
                    if (h > 0L) session.close(h)
                }
            }
            if (!writer.finish()) {
                throw IllegalStateException(
                    kotlinMessage(
                        Mp4ExportErrors.STAGE_MUX,
                        "the muxer could not finish the movie",
                        "check free space and retry",
                    )
                )
            }
            if (audioFeeder != null) reportAudio(audioFeeder, audioSession!!, planRun)
        } finally {
            // Cancel, failure and success all land here: the encoders/muxer first, then
            // every audio decoder (the pool + the provider) — nothing leaks.
            try {
                rawWriter.release()
            } finally {
                audioSession?.close()
                films.close()
            }
        }
    }

    /** (WP 1.3) One layered export run: the executor plus what it owns (closed together). */
    private class LayeredRun(
        private val executor: LayeredFrameExecutor,
        private val compositor: LayerCompositor,
        private val sessions: LayerSourceSessions,
    ) : AutoCloseable {
        fun renderOutputFrame(i: Int): LayeredFrameOutcome = executor.renderOutputFrame(i)
        override fun close() {
            try {
                compositor.close()
            } finally {
                sessions.close()
            }
        }
    }

    /**
     * (WP 1.3) Opens the layered executor for [plan] on the engine thread. A compositor that cannot start
     * fails the export honestly (nothing could be drawn); every later per-layer failure is transparent.
     */
    private fun openLayered(
        plan: TimelineRenderPlan,
        project: com.ritim.ritimcraw.data.timeline.TimelineProject,
        library: GradeLibrary,
        films: FilmRunTables,
        stabAnalyses: Map<String, String?>,
        output: LayeredOutput,
        /** (WP 9.1) The stage the executor ends at (a still captures its working frame there). */
        stage: ProjectStageSession = projectStage,
        /** (WP 9.1) False = no title graphics pass (a still capture has no delivery frame to draw on). */
        titles: Boolean = true,
        /** (WP 13.2) The movie walk's stage clock; null = not measured (a still capture). */
        clock: ExportStageClock? = null,
    ): LayeredRun {
        val slots = LayeredFrameExecutor.slotsNeeded(plan)
        val compositor = try {
            layerCompositorFactory(plan.width, plan.height, slots)
        } catch (e: Throwable) {
            throw IllegalStateException(
                kotlinMessage(
                    "compositor",
                    "the layered compositor could not start on this device",
                    "retry the export; a project with one video layer exports without it",
                    e.message,
                ),
            )
        }
        // (WP 3.3) Encoded sources get the decoder budget: peak concurrent compressed sources vs the device's
        // measured budget; past it, software decoders. Plans without encoded sources skip all of it.
        val encodedOf = HashMap<String, Boolean>()
        val isEnc: (String) -> Boolean = { id -> encodedOf.getOrPut(id) { runCatching { isEncoded(id) }.getOrDefault(false) } }
        val streams = HashMap<String, DecoderStream?>()
        val streamOf: (String) -> DecoderStream? = { id ->
            if (streams.containsKey(id)) streams[id] else runCatching { encodedStreamFor(id) }.getOrNull().also { streams[id] = it }
        }
        val allocation = decoderAllocator.allocate(plan, isEnc, streamOf)
        if (allocation.codecBySource.isNotEmpty()) stageLog?.invoke("timeline ${allocation.describe()}")
        val sessions = ExportLayerSessions(
            project, library, films, stabAnalyses, plan.width, plan.height, isEnc, streamOf, allocation,
        )
        val post: ((ShortArray) -> Unit)? = if (activeGraph.compositeStages.any { !it.isIdentity }) {
            { canvas -> activeGraph.runPostComposite(StageFrame.Working16(canvas, plan.width, plan.height)) }
        } else {
            null
        }
        val executor = LayeredFrameExecutor(
            plan = plan,
            sessions = sessions,
            compositor = compositor,
            stage = stage,
            output = output,
            // (WP 5.3) The title graphics pass: only a plan with titles gets one (no titles = null, untouched).
            graphics = titleRasterizer?.takeIf { titles && plan.titles.isNotEmpty() }?.let { r ->
                NativeGraphicsOverStage(output.delivery, TitleGraphicsSource(plan, r, stageLog))
            },
            frameCache = LayerFrameCache(),
            log = stageLog,
            postComposite = post,
            clock = clock,
        )
        return LayeredRun(executor, compositor, sessions)
    }

    /**
     * WP 9.1 (docs/FEATURE_EXPANSION_PLAN.md, [StillRenditionService]): output frame [outputFrame] of the
     * timeline snapshot [ref] as ONE working frame plus the arguments of its project stage. The layered
     * executor's own walk (develop, clip chain, clip film, POST_CLIP, compositor, POST_COMPOSITE) runs and is
     * stopped at the project stage ([StillStageCapture]), so the still's SDR and HDR renditions are both
     * produced from this one frame. Every project goes through the layered executor here — LEGACY
     * ([RenderPathSelector]) is the byte-identity guard of the movie export, and a single-layer plan is the
     * executor's one-layer case. Titles and captions are not drawn on stills (no delivery frame exists at
     * the capture point). Engine thread only (the [export] contract); the frame owns the run's film tables
     * until it is closed.
     */
    internal fun renderStillWorking(
        ref: TimelineRef,
        outputFrame: Int,
        stabAnalyses: Map<String, String?> = emptyMap(),
    ): StillWorkingFrame {
        val project = try {
            TimelineStore.parseTimeline(ref.projectJson)
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException(
                kotlinMessage("plan", "the timeline snapshot could not be read", "export the still again from the timeline", e.message),
            )
        }
        val plan = TimelineRenderPlan.build(project, TimelineSourceFacts(sources(), fpsMeasured, frameCount))
        if (plan.totalFrames <= 0) {
            throw IllegalStateException(
                kotlinMessage("plan", "the timeline resolves to zero frames (no video clips)", "place a clip on the video track, then retry"),
            )
        }
        val i = outputFrame.coerceIn(0, plan.totalFrames - 1)
        stageLog?.invoke("timeline still: frame=$i path=${RenderPathSelector.select(project)} — layered executor, stopped at the project stage")
        val library = gradeLibrary()
        val sp = TimelineColorParams.layeredStagePlan(project, plan, library, lutPathFor)
            ?: throw IllegalStateException(kotlinMessage("plan", "the still's project stage could not be planned", "retry the export"))
        sp.notes.forEach { stageLog?.invoke("timeline still $it") }
        val films = FilmRunTables(filmLuts, projectStage) { note -> stageLog?.invoke("timeline still $note") }
        try {
            val capture = StillStageCapture(projectStage)
            val layered = openLayered(
                plan, project, library, films, stabAnalyses,
                LayeredOutput(sp.chainWire, sp.film?.let { films.args(it) }, HdrDelivery.NONE),
                stage = capture, titles = false,
            )
            val outcome = try {
                layered.renderOutputFrame(i)
            } finally {
                layered.close()
            }
            val got = capture.captured
            if (outcome is LayeredFrameOutcome.Failed || got == null) {
                val why = (outcome as? LayeredFrameOutcome.Failed)?.reason ?: "the project stage was not reached"
                throw IllegalStateException(kotlinMessage("compose", "output frame $i could not be composed ($why)", "retry the export"))
            }
            return StillWorkingFrame(
                got.working, plan.width, plan.height, got.chainWire, got.film, got.displayEncode, got.frameIndex,
                orientationDeg = 0,
                onClose = { films.close() },
            )
        } catch (e: Throwable) {
            films.close()
            throw e
        }
    }

    /**
     * (WP 1.3) The layered export's sources: the legacy walk's open-once cache (remembered failures), the
     * clip's own render inputs in the WORKING space, the exposure lane, the image-stab gate, the clip film
     * and POST_CLIP — every clip layer as Working16 in its coded buffer size. Stills decode once per source
     * (display codes -> working through the inverse OETF). A null return = transparent layer.
     */
    private inner class ExportLayerSessions(
        private val project: com.ritim.ritimcraw.data.timeline.TimelineProject,
        private val library: GradeLibrary,
        private val films: FilmRunTables,
        private val stabAnalyses: Map<String, String?>,
        private val canvasW: Int,
        private val canvasH: Int,
        private val isEnc: (String) -> Boolean,
        private val streamOf: (String) -> DecoderStream?,
        private val allocation: DecoderAllocator.Allocation,
    ) : LayerSourceSessions {
        /** (WP 3.3) The session holding an encoded source's handle (every other source: the native [session]). */
        private val owners = HashMap<String, Mp4Session>()
        private val encodedFds = ArrayList<Int>()
        private val handles = HashMap<String, Long>()
        private val geometry = HashMap<String, Mp4SessionInfo>()
        private val inputs = HashMap<String, ClipRenderInputs>()
        private val stabArgs = HashMap<String, String?>()
        private val stabFailed = HashSet<String>()
        private val filmFailed = HashSet<String>()
        private val sourcePts = HashMap<String, LongArray>()
        private val stills = HashMap<String, com.ritim.ritimcraw.data.timeline.StillRaster?>()

        private fun sessionOf(sourceId: String): Mp4Session = owners[sourceId] ?: session

        /** The source's open handle: native through the legacy open-once cache, encoded through the budget. */
        private fun openSource(sourceId: String): Long? {
            if (!isEnc(sourceId)) return openCached(handles, geometry, sourceId)
            handles[sourceId]?.let { return if (it > 0L) it else null }
            val opened = decoderAllocator.openWithFallback(
                sourceId, allocation.codecFor(sourceId), streamOf(sourceId),
                open = { codec -> openEncoded(sourceId, codec) },
                log = stageLog,
            )
            if (opened == null) {
                handles[sourceId] = -1L
                return null
            }
            owners[sourceId] = opened.first
            handles[sourceId] = opened.second.handle
            geometry[sourceId] = opened.second
            return opened.second.handle
        }

        private fun openEncoded(sourceId: String, codec: String?): DecoderAllocator.Attempt<Pair<Mp4Session, Mp4SessionInfo>> {
            val fd = sourceFdFor(sourceId)
            if (fd < 0) {
                stageLog?.invoke("timeline open: source=$sourceId unavailable (no fd) — transparent layer")
                return DecoderAllocator.Attempt(null)
            }
            val s = encodedSessionFor(sourceId, codec)
            val info = s.open(fd)
            if (info == null || info.handle <= 0L) {
                closeFd(fd)
                stageLog?.invoke(
                    "timeline open: encoded source=$sourceId failed" + (codec?.let { " on $it" } ?: "") +
                        " detail=${s.detail()} — transparent layer",
                )
                return DecoderAllocator.Attempt(null, s.openErrorCode())
            }
            if (codec != null) stageLog?.invoke("timeline open: encoded source=$sourceId decoder $codec")
            // The session decodes from its own dup; the original stays open until close (the audio-dup contract).
            encodedFds += fd
            return DecoderAllocator.Attempt(s to info)
        }

        private fun closeFd(fd: Int) {
            runCatching { android.os.ParcelFileDescriptor.adoptFd(fd).close() }
        }

        override fun develop(clipId: String, sourceId: String, sourceFrame: Int, outputFrame: Int): LayerFrame? {
            val handle = openSource(sourceId) ?: return null
            val info = geometry[sourceId] ?: return null
            val session = sessionOf(sourceId)
            if (clipId in stabFailed) return null
            val inp = inputs.getOrPut(clipId) {
                clipRenderInputs(project.clip(clipId), clipId, sourceId, library, true, films)
            }
            val grade = inp.gradeK
            if (!stabArgs.containsKey(clipId)) {
                var arg: String? = null
                if (com.ritim.ritimcraw.util.FeatureFlags.IMAGE_STABILIZATION_ENABLED &&
                    grade.stabilization &&
                    grade.stabilizationEngine == com.ritim.ritimcraw.engine.StabilizationGate.ENGINE_IMAGE
                ) {
                    val analysis = stabAnalyses[sourceId]
                    val code = if (analysis == null) 1 else session.loadImageStab(handle, analysis)
                    if (code == 0 && analysis != null) {
                        arg = com.ritim.ritimcraw.engine.WarpResolver.imageArg()
                    } else {
                        stabFailed.add(clipId)
                        stageLog?.invoke(
                            "timeline stab: source=$sourceId the image analysis is not ready (code $code) " +
                                "— layer clip=$clipId is transparent",
                        )
                        return null
                    }
                }
                stabArgs[clipId] = arg
            }
            val lane = inp.render.grade.develop.exposureKeys
            val frameGrade = if (ExposureKeyframeUi.laneIsNeutral(lane)) {
                grade
            } else {
                val lanePts = sourcePts.getOrPut(sourceId) { LongArray(info.frameCount) { session.framePts(handle, it) } }
                ExposureKeyframeUi.gradeAtFrame(grade, lane, sourceFrame, lanePts)
            }
            val w = renderWorking(handle, sourceFrame, frameGrade, inp.lutPath, stabArgs[clipId], inp, clipId, session)
            if (w == null) {
                stageLog?.invoke(
                    "timeline render: clip=$clipId frame=$sourceFrame failed code=${session.code()} " +
                        "stage=${session.stage()} — transparent layer",
                )
                return null
            }
            if (w.size != info.width * info.height * 3) {
                stageLog?.invoke("timeline render: clip=$clipId working frame does not match ${info.width}x${info.height}")
                return null
            }
            var filmed = false
            val film = inp.film
            if (film != null && clipId !in filmFailed) {
                if (projectStage.applyFilm(w, info.width, info.height, film, outputFrame)) {
                    filmed = true
                } else {
                    filmFailed.add(clipId)
                    stageLog?.invoke("timeline film: clip=$clipId the film stage failed — rendered without it")
                }
            }
            if (activeGraph.postClip(clipId).any { !it.isIdentity }) {
                activeGraph.runPostClip(clipId, StageFrame.Working16(w, info.width, info.height))
            }
            return LayerFrame(
                w, info.width, info.height,
                SourceFrame(
                    width = info.width,
                    height = info.height,
                    applied = SourceOrientation.IDENTITY,
                    metadata = SourceOrientation.fromDegrees(info.orientationDeg),
                ),
                filmed,
            )
        }

        override fun still(clipId: String, sourceId: String): LayerFrame? {
            val raster = if (stills.containsKey(sourceId)) {
                stills[sourceId]
            } else {
                val decoded = try {
                    stillFor?.invoke(sourceId, canvasW, canvasH)
                } catch (e: Throwable) {
                    null
                }
                stills[sourceId] = decoded
                if (decoded == null) {
                    stageLog?.invoke("timeline still: source=$sourceId could not be decoded — transparent layer")
                }
                decoded
            } ?: return null
            val n = raster.width * raster.height * 3
            val rgb = raster.rgb.copyOf(n)
            if (activeGraph.postClip(clipId).any { !it.isIdentity }) {
                activeGraph.runPostClip(clipId, StageFrame.Rgb888(rgb, raster.width, raster.height))
            }
            val working = projectStage.displayToWorking(rgb) ?: return null
            return LayerFrame(working, raster.width, raster.height, raster.sourceFrame)
        }

        override fun close() {
            for ((id, h) in handles) if (h > 0L) sessionOf(id).close(h)
            encodedFds.forEach(::closeFd)
            encodedFds.clear()
        }
    }

    /**
     * (WP 5.2) One clip frame as a 16-bit working frame. A session without the working door falls back to
     * its display render read back through the inverse Rec.709 OETF (logged once per clip).
     */
    private val workingFallbackLogged = HashSet<String>()

    private fun renderWorking(
        handle: Long, f: Int, grade: GradeK, lutPath: String?, stabArg: String?,
        inputs: ClipRenderInputs, clipId: String,
        /** (WP 3.3) The session holding [handle] (the layered walk's encoded sources have their own). */
        s: Mp4Session = session,
    ): ShortArray? {
        s.renderFrameWorking(handle, f, grade, lutPath, stabArg, inputs.workingChainWire)?.let { return it }
        val rgb = s.renderFrame(handle, f, grade, lutPath, stabArg, inputs.workingChainWire) ?: return null
        if (workingFallbackLogged.add(clipId)) {
            stageLog?.invoke("timeline project grade: clip=$clipId no working-frame door — display-referred fallback")
        }
        return projectStage.displayToWorking(rgb)
    }

    /** The library seam the snapshot rules read (live, at run time). */
    private fun gradeLibrary(): GradeLibrary = GradeLibrary.of(
        gradeFor = { id -> libraryGradeFor?.invoke(id) ?: LibraryGrade(gradeFor(id).toClipGradeV2()) },
        lutExists = { id -> lutPathFor(id) != null },
    )

    /**
     * (WP 5.1, D14) One clip's render inputs — the SAME parameters the library export derives from a
     * grade (Mp4Exporter via AppNav: the GradeK view, `lutPathFor(lutId)`, `ExportStore.chainWireFor(v2)`),
     * here from the clip's snapshot. A legacy-renderer snapshot keeps the pre-5.1 flat path (no chain wire).
     * Missing LUTs are bypassed with a stage line (never a failed export).
     */
    private fun clipRenderInputs(
        clip: com.ritim.ritimcraw.data.timeline.TimelineClip?,
        clipId: String,
        sourceId: String,
        library: GradeLibrary,
        working: Boolean = false,
        films: FilmRunTables? = null,
    ): ClipRenderInputs =
        TimelineColorParams.clipInputs(clip, clipId, sourceId, library, lutPathFor, working, stageLog, films)

    /**
     * (WP 4.2) Builds the audio leg: the offline mix session, or the honest video-only
     * outcome. Never throws — an audio problem must not fail the export — and every
     * warning lands in the stage log AND the report's step trail.
     */
    private fun prepareAudio(
        project: com.ritim.ritimcraw.data.timeline.TimelineProject,
        plan: TimelineExportPlan,
        projectId: String? = null,
    ): AudioExportPrep? {
        val factory = audioSources ?: return null
        val prep = try {
            AudioExportPlanner.prepare(
                project = project,
                audio = audioProject(),
                totalFrames = plan.totalFrames,
                fps = plan.fps,
                rate = plan.rate,
                sources = factory(),
                tracks = audioTracks(),
                retimeCache = retimeCacheFor(projectId),
            )
        } catch (e: Throwable) {
            AudioExportPrep.VideoOnly(
                skipped = true,
                reason = "the audio leg could not be prepared (${e.message ?: e.javaClass.simpleName})",
                warnings = emptyList(),
            )
        }
        when (prep) {
            is AudioExportPrep.Active -> {
                val w = prep.session.window
                stageLog?.invoke(
                    "timeline audio: mixing ${prep.session.mixPlan.placed.size} clip(s) " +
                        "${prep.session.mixRateHz} Hz stereo, samples [${w.startSample}, ${w.endSample})"
                )
                prep.session.warnings.forEach { stageLog?.invoke("timeline audio warning: $it") }
            }
            is AudioExportPrep.VideoOnly -> {
                if (prep.skipped) stageLog?.invoke("timeline audio: skipped (${prep.reason}) — video-only")
                prep.warnings.forEach { stageLog?.invoke("timeline audio warning: $it") }
            }
        }
        return prep
    }

    /** Level-safety + warning summary of a finished audio leg, into the log and the report trail. */
    private fun reportAudio(
        feeder: AudioExportFeeder,
        session: AudioExportSession,
        planRun: ExportPlanRun?,
    ) {
        val line = "audio: ${feeder.blocksWritten} blocks, limiter max reduction " +
            "${"%.1f".format(feeder.limiterMaxReductionDb)} dB, clipped ${feeder.clippedSamples}, " +
            "mix failures ${feeder.mixFailures}, failed sources ${session.failedSources.size}"
        stageLog?.invoke("timeline $line")
        planRun?.note(line)
        session.warnings.take(MAX_AUDIO_WARNINGS).forEach { planRun?.note("audio warning: $it") }
    }

    /**
     * The open-once cache: opens [sourceId] on first need, reuses the
     * handle after. A failed open renders the entry's frames BLACK (the
     * caller's continue) with the failure in the stage log — the export
     * completes honestly. The cache REMEMBERS the failure (a source
     * that failed once does not retry per frame): the -1 sentinel reads
     * back as null on a cache hit, so a later entry with the same source
     * takes the black path instead of rendering against a bogus handle.
     * [geometry] receives the session info of every successful open
     * (the per-source rotation/scaling facts, used by the frame loop).
     */
    /**
     * (WP 3.2) Writes one STILL entry: the image is decoded once per source
     * per run ([stillFor]), POST_CLIP runs ONCE on a copy (the cached decode
     * stays clean), the canvas is composed ONCE through [TransformMath.place]
     * + [CanvasCompositor] (the still's buffer is upright — EXIF applied in
     * the decode — so applied == metadata and only a transform override
     * turns it), POST_COMPOSITE runs ONCE, and the I420 conversion runs ONCE
     * for every caption-free frame of the run; only a frame a caption covers
     * is copied, burned and converted on its own. Returns the new frame count.
     */
    private fun writeStill(
        entry: TimelineExportPlan.Entry.Still,
        stills: HashMap<String, com.ritim.ritimcraw.data.timeline.StillRaster?>,
        transforms: Map<String, ClipTransform>,
        plan: TimelineExportPlan,
        projectCues: List<com.ritim.ritimcraw.data.text.StyledCue>,
        converter: RgbToI420,
        writer: Mp4MediaWriter,
        black: ByteArray,
        doneIn: Int,
        onProgress: ((framesDone: Int, framesTotal: Int) -> Unit)?,
        stagePlan: ProjectStagePlan? = null,
        projectFilm: FilmStageArgs? = null,
        delivery: HdrDelivery = HdrDelivery.NONE,
    ): Int {
        var done = doneIn
        val hdr = delivery != HdrDelivery.NONE
        val black10 = if (hdr) Yuv10.black(plan.width, plan.height) else null
        val raster = if (stills.containsKey(entry.sourceId)) {
            stills[entry.sourceId]
        } else {
            val decoded = try {
                stillFor?.invoke(entry.sourceId, plan.width, plan.height)
            } catch (e: Throwable) {
                null
            }
            stills[entry.sourceId] = decoded
            if (decoded == null) {
                stageLog?.invoke(
                    "timeline still: source=${entry.sourceId} could not be decoded — its frames render black"
                )
            }
            decoded
        }
        if (raster == null) {
            for (i in 0 until entry.frameCount) {
                if (black10 != null) writer.writeVideoFrame10(pts(done, plan.rate), black10)
                else writer.writeVideoFrame(pts(done, plan.rate), black)
                done++
                onProgress?.invoke(done, plan.totalFrames)
            }
            return done
        }
        val clipStagesActive = activeGraph.postClip(entry.clipId).any { !it.isIdentity }
        val base = if (clipStagesActive) raster.rgb.copyOf() else raster.rgb
        if (clipStagesActive) {
            activeGraph.runPostClip(entry.clipId, StageFrame.Rgb888(base, raster.width, raster.height))
        }
        val placement = TransformMath.place(
            transforms[entry.clipId] ?: ClipTransform.DEFAULT,
            raster.sourceFrame,
            plan.width.toDouble(),
            plan.height.toDouble(),
        )
        var composed = ByteArray(plan.width * plan.height * 3)
        CanvasCompositor.composeRgb888(
            base, raster.width, raster.height, placement, composed, plan.width, plan.height, plan.backgroundRgb,
        )
        if (activeGraph.compositeStages.any { !it.isIdentity }) {
            activeGraph.runPostComposite(StageFrame.Rgb888(composed, plan.width, plan.height))
        }
        if (hdr) {
            // (WP 5.9) Display-referred still -> working (inverse OETF) -> the stage at the delivery, once.
            val signal = projectStage.displayToWorking(composed)?.let {
                projectStage.projectToHdr(it, plan.width, plan.height, stagePlan?.chainWire, projectFilm, false, done, delivery)
            }
            if (signal == null) stageLog?.invoke("timeline still: clip=${entry.clipId} hdr project stage failed — black")
            val overlay = HdrCaptionOverlay(delivery)
            var yuv: ShortArray? = null
            val burnIn = captionBurnIn
            val rgbWriter = writer.takesRgbFrames()
            for (i in 0 until entry.frameCount) {
                val captioned = signal != null && burnIn != null && projectCues.isNotEmpty() &&
                    SubtitleGrid.cuesAt(projectCues, done, plan.rate).isNotEmpty()
                if (rgbWriter && signal != null) {
                    // (WP 8.2) The writer converts the 16-bit signal itself (ProRes).
                    val rgb16 = if (captioned) {
                        val copy = signal.copyOf()
                        val idx = done
                        overlay.apply(copy, plan.width, plan.height) { buf ->
                            burnIn!!(buf, plan.width, plan.height, idx, plan.rate, projectCues)
                        }
                        copy
                    } else {
                        signal
                    }
                    if (writer.writeVideoFrameRgb16(pts(done, plan.rate), rgb16, plan.width, plan.height)) {
                        done++
                        onProgress?.invoke(done, plan.totalFrames)
                        continue
                    }
                }
                val frame = if (signal == null) {
                    black10!!
                } else if (captioned) {
                    val copy = signal.copyOf()
                    val idx = done
                    overlay.apply(copy, plan.width, plan.height) { buf ->
                        burnIn!!(buf, plan.width, plan.height, idx, plan.rate, projectCues)
                    }
                    Yuv10.fromRgb16(copy, plan.width, plan.height)
                } else {
                    yuv ?: Yuv10.fromRgb16(signal, plan.width, plan.height).also { yuv = it }
                }
                writer.writeVideoFrame10(pts(done, plan.rate), frame)
                done++
                onProgress?.invoke(done, plan.totalFrames)
            }
            return done
        }
        if (stagePlan != null) {
            // (WP 5.2) A still is display-referred (Rec.709 codes): into the working space through the
            // inverse OETF, then the project stage like every other frame.
            val graded = projectStage.displayToWorking(composed)
                ?.let { projectStage.projectToDisplay(it, plan.width, plan.height, stagePlan.chainWire, projectFilm, false, done) }
            if (graded != null) composed = graded
            else stageLog?.invoke("timeline still: clip=${entry.clipId} project stage failed — ungraded")
        }
        stageLog?.invoke(
            "timeline still: clip=${entry.clipId} source=${entry.sourceId} " +
                "${raster.width}x${raster.height} frames=${entry.frameCount} — decoded once, composed once"
        )
        var i420: ByteArray? = null
        val burnIn = captionBurnIn
        val rgbWriter = writer.takesRgbFrames()
        for (i in 0 until entry.frameCount) {
            val captioned = burnIn != null && projectCues.isNotEmpty() &&
                SubtitleGrid.cuesAt(projectCues, done, plan.rate).isNotEmpty()
            if (rgbWriter) {
                // (WP 8.2) The writer converts the RGB itself (ProRes); a captioned frame paints a copy.
                val rgb = if (captioned) composed.copyOf().also { burnIn!!(it, plan.width, plan.height, done, plan.rate, projectCues) } else composed
                if (writer.writeVideoFrameRgb(pts(done, plan.rate), rgb, plan.width, plan.height)) {
                    done++
                    onProgress?.invoke(done, plan.totalFrames)
                    continue
                }
            }
            val frame = if (captioned) {
                val rgb = composed.copyOf()
                burnIn!!(rgb, plan.width, plan.height, done, plan.rate, projectCues)
                convertFrame(converter, rgb, plan.width, plan.height).i420
            } else {
                i420 ?: convertFrame(converter, composed, plan.width, plan.height).i420.also { i420 = it }
            }
            writer.writeVideoFrame(pts(done, plan.rate), frame)
            done++
            onProgress?.invoke(done, plan.totalFrames)
        }
        return done
    }

    private fun openCached(
        handles: HashMap<String, Long>,
        geometry: HashMap<String, Mp4SessionInfo>,
        sourceId: String,
    ): Long? {
        val cached = handles[sourceId]
        if (cached != null) {
            return if (cached > 0L) cached else null
        }
        val fd = sourceFdFor(sourceId)
        if (fd < 0) {
            stageLog?.invoke(
                "timeline open: source=$sourceId unavailable (no fd) — its frames render black"
            )
            handles[sourceId] = -1L
            return null
        }
        val info = session.open(fd)
        if (info == null || info.handle <= 0L) {
            stageLog?.invoke(
                "timeline open: source=$sourceId failed " +
                    "code=${session.code()} stage=${session.stage()} " +
                    "detail=${session.detail()} — its frames render black"
            )
            handles[sourceId] = -1L
            return null
        }
        handles[sourceId] = info.handle
        geometry[sourceId] = info
        return info.handle
    }

    /**
     * (WP 3.3) [transform]'s placement for an opened source ([info]) on the
     * plan's canvas, or null when the geometry is unknown (the legacy seam
     * then fails or renders exactly as before). The export's session renders
     * the CODED orientation, so nothing is applied yet: the metadata
     * orientation (or the transform's override) is applied once, here.
     */
    private fun placementFor(
        transform: ClipTransform,
        info: Mp4SessionInfo?,
        canvasW: Int,
        canvasH: Int,
    ): CanvasPlacement? {
        if (info == null || info.width <= 0 || info.height <= 0) return null
        return TransformMath.place(
            transform,
            SourceFrame(
                width = info.width,
                height = info.height,
                applied = SourceOrientation.IDENTITY,
                metadata = SourceOrientation.fromDegrees(info.orientationDeg),
            ),
            canvasW.toDouble(),
            canvasH.toDouble(),
        )
    }

    /**
     * Output-grid pts (WP 3.0): frame [i] at i * den * 1e6 / num µs — exact Long
     * math from the frame INDEX (never an accumulated duration), so a 29.97
     * movie never drifts; a whole rate is the old i * 1e6 / fps, byte for byte.
     */
    private fun pts(i: Int, rate: com.ritim.ritimcraw.data.timeline.FrameRate): Long = rate.frameToUs(i.toLong())

    /**
     * One frame's rotate + aspect-fill through the seam, plus the debug
     * dual-run (the [convertFrame] pattern — the byte-exactness
     * affordance): the FIRST frame produced by the native path of an
     * export is also computed by the Kotlin reference pair
     * (RotationState.rotateRgb888 + RgbScale.aspectFill, both UNTOUCHED —
     * they stay the export's fallback AND its reference), and the
     * comparison lands in the stage-log sink (a null stageLog means the
     * dual-run never runs, so release exports pay nothing). The native
     * bytes always win: a mismatch is logged, never applied.
     */
    private fun rotateScaleFrame(
        rgb: ByteArray,
        inW: Int,
        inH: Int,
        orientationDeg: Int,
        outW: Int,
        outH: Int,
    ): RgbRotateScaleResult {
        val traced = rotateScale.rotateScale(rgb, inW, inH, orientationDeg, outW, outH)
        if (stageLog != null &&
            RgbToI420Verify.shouldDualRun(nativeRotateScaleSeen, traced.fromNative)
        ) {
            val upright = RotationState.rotateRgb888(rgb, inW, inH, orientationDeg)
            val kt = RgbScale.aspectFill(
                upright.rgb, upright.width, upright.height, outW, outH,
            )
            RgbRotateScaleVerify.line(outW, outH, traced.rgb, kt)?.let { stageLog(it) }
        }
        if (traced.fromNative) nativeRotateScaleSeen++
        return traced
    }

    /** Native-produced rotate+scale frames so far this export (the dual-run counter). */
    private var nativeRotateScaleSeen = 0

    /**
     * One frame's conversion through the seam, plus the debug dual-run
     * (the per-clip export's [ExportPipeline.convertFrame] pattern — the
     * byte-exactness affordance): the FIRST frame produced by the native
     * path of an export is converted by Kotlin too, and the comparison
     * lands in the stage-log sink (a null stageLog means the dual-run
     * never runs, so release exports pay nothing). The native bytes
     * always win: a mismatch is logged, never applied.
     *
     * (BUG-05) [converter] is the walk's resolved converter (the plan's
     * color standard already folded in), and the dual-run's Kotlin oracle
     * converts with the SAME matrix — [NativeRgbToI420]'s own — so a
     * BT.2020 native frame is compared against a BT.2020 Kotlin frame,
     * never a BT.709 oracle that would log a false MISMATCH. An injected
     * fake with no matrix property falls back to BT.709, the pre-BUG-05
     * oracle (the JVM fakes' expected bytes are BT.709's).
     */
    private fun convertFrame(
        converter: RgbToI420,
        rgb: ByteArray,
        width: Int,
        height: Int,
    ): RgbToI420Result {
        val traced = converter.convert(rgb, width, height)
        if (stageLog != null && RgbToI420Verify.shouldDualRun(nativeFramesSeen, traced.fromNative)) {
            val kt = YuvConverter.toI420(
                rgb, width, height,
                (converter as? NativeRgbToI420)?.matrix ?: YuvMatrix.BT709,
            )
            RgbToI420Verify.line(width, height, traced.i420, kt)?.let { stageLog(it) }
        }
        if (traced.fromNative) nativeFramesSeen++
        return traced
    }

    /** Native-produced frames so far this export (the dual-run counter). */
    private var nativeFramesSeen = 0

    private fun failed(
        job: ExportJob,
        stage: String,
        cause: String,
        recovery: String,
        detail: String? = null,
    ): ExportJob = job.copy(
        state = State.FAILED,
        detail = kotlinMessage(stage, cause, recovery, detail),
    )

    private fun kotlinMessage(
        stage: String,
        cause: String,
        recovery: String,
        detail: String? = null,
    ): String {
        val base = "Timeline export failed (stage: $stage): $cause — recovery: $recovery"
        return if (detail.isNullOrBlank()) base else "$base [$detail]"
    }

    companion object {

        /** At most this many audio warnings enter the report's (bounded) step trail. */
        private const val MAX_AUDIO_WARNINGS = 3

        /**
         * The packed black I420 frame (YuvConverter.toI420 layout): Y=16
         * (limited-range black), U=V=128 (neutral chroma).
         */
        /** (WP 2.5) A solid packed RGB888 frame of [rgb] (0xRRGGBB). */
        fun solidRgb(width: Int, height: Int, rgb: Int): ByteArray {
            val out = ByteArray(width * height * 3)
            val r = ((rgb shr 16) and 0xFF).toByte()
            val g = ((rgb shr 8) and 0xFF).toByte()
            val b = (rgb and 0xFF).toByte()
            var i = 0
            while (i < out.size) {
                out[i] = r
                out[i + 1] = g
                out[i + 2] = b
                i += 3
            }
            return out
        }

        fun blackI420(width: Int, height: Int): ByteArray {
            val cw = (width + 1) / 2
            val ch = (height + 1) / 2
            val out = ByteArray(width * height + 2 * cw * ch)
            java.util.Arrays.fill(out, 0, width * height, 16.toByte())
            java.util.Arrays.fill(out, width * height, out.size, 128.toByte())
            return out
        }
    }
}

/**
 * The timeline frame loop's rotate + aspect-fill seam (the [RgbToI420]
 * pattern): the loop calls through this so it stays JVM-testable while
 * production dispatches to the fused native twin. The result carries the
 * bytes' ORIGIN (native vs Kotlin) so the loop's debug dual-run knows when
 * it has a native frame to compare against — without sniffing the
 * implementation. The BYTES are identical either way; that is the seam's
 * whole contract.
 */
fun interface RgbRotateScale {
    /**
     * Rotates [rgb] (packed row-major RGB888, [inW]*[inH]*3, sensor-
     * oriented) upright by [orientationDeg] (0/90/180/270 CW, the
     * session's container orientation) and aspect-fills it to
     * [outW]*[outH] (center-crop cover scale, bilinear). Byte-exact to
     * RotationState.rotateRgb888 followed by RgbScale.aspectFill.
     */
    fun rotateScale(
        rgb: ByteArray,
        inW: Int,
        inH: Int,
        orientationDeg: Int,
        outW: Int,
        outH: Int,
    ): RgbRotateScaleResult
}

/** One rotate + aspect-fill outcome: the bytes plus where they came from. */
class RgbRotateScaleResult(
    /** The upright, output-sized RGB888 frame. */
    val rgb: ByteArray,
    /** True when [rgb] came from the native twin, false from Kotlin. */
    val fromNative: Boolean,
)

/**
 * The production rotate + aspect-fill dispatch (the [RgbRotateScale]
 * seam's default): the fused native twin first (jni_bridge.cpp
 * nativeRgbRotateScale — one bilinear pass, no intermediate upright
 * buffer, reached through NativeSource.jniRgbRotateScale), the unchanged
 * Kotlin pair RotationState.rotateRgb888 + RgbScale.aspectFill as the
 * fallback. The fallback keeps the export working wherever the native
 * entry refuses — a non-NDK build (nativeAvailable false), a malformed
 * request (the native entry's null-return with the error state set; the
 * Kotlin require() then fails the export the same way it always did,
 * never a silent wrong frame).
 *
 * JVM tests never touch this object: the exporter's default is injectable
 * (the rotateScale parameter), and the fakes stay pure.
 */
object NativeRgbRotateScale : RgbRotateScale {

    /** mode 0 = aspect-fill center-crop (the only policy v1 ships). */
    private const val MODE_ASPECT_FILL = 0

    override fun rotateScale(
        rgb: ByteArray,
        inW: Int,
        inH: Int,
        orientationDeg: Int,
        outW: Int,
        outH: Int,
    ): RgbRotateScaleResult {
        if (NativeSource.nativeAvailable) {
            val native = NativeSource.jniRgbRotateScale(
                rgb, inW, inH, orientationDeg, outW, outH, MODE_ASPECT_FILL,
            )
            if (native != null) return RgbRotateScaleResult(native, fromNative = true)
            // A null return with the library loaded is a malformed request
            // (empty frame / short buffer / unknown mode): fall through to
            // Kotlin, whose require() turns it into the export's existing
            // failure mode.
        }
        val upright = RotationState.rotateRgb888(rgb, inW, inH, orientationDeg)
        val scaled = RgbScale.aspectFill(
            upright.rgb, upright.width, upright.height, outW, outH,
        )
        return RgbRotateScaleResult(scaled, fromNative = false)
    }
}

/**
 * Pure decision object for the rotate + scale debug dual-run's LINE (the
 * [RgbToI420Verify] pattern): WHAT to log after the reference pair ran.
 * The WHEN rule is shared — [RgbToI420Verify.shouldDualRun] (the first
 * frame produced by the native path of an export; a Kotlin fallback frame
 * never dual-runs, there is no native output to compare against).
 */
object RgbRotateScaleVerify {

    /**
     * The line logged after a dual-run, or null when nothing should be
     * logged (the sizes differ — a bug that cannot happen: both paths
     * produce outW*outH*3 bytes — but a missing line is better than a
     * crash mid-export).
     */
    fun line(
        width: Int,
        height: Int,
        native: ByteArray,
        kotlin: ByteArray,
    ): String? {
        if (native.size != kotlin.size) return null
        var mismatch = -1
        for (i in native.indices) {
            if (native[i] != kotlin[i]) {
                mismatch = i
                break
            }
        }
        return if (mismatch < 0) {
            "rgbRotateScale dual-run ${width}x$height: native == kotlin (${native.size} bytes)"
        } else {
            "rgbRotateScale dual-run ${width}x$height: MISMATCH at byte $mismatch of ${native.size} " +
                "(native=${native[mismatch]} kotlin=${kotlin[mismatch]})"
        }
    }
}
