package com.ritim.ritimcraw.engine

import com.ritim.ritimcraw.data.GradeK
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * The editor's preview session seam: ONE clip open for the editor's whole
 * lifetime, renders and timestamps through it, a drained close — whatever
 * engine backs the clip. Two implementations:
 *  - [PreviewSession] (MCRAW): the persistent native session, including the
 *    CFA-cached interactive path ([PreviewSession.renderCached]).
 *  - [EncodedPreviewSession] (Mi-Log MP4): [EncodedSource] under the same
 *    single-engine-thread discipline; its renderCached maps onto a plain
 *    render (the encoded engine has no cached re-develop — every render
 *    decodes — so no cache is invented here).
 *
 * The seam is deliberately this narrow: render / renderCached / framePtsUs /
 * frames / close is everything the editor's render pump, transport and
 * playback loop need, so the screen never learns which engine it talks to
 * and both clip kinds get the identical transport.
 */
interface EditorPreviewSession : AutoCloseable {

    /** Frames in the clip (always > 0 after a successful open). */
    val frames: Int

    /**
     * The clip's RECORDED frame size (owner request 2026-11-11 section 2):
     * the first frame's dimensions straight from the source — what the
     * editor shows as the clip's resolution. 0 means "unknown" (the
     * default; a session that cannot know reports it rather than guessing).
     */
    val width: Int get() = 0

    /** Recorded frame height; 0 when unknown (see [width]). */
    val height: Int get() = 0

    /**
     * Container orientation in degrees CW to upright (0/90/180/270), resolved
     * from the clip's metadata (MCRAW screen code / sensorOrientation, or
     * encoded KEY_ROTATION). 0 when unknown.
     */
    val orientationDeg: Int get() = 0

    /**
     * The container's RAW white level (owner request 2026-11-11 section 3):
     * what the clip info sheet shows as "RAW white level". 0 means unknown
     * (the default — the row hides; encoded sessions stay 0, the MCRAW
     * session carries the container's level from the open). This is the
     * FALLBACK calibration shown for identification; the per-frame dynamic
     * levels ride FrameInfo into the develop/DNG calls and never appear
     * here.
     */
    val rawWhiteLevel: Int get() = 0

    /**
     * The NATIVE clip handle behind the session (M4 GPU preview): the
     * identity the GPU preview session's renderFrame dispatch needs to
     * decode the frame's RAW CFA through the bridge's ring buffer — the
     * SAME handle the CPU session renders through. 0 means "no native
     * clip" (the default, the rawWhiteLevel precedent): only
     * [PreviewSession] carries a live handle; [EncodedPreviewSession]
     * inherits 0 and the GPU preview path stays off for encoded clips —
     * the same honest degradation, never a fabricated handle.
     */
    val nativeClipHandle: Long get() = 0L

    /**
     * Renders frame [frameIndex] with [grade], long edge scaled to fit
     * [maxDim]. [lutPath] is the selected .cube's path (null = no LUT —
     * stage 24 bypassed, the old look; COL-07). [gyroPath] is the attached
     * gyro log's path (null = no warp — gyro Phase 5); the ENCODED path has
     * no gyro data and ignores it (the documented skip — stabilization is
     * MCRAW-only). [renderClass] is what the render is FOR (choppy-preview
     * fix 2026-11-13): the MCRAW session's temporal NR gate keys on it
     * ([PreviewTiers.temporalNrAppliesAt] — settle-only), so the playback
     * loop's renders never pay the ~85-107 ms merge whatever tier the
     * quality setting gives them. The default [PreviewTiers.RenderClass.SETTLE]
     * keeps every pre-fix caller (thumbnails, metrics, the timeline) honest
     * and bit-identical. Suspends until done; resumes with the frame or a
     * failure carrying stage + cause + recovery.
     */
    suspend fun render(
        frameIndex: Int,
        grade: GradeK,
        maxDim: Int,
        lutPath: String? = null,
        gyroPath: String? = null,
        renderClass: PreviewTiers.RenderClass = PreviewTiers.RenderClass.SETTLE,
        /** F1-6: the v2 node chain's wire (null = the legacy fast path, bit-identical — K2). */
        chainWire: FloatArray? = null,
    ): Result<PreviewFrame>

    /**
     * Interactive slider render: the MCRAW session reuses its cached CFA
     * when the frame is unchanged (a grade-only change skips the decode);
     * the encoded path has no such stage and decodes like [render].
     * [lutPath] as in [render] (COL-07); [gyroPath] as in [render] (gyro
     * Phase 5 — ignored by the encoded path); [renderClass] as in [render]
     * (choppy-preview fix 2026-11-13 — the temporal NR gate keys on it).
     */
    suspend fun renderCached(
        frameIndex: Int,
        grade: GradeK,
        maxDim: Int,
        lutPath: String? = null,
        gyroPath: String? = null,
        renderClass: PreviewTiers.RenderClass = PreviewTiers.RenderClass.SETTLE,
        /** F1-6: as [render]'s [chainWire]. */
        chainWire: FloatArray? = null,
    ): Result<PreviewFrame>

    /**
     * PRE-DEVELOP RAW CFA histogram stats of frame [frameIndex] (feature
     * N6): the sensor-domain histogram of the pristine CFA, reusing the
     * session's interactive CFA cache — the SAME single decode the render
     * path used, never a second one. The stats describe the RAW sensor
     * data: they do NOT move with exposure/WB/LUT/grade sliders; they
     * change only with the frame (see [RawHistogram]). Suspends until
     * done; resumes with the stats or a failure carrying stage + cause +
     * recovery. Runs on the engine thread like every native call.
     *
     * The DEFAULT is an honest failure, the rawWhiteLevel precedent: an
     * encoded clip has no RAW sensor domain (its pixels were developed
     * by the camera), so [EncodedPreviewSession] reports unavailable
     * instead of inventing stats — the editor then shows the RAW mode
     * as empty rather than fabricating curves.
     */
    suspend fun rawHistogram(frameIndex: Int): Result<RawHistogram> =
        Result.failure(
            PreviewRenderer.Companion.PreviewRenderException(
                "RAW histogram unavailable (stage: open): clip has no RAW sensor data — " +
                    "recovery: open an MCRAW clip"
            )
        )

    /**
     * P2 — the RAW SENSOR CLIPPING MAP of frame [frameIndex]: the
     * per-site channel-bits mask of the pristine CFA (see [RawClipMap])
     * — the zebra's sensor-domain sibling. Same cache discipline as
     * [rawHistogram] (the interactive CFA cache, never a second decode),
     * same engine thread, same honest failure shape. The DEFAULT is the
     * rawHistogram precedent: an encoded clip has no RAW sensor domain,
     * so [EncodedPreviewSession] needs no override and the overlay stays
     * honestly unavailable there.
     */
    suspend fun rawClipMap(frameIndex: Int): Result<RawClipMap> =
        Result.failure(
            PreviewRenderer.Companion.PreviewRenderException(
                "RAW clip map unavailable (stage: open): clip has no RAW sensor data — " +
                    "recovery: open an MCRAW clip"
            )
        )

    /**
     * D3 (adaptive Highlights knee): the clip's luma P85 at unit gain, measured ONCE per clip over
     * 8 sample frames (the value stored in `GradeK.highlightKneeRef`). The DEFAULT is an honest
     * failure: an encoded clip's Highlights stage keeps the legacy knee (it has no RAW develop).
     */
    suspend fun measureHighlightKneeRef(): Result<Float> =
        Result.failure(UnsupportedOperationException("highlight knee: clip has no RAW sensor data"))

    /** ptsUs of frame [index] for the transport's timeline; -1 when unavailable. */
    suspend fun framePtsUs(index: Int): Long

    /**
     * The stabilization zoom verdict for the Stabilization group's readout
     * (audit fix 2026-11-12, Fix 5): evaluates the clip-wide plan for the
     * six flat request params — the IDENTICAL mapping the renders use
     * (GradeMapping.stabilizationArgs built them) — and returns
     * [requiredZoom, appliedZoom, statusInt] without warping anything.
     * Null = no verdict to show (the caller renders no readout, never a
     * fabricated zoom): no native session behind the seam, no gyro log,
     * a parse failure, or a dead handle. Runs on the engine thread like
     * every native call.
     *
     * The DEFAULT is null, the rawHistogram precedent: an encoded clip has
     * no gyro stabilization at all (the group itself is hidden there), so
     * [EncodedPreviewSession] needs no override — the seam stays honest
     * without inventing a verdict.
     */
    suspend fun stabZoomProbe(
        gyroPath: String,
        stabMode: Int,
        stabStrength: Float,
        stabZoomLimit: Float,
        stabFocalMm: Float,
        stabTrimMs: Float,
    ): DoubleArray? = null

    /**
     * Image engine (S5, the 2026-11-28 preview-leg wiring): loads the
     * COMPLETE analysis file at [analysisPath] into this session's clip
     * handle, ONCE per (session, analysis) — the render path's own per-
     * frame resolve then reads it. 0 = loaded; non-zero = not usable (a
     * dead handle, a stale/corrupt file); the caller must NOT treat a
     * failure as "no analysis" silently — the confidence card stays
     * hidden until a load succeeds. Runs on the engine thread like every
     * native call. The DEFAULT is 1 (the honest refusal, the
     * rawHistogram precedent): an ENCODED clip has no clip handle to
     * load into — its preview warp is the encoded leg's own later step.
     */
    suspend fun loadImageStab(analysisPath: String): Int = 1

    /**
     * Image engine (S5): the confidence card's 12 numbers for the CURRENT
     * plan ([frames, meanZoom, maxZoom, meanA, limitedFraction,
     * maxZoomRate, invalidSampleFrames, hardFallbackFrames, okFraction,
     * weakFraction, lostFraction, medianInlierRatio]) — the same
     * numbers the analysis service's native probe returns. Null = no
     * verdict (no analysis LOADED through [loadImageStab], a dead
     * handle) — never a fabricated readout; the card renders nothing.
     * Runs on the engine thread like every native call. The DEFAULT is
     * null (an encoded clip has no handle-based probe).
     */
    suspend fun imageStabProbe(
        stabMode: Int,
        stabStrength: Float,
        stabZoomLimit: Float,
        rangeStart: Int,
        rangeEnd: Int,
    ): DoubleArray? = null

    /**
     * Opens the clip's AUDIO for editor playback (owner request 2026-11-11
     * section 4) as a positionable PCM stream for [EditorAudioPlayback].
     * Null = the clip has no audio (silent playback — the previous
     * behavior) or the audio is unavailable; never throws, never fails
     * playback. [fdProvider] yields a FRESH read-only descriptor the
     * returned source owns and closes at its release (the encoded path
     * needs its own extractor over its own descriptor; the MCRAW path
     * reads through the native handle and ignores it).
     */
    suspend fun openAudio(fdProvider: () -> Int): ClipAudioSource?
}

/**
 * The seam's open-time factory: routes a clip to its engine by the file the
 * fd ACTUALLY opened — the clip's own [SourcePath] for the ORIGINAL, the
 * ENCODED engine for a PROXY (whatever the clip's kind: a proxy is always
 * an MP4, so [EncodedPreviewSession] carries it, MCRAW clips included —
 * the 2026-11-28 MCRAW brief's playback architecture). The factory owns
 * the one real asymmetry between the paths — fd ownership: the MCRAW
 * session dup's the descriptor (the caller keeps its copy, so the factory
 * closes it after open, success or failure); [EncodedSource] adopts it
 * (the reader owns the descriptor from open on, success or failure, so
 * the factory must NOT close it). Callers hand a [fdProvider] that names
 * WHICH file it opened and never touch a descriptor themselves.
 */
object PreviewSessions {

    /** What [PreviewSessions.open]'s fdProvider opened: the original or the clip's proxy. */
    enum class OpenedFile { ORIGINAL, PROXY }

    suspend fun open(
        path: SourcePath,
        fdProvider: () -> Int,
        engine: ExecutorService,
        /** The source factory, receiving the caller's transfer override (see [EncodedPreviewSession.open]). */
        newEncodedSource: (com.ritim.ritimcraw.data.color.SourceTransfer?) -> EncodedSource =
            { transfer -> EncodedSource(readAhead = true, transferOverride = transfer) },
        /**
         * G3 (proxy playback): the ORIGINAL clip's audio facts, handed to the
         * encoded session when the fd opened the clip's PROXY (a video-only
         * file — the plan's "ses orijinalden çalar, proxy'de ses yok"); the
         * MCRAW path ignores them (it reads audio through its native handle).
         * LAZY BY CONTRACT (the auditor's re-verify finding): whether a
         * proxy opened is only known AFTER the fd resolution ran —
         * [fdProvider] itself flips that flag — so this lambda is evaluated
         * inside the open, after `val fd = fdProvider()` (an eager argument
         * would read the flag before the fdProvider lambda ever ran, and
         * the facts would always be null). A null answer = the original
         * file opened; unchanged for every existing caller.
         */
        audioFacts: () -> Pair<Int, Int>? = { null },
        /**
         * G3/MCRAW (2026-11-28): whether the fd opened the clip's PROXY —
         * evaluated AFTER `fdProvider()` ran (the same facts-after-fd
         * contract as [audioFacts]). True routes the open to the ENCODED
         * engine whatever the clip's own [path] is (a proxy is always an
         * MP4: an MCRAW clip's neutral-develop proxy plays through
         * [EncodedPreviewSession] + the McrawProxy transfer tag); false
         * keeps the [path] routing exactly as before, byte-identical for
         * every existing caller.
         */
        openedFromProxy: () -> Boolean = { false },
        /**
         * G3/MCRAW (2026-11-28): the PROXY's own transfer, when [openedFromProxy]
         * resolved true and the proxy build tagged it — an MCRAW neutral
         * develop proxy's samples carry the proxy curve
         * ([SourceTransfer.McrawProxy], "mcrawTransferVersion=1"), which the
         * container CANNOT declare (the truth rule: no invented MediaFormat
         * tag), so the SESSION names it here and the develop decodes it
         * exactly like a container-declared curve. LAZY (the same
         * facts-after-fd contract); null (the default) = the proxy's own
         * container tags stand (the ENCODED kind's proxy — a byte-identical
         * pass-through) or the original opened.
         */
        proxyTransfer: () -> com.ritim.ritimcraw.data.color.SourceTransfer? = { null },
    ): Result<EditorPreviewSession> {
        val fd = fdProvider()
        // Facts AFTER the fd: the lambda may read state only fdProvider's
        // run could set (the editor's openedFromProxy flag). Evaluated once,
        // after the fd resolved, before either engine path runs.
        val facts = audioFacts()
        val fromProxy = openedFromProxy()
        val transfer = if (fromProxy) proxyTransfer() else null
        if (fd < 0) {
            return Result.failure(
                PreviewRenderer.Companion.PreviewRenderException(
                    "Preview failed (stage: open): source unavailable — recovery: reopen the clip"
                )
            )
        }
        // THE ROUTING: a proxy is always an ENCODED file (an MP4 the proxy
        // build wrote), whatever the CLIP's own kind is — the engine is the
        // FILE's, not the clip's. An MCRAW clip's proxy session therefore
        // opens through EncodedPreviewSession (the develop below decodes the
        // proxy transfer through the color spec the open itself resolved).
        val effectivePath = if (fromProxy) SourcePath.ENCODED else path
        return when (effectivePath) {
            // The native side dup's the fd on success and never takes it over
            // on failure: the caller's copy is redundant either way, so the
            // factory closes it — the discipline the editor used to apply
            // inline, now owned by the seam.
            SourcePath.MCRAW ->
                PreviewSession.open(fd, engine)
                    .also { PreviewRenderer.closeFdQuietly(fd) }
            // EncodedSource.open hands the descriptor to its reader
            // (adoptFd): the source owns and closes it on both success and
            // failure. Closing it here would cut a live session off its
            // file — nothing may touch the fd after this call.
            SourcePath.ENCODED ->
                EncodedPreviewSession.open(fd, engine, newEncodedSource, audioFacts = { facts }, transfer = { transfer })
        }
    }
}

/**
 * Pure ARGB downscaler for the encoded preview tiers: [EncodedSource]
 * develops FULL-resolution frames (its contract has no maxDim), while the
 * editor caps the long edge per tier (SliderTiers / PreviewTiers) exactly
 * like the native MCRAW pipeline does internally. Box-average — each
 * output pixel is the mean of its source box — keeps solid areas exact and
 * halves aliasing on edges; no frame is ever upscaled. JVM-testable.
 */
object ArgbScale {

    /**
     * Scales [src] ([width] x [height] packed ARGB_8888) so the long edge
     * fits [maxDim]. A frame already within [maxDim] — or a non-positive
     * [maxDim] — passes through at its own size.
     */
    fun fit(src: IntArray, width: Int, height: Int, maxDim: Int): PreviewFrame {
        require(width > 0 && height > 0) { "empty frame (${width}x$height)" }
        require(src.size == width * height) { "buffer ${src.size} != ${width}x$height" }
        val longEdge = maxOf(width, height)
        if (maxDim <= 0 || longEdge <= maxDim) {
            return PreviewFrame(width, height, src.copyOf())
        }
        val outW: Int
        val outH: Int
        if (width >= height) {
            outW = maxDim
            outH = maxOf(1, Math.round(height.toDouble() * maxDim / width).toInt())
        } else {
            outH = maxDim
            outW = maxOf(1, Math.round(width.toDouble() * maxDim / height).toInt())
        }
        val out = IntArray(outW * outH)
        for (oy in 0 until outH) {
            val y0 = oy * height / outH
            val y1 = maxOf(y0 + 1, (oy + 1) * height / outH)
            for (ox in 0 until outW) {
                val x0 = ox * width / outW
                val x1 = maxOf(x0 + 1, (ox + 1) * width / outW)
                var a = 0L
                var r = 0L
                var g = 0L
                var b = 0L
                var n = 0L
                for (y in y0 until y1) {
                    val row = y * width
                    for (x in x0 until x1) {
                        val p = src[row + x]
                        a += (p ushr 24) and 0xFF
                        r += (p ushr 16) and 0xFF
                        g += (p ushr 8) and 0xFF
                        b += p and 0xFF
                        n++
                    }
                }
                out[oy * outW + ox] =
                    ((a / n).toInt() shl 24) or ((r / n).toInt() shl 16) or
                        ((g / n).toInt() shl 8) or (b / n).toInt()
            }
        }
        return PreviewFrame(outW, outH, out)
    }
}

/**
 * [EditorPreviewSession] over an [EncodedSource]: the Mi-Log MP4 engine
 * under the seam. One source per session, every call submitted to the SAME
 * single preview engine thread as the MCRAW session (EncodedSource's
 * contract: one decoder instance, one thread), so submission order is
 * execution order and [close] — submitted last — is drained.
 *
 * Failures never throw to the caller: EncodedSource's
 * IllegalStateExceptions already carry stage + cause + recovery and land
 * as Result failures, so the editor's existing error surface shows them
 * unchanged.
 */
class EncodedPreviewSession private constructor(
    private val source: EncodedSource,
    override val frames: Int,
    override val width: Int,
    override val height: Int,
    override val orientationDeg: Int,
    private val engine: ExecutorService,
    private val sampleRate: Int,
    private val channels: Int,
    private val newAudioSource: (Int, Int, Int) -> ClipAudioSource =
        { fd, rate, ch -> MediaExtractorAudioSource(fd, rate, ch) },
    /**
     * G3 (proxy playback, the auditor's finding 1): when the session opened
     * the clip's PROXY file (a video-only MP4 — plan docs/PROXY_PLAN.md
     * section 1: "Ses | yok | orijinalden"), the open's own 0/0 audio facts
     * are the PROXY's, and [openAudio]'s no-audio-track short-circuit would
     * make the clip play SILENT. The ORIGINAL's audio facts come in here
     * (the caller knows the clip it opened, not the file). LAZY — evaluated
     * at openAudio time (never as an eager argument at the call site), so
     * the caller's "did a proxy open" decision keeps its own timing (the
     * auditor's re-verify finding). A null answer = the session opened the
     * original and the open's own facts stand (the pre-G3 behavior,
     * byte-identical for every existing caller).
     */
    private val audioFactsOverride: () -> Pair<Int, Int>? = { null },
    /**
     * G3/MCRAW (2026-11-28): the TRANSFER the caller knows this file carries
     * (an MCRAW neutral develop proxy's McrawProxy curve — the container
     * cannot declare it, the truth rule). LAZY, evaluated inside the open
     * (the same facts-after-fd contract). Null (the default) = the
     * container's own tags stand, byte-identical for every existing caller.
     */
    private val transferOverride: () -> com.ritim.ritimcraw.data.color.SourceTransfer? = { null },
) : EditorPreviewSession {

    private val closed = AtomicBoolean(false)

    // gyroPath is intentionally ignored (gyro Phase 5): an encoded clip has
    // no gyro data — stabilization is MCRAW-only, and the editor never
    // shows the group for an encoded clip anyway. renderClass is ignored
    // too (choppy-preview fix 2026-11-13): the temporal NR gate it feeds is
    // MCRAW-only — an encoded clip's pixels were developed by the camera,
    // there is no RAW CFA to merge (the DN-05..09 skip).
    override suspend fun render(
        frameIndex: Int,
        grade: GradeK,
        maxDim: Int,
        lutPath: String?,
        gyroPath: String?,
        renderClass: PreviewTiers.RenderClass,
        chainWire: FloatArray?,
    ): Result<PreviewFrame> = renderOnEngine(frameIndex, grade, maxDim, lutPath, chainWire = chainWire)

    /**
     * The encoded engine has no cached re-develop stage: its decode
     * repositions whenever a request does not continue the current position —
     * including a same-frame re-render — so every render decodes. The
     * interactive drag path therefore maps 1:1 onto [render]; no caching is
     * invented for an engine that lacks it.
     */
    override suspend fun renderCached(
        frameIndex: Int,
        grade: GradeK,
        maxDim: Int,
        lutPath: String?,
        gyroPath: String?,
        renderClass: PreviewTiers.RenderClass,
        chainWire: FloatArray?,
    ): Result<PreviewFrame> {
        // B1 (12-parity, night 2026-11-28): the keyframe-first DRAG fast path.
        // A drag render asks for frame N but DEVELOPS the keyframe at-or-before
        // N — only that frame decodes (never the delta frames in between), so a
        // long drag's each step costs one keyframe decode instead of a whole
        // GOP catch-up. The drag-end settle (SETTLE, below) renders the exact
        // parked frame through the unchanged pipeline, so full accuracy lands
        // the moment the finger stops — Klipp's RealMode scrubbing shape (the
        // still during the drag, the exact frame on settle). Same-GOP small
        // forward steps keep their no-flush rule (syncIndexAtOrBefore's own
        // comparison; the pump's reposition decision is untouched).
        //
        // BULGU 3: the rule is the SHARED pure function (PreviewTiers
        // .dragFrameTarget) — the GPU window arm (gpuInput below) feeds the
        // SAME function, so the CPU and the GPU arms can never disagree about
        // what a drag step develops (the review finding: the snap lived only
        // here, so a GPU_EXPERIMENTAL device never snapped at all).
        val dragTarget = PreviewTiers.dragFrameTarget(
            frameIndex, frames, renderClass, ::keyframeForDrag,
        )
        return renderOnEngine(dragTarget, grade, maxDim, lutPath, chainWire = chainWire)
    }

    /**
     * B1: the drag render's target — the keyframe at-or-before [frameIndex]
     * (read on the engine thread; the sync index is immutable after open).
     * Falls back to the exact index when the source reports none (the
     * honest degradation: the drag renders the exact frame, like today).
     */
    private fun keyframeForDrag(frameIndex: Int): Int? = try {
        source.keyframeIndexAtOrBefore(frameIndex)
    } catch (t: Throwable) {
        null
    }

    private suspend fun renderOnEngine(
        frameIndex: Int,
        grade: GradeK,
        maxDim: Int,
        lutPath: String? = null,
        chainWire: FloatArray? = null,
    ): Result<PreviewFrame> {
        if (closed.get()) {
            return Result.failure(sessionClosed())
        }
        if (frameIndex !in 0 until frames) {
            return Result.failure(
                IllegalArgumentException(
                    "frameIndex $frameIndex out of range (frameCount=$frames)"
                )
            )
        }
        val tQ = System.nanoTime()
        return suspendCoroutine { cont ->
            try {
                engine.execute {
                    val outcome: Result<PreviewFrame> = try {
                        if (closed.get()) {
                            // Closed while queued: never touch the dead source.
                            Result.failure(sessionClosed())
                        } else {
                            val tR = System.nanoTime()
                            val raw = source.renderFrame(frameIndex, grade, lutPath, chainWire = chainWire, maxDim = maxDim)
                            val tF = System.nanoTime()
                            val framed = frameOf(raw, maxDim)
                            if (com.ritim.ritimcraw.BuildConfig.DEBUG) runCatching {
                                android.util.Log.i(
                                    "ritim-trace",
                                    String.format(java.util.Locale.ROOT, "encoded-render frame=%d source=%.1fms frameOf=%.1fms queued=%.1fms",
                                        frameIndex, (tF - tR) / 1e6, (System.nanoTime() - tF) / 1e6, (tR - tQ) / 1e6),
                                )
                            }
                            framed
                        }
                    } catch (t: Throwable) {
                        Result.failure(t)
                    }
                    cont.resume(outcome)
                }
            } catch (e: RejectedExecutionException) {
                cont.resume(Result.failure(engineUnavailable()))
            }
        }
    }

    /**
     * E0b-4b follow-up: the decoded frame for the GPU window door ([EncodedSource.gpuInput]) on the engine thread;
     * null = take the bitmap path. The caller returns it through [releaseGpuInput] after the render.
     *
     * BULGU 3 (12-parity review, night 2026-11-28): [renderClass] rides the
     * door so a DRAG-class window render feeds the SAME
     * PreviewTiers.dragFrameTarget snap the CPU arm (renderCached) feeds —
     * the review finding: the GPU arm took no renderClass, so a
     * GPU_EXPERIMENTAL device's drags never snapped to keyframes. The
     * default SETTLE keeps every existing call site bit-identical.
     */
    suspend fun gpuInput(
        frameIndex: Int,
        grade: GradeK,
        chainWire: FloatArray?,
        maxDim: Int,
        renderClass: PreviewTiers.RenderClass = PreviewTiers.RenderClass.SETTLE,
    ): EncodedSource.EncodedGpuInput? {
        if (closed.get() || frameIndex !in 0 until frames) return null
        return suspendCoroutine { cont ->
            try {
                engine.execute {
                    cont.resume(
                        try {
                            if (closed.get()) null else source.gpuInput(frameIndex, grade, chainWire, maxDim, renderClass = renderClass)
                        } catch (t: Throwable) {
                            null
                        },
                    )
                }
            } catch (e: RejectedExecutionException) {
                cont.resume(null)
            }
        }
    }

    /** Hands a [gpuInput] result back (its planes return to the decoder's pool); safe from any thread. */
    fun releaseGpuInput(input: EncodedSource.EncodedGpuInput) {
        try {
            engine.execute { runCatching { source.releaseGpuInput(input) } }
        } catch (e: RejectedExecutionException) {
            // Engine down: the arrays are left to the GC.
        }
    }

    /**
     * ptsUs of frame [index] (presentation order). Runs on the engine
     * thread; -1 on any failure (throw-free, like the MCRAW session's
     * framePtsUs contract).
     */
    override suspend fun framePtsUs(index: Int): Long = suspendCoroutine { cont ->
        try {
            engine.execute {
                cont.resume(try { source.ptsUs(index) } catch (t: Throwable) { -1L })
            }
        } catch (e: RejectedExecutionException) {
            cont.resume(-1L)
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try {
                // Submission order on the single engine thread = execution
                // order: the close runs after every render submitted before
                // it (a drained close), then releases the decoder, the
                // extractor and the adopted fd (EncodedSource.close).
                engine.execute { source.close() }
            } catch (e: RejectedExecutionException) {
                // Engine already down; the kernel reclaims the fd on exit.
            }
        }
    }

    /** Renders the develop tail's [w, h, pixels...] buffer at the tier. */
    private fun frameOf(out: IntArray, maxDim: Int): Result<PreviewFrame> {
        if (out.size < 2) {
            return Result.failure(malformed())
        }
        val w = out[0]
        val h = out[1]
        if (w <= 0 || h <= 0 || out.size != 2 + w * h) {
            return Result.failure(malformed())
        }
        return Result.success(ArgbScale.fit(out.copyOfRange(2, out.size), w, h, maxDim))
    }

    /**
     * The encoded clip's audio for editor playback: the audio track the
     * open already described (sampleRate/channels from EncodedClipInfo —
     * AUD-06), decoded by a SECOND extractor over a fresh descriptor (the
     * session's video reader owns its own fd and extractor position, so
     * the audio path must not touch either). No audio track (0/0) or no
     * fresh descriptor = null: silent playback, never a failure.
     *
     * The extractor/codec work happens lazily on the audio thread that
     * first seeks/reads the returned source — nothing framework runs on
     * the preview engine here, so the video path pays no audio cost.
     */
    override suspend fun openAudio(fdProvider: () -> Int): ClipAudioSource? {
        val (rate, ch) = audioFactsOverride() ?: (sampleRate to channels)
        if (rate <= 0 || ch <= 0) return null // no audio track
        val fd = fdProvider()
        if (fd < 0) return null
        return newAudioSource(fd, rate, ch)
    }

    companion object {

        /**
         * Opens an [EncodedPreviewSession] for fd on [engine]. The fd is
         * ADOPTED by the source's reader (ParcelFileDescriptor.adoptFd): the
         * source owns and closes it on both success and failure — a failed
         * open releases both boundaries — so the caller must never close it
         * after this call. Fails (never throws) with the state machine's
         * stage + cause + recovery message.
         *
         * No nativeAvailable early check, unlike PreviewSession.open: the
         * encoded OPEN is pure framework work (extractor + codec); the
         * native lib only gates the develop stage, which fails cleanly
         * per-render with the unavailable message (NativeEncodedDeveloper).
         * The editor's canRender gate already refuses to open without the
         * lib, and JVM tests exercise this whole path with fakes.
         */
        suspend fun open(
            fd: Int,
            engine: ExecutorService,
            /**
             * The source factory: receives the caller's TRANSFER OVERRIDE
             * (G3/MCRAW, 2026-11-28 — null = the container's own tags
             * stand). The DEFAULT threads it into [EncodedSource]'s own
             * transferOverride constructor parameter (a proxy MP4 whose
             * samples carry the MCRAW proxy curve — a container cannot
             * declare it, the truth rule); a JVM fake ignores it (the
             * fake's own spec is the test's own contract). The previous
             * no-argument shape is source-compatible: a `{ fake }` literal
             * ignores the parameter it never reads.
             */
            newSource: (com.ritim.ritimcraw.data.color.SourceTransfer?) -> EncodedSource =
                { transfer -> EncodedSource(readAhead = true, transferOverride = transfer) },
            newAudioSource: (Int, Int, Int) -> ClipAudioSource =
                { fd, rate, ch -> MediaExtractorAudioSource(fd, rate, ch) },
            /**
             * G3 (proxy playback): the ORIGINAL clip's audio facts
             * (sampleRate to channels), handed in when the fd opened the
             * clip's PROXY — a video-only file whose own 0/0 would make
             * [openAudio]'s no-audio short-circuit silence the clip. LAZY
             * (the auditor's re-verify finding): evaluated inside the open,
             * never as an eager argument at the call site, so a caller whose
             * "did a proxy open" flag flips inside its fd provider still
             * sees the right facts. A null answer (the default) = the
             * session opened the original; every existing caller is
             * unchanged.
             */
            audioFacts: () -> Pair<Int, Int>? = { null },
            /**
             * G3/MCRAW (2026-11-28): the TRANSFER the caller knows this file
             * carries (an MCRAW neutral develop proxy's McrawProxy curve —
             * the container cannot declare it). LAZY, evaluated inside the
             * open (the same facts-after-fd contract as [audioFacts]); null
             * (the default) = the container's own tags stand.
             */
            transfer: () -> com.ritim.ritimcraw.data.color.SourceTransfer? = { null },
        ): Result<EncodedPreviewSession> = suspendCoroutine { cont ->
            try {
                engine.execute {
                    val outcome: Result<EncodedPreviewSession> = try {
                        // The transfer override evaluated HERE, inside the
                        // open, before the source is built (the same
                        // facts-after-fd contract as the facts below) — the
                        // FACTORY applies it to the EncodedSource it builds
                        // (the default factory threads it into the
                        // constructor's transferOverride; a fake ignores
                        // it, the JVM tests' own contract).
                        val source = newSource(transfer())
                        val info = source.open(fd)
                        // Facts evaluated HERE, inside the open, after the
                        // source resolved the clip — never an eager argument
                        // the call site read before any fdProvider ran.
                        val facts = audioFacts()
                        Result.success(
                            EncodedPreviewSession(
                                source,
                                info.frameCount,
                                info.width,
                                info.height,
                                info.orientationDeg,
                                engine,
                                info.sampleRate,
                                info.channels,
                                newAudioSource,
                                audioFactsOverride = { facts },
                            )
                        )
                    } catch (t: Throwable) {
                        // A failed open owns nothing: EncodedSource already
                        // released both boundaries (and the adopted fd).
                        Result.failure(t)
                    }
                    cont.resume(outcome)
                }
            } catch (e: RejectedExecutionException) {
                cont.resume(Result.failure(engineUnavailable()))
            }
        }

        private fun sessionClosed(): PreviewRenderer.Companion.PreviewRenderException =
            PreviewRenderer.Companion.PreviewRenderException(
                "Preview failed (stage: open): session closed — recovery: reopen the clip"
            )

        private fun engineUnavailable(): PreviewRenderer.Companion.PreviewRenderException =
            PreviewRenderer.Companion.PreviewRenderException(
                "Preview failed (stage: open): preview engine unavailable — recovery: reopen the clip"
            )

        private fun malformed(): PreviewRenderer.Companion.PreviewRenderException =
            PreviewRenderer.Companion.PreviewRenderException(
                "Preview render failed (stage: develop): malformed frame buffer — recovery: reopen the clip"
            )
    }
}
