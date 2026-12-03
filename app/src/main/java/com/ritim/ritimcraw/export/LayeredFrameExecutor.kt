package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.timeline.ClipCompositing
import com.ritim.ritimcraw.data.timeline.ClipTransform
import com.ritim.ritimcraw.data.timeline.CompositeMode
import com.ritim.ritimcraw.data.timeline.CompositorPlacement
import com.ritim.ritimcraw.data.timeline.Easing
import com.ritim.ritimcraw.data.timeline.EasingMath
import com.ritim.ritimcraw.data.timeline.FrameSamples
import com.ritim.ritimcraw.data.timeline.LayerCompositorRef
import com.ritim.ritimcraw.data.timeline.LayerTrack
import com.ritim.ritimcraw.data.timeline.SourceFrame
import com.ritim.ritimcraw.data.timeline.TimelineRenderPlan
import com.ritim.ritimcraw.data.timeline.TransformMath
import com.ritim.ritimcraw.data.timeline.TransitionParams
import com.ritim.ritimcraw.data.timeline.TransitionType
import com.ritim.ritimcraw.engine.NativeCompositor

/**
 * One developed layer frame (plan WP 1.3): the clip's Working16 codes (16-bit DWG / DI-log,
 * w*h*3 interleaved, POST_CLIP and the clip film already applied) in the buffer's own size,
 * plus the geometry [TransformMath.place] needs to put it on the canvas.
 */
class LayerFrame(
    val codes: ShortArray,
    val width: Int,
    val height: Int,
    /** The buffer's orientation facts (a video: coded buffer + container metadata; a still: upright). */
    val sourceFrame: SourceFrame,
    /** True when a clip film ran on these codes (the D5 display-encode rule, per frame). */
    val filmApplied: Boolean = false,
) {
    val bytes: Long get() = codes.size.toLong() * 2L
}

/**
 * The source side of the layered export (WP 1.3): `sourceId -> open session + develop arm`.
 * Production wraps the exporter's [Mp4Session] (open-once, remembered failures) and the
 * still decode; JVM tests pass a fake. A null return = that layer is transparent for this
 * frame (the implementation logs WHY once; the executor logs the transparency once per clip).
 * Same thread contract as [Mp4Session]: the export engine thread only.
 */
interface LayerSourceSessions : AutoCloseable {
    /** Clip [clipId]'s source frame [sourceFrame] developed to Working16 at project output frame [outputFrame]. */
    fun develop(clipId: String, sourceId: String, sourceFrame: Int, outputFrame: Int): LayerFrame?

    /** Still clip [clipId] as Working16 (decoded upright, POST_CLIP applied). */
    fun still(clipId: String, sourceId: String): LayerFrame?

    override fun close() {}
}

/**
 * The compositor seam (WP 1.2's [NativeCompositor] surface) so the executor is JVM-testable.
 * Every draw throws [IllegalStateException] on failure (the native contract).
 */
interface LayerCompositor : AutoCloseable {
    fun upload(slot: Int, codes: ShortArray, width: Int, height: Int)
    fun begin(bgLinear: FloatArray)
    fun drawLayer(slot: Int, placement: CompositorPlacement, opacity: Float, mode: CompositeMode)
    fun drawTransition(
        type: TransitionType, progress: Float,
        aSlot: Int, aPlacement: CompositorPlacement?,
        bSlot: Int, bPlacement: CompositorPlacement?,
        opacity: Float, mode: CompositeMode,
        params: TransitionParams,
    )
    fun drawBlendPair(aSlot: Int, bSlot: Int, w: Float, placement: CompositorPlacement, opacity: Float, mode: CompositeMode)
    fun readWorking16(out: ShortArray)
}

/** The production compositor: the native GLES TimelineCompositor (single-thread, see [NativeCompositor]). */
class NativeLayerCompositor(private val c: NativeCompositor) : LayerCompositor {
    override fun upload(slot: Int, codes: ShortArray, width: Int, height: Int) = c.upload(slot, codes, width, height)
    override fun begin(bgLinear: FloatArray) = c.begin(bgLinear)
    override fun drawLayer(slot: Int, placement: CompositorPlacement, opacity: Float, mode: CompositeMode) =
        c.drawLayer(slot, placement, opacity, mode)
    override fun drawTransition(
        type: TransitionType, progress: Float,
        aSlot: Int, aPlacement: CompositorPlacement?,
        bSlot: Int, bPlacement: CompositorPlacement?,
        opacity: Float, mode: CompositeMode,
        params: TransitionParams,
    ) = c.drawTransition(type, progress, aSlot, aPlacement, bSlot, bPlacement, opacity, mode, params)
    override fun drawBlendPair(aSlot: Int, bSlot: Int, w: Float, placement: CompositorPlacement, opacity: Float, mode: CompositeMode) =
        c.drawBlendPair(aSlot, bSlot, w, placement, opacity, mode)
    override fun readWorking16(out: ShortArray) = c.readWorking16(out)
    override fun close() = c.close()
}

/**
 * F2 title graphics over the delivery signal (display-linear, after the output transform,
 * plan D4). The native implementation is [NativeGraphicsOverStage] (WP 1.5) over the title
 * sprites ([TitleGraphicsSource], WP 5.3); a plan without titles passes null.
 */
interface GraphicsOverStage {
    fun applySdr(rgb: ByteArray, width: Int, height: Int, outputFrame: Int)
    fun applyHdr(rgb16: ShortArray, width: Int, height: Int, outputFrame: Int)
}

/** The project stage's arguments for every layered frame (resolved once per export). */
class LayeredOutput(
    /** NodeChainWire of the project nodes + output (null = none and the Rec.709 output). */
    val chainWire: FloatArray?,
    /** The project film (null = none / cannot run). */
    val projectFilm: FilmStageArgs?,
    val delivery: HdrDelivery = HdrDelivery.NONE,
)

/** One output frame's delivery signal, or why it could not be produced (the caller writes black). */
sealed interface LayeredFrameOutcome {
    /** SDR: display RGB888, canvas sized. */
    class Sdr(val rgb: ByteArray) : LayeredFrameOutcome
    /** HDR: BT.2100 signal RGB, 16-bit full-scale codes, canvas sized. */
    class Hdr(val rgb16: ShortArray) : LayeredFrameOutcome
    class Failed(val reason: String) : LayeredFrameOutcome
}

/**
 * The developed-frame cache of the layered export: (clipId, source frame) -> [LayerFrame],
 * LRU, bounded in BYTES. Sequential export reuses a frame the previous output frame already
 * developed (frame-nearest repeats, both sides of a transition, the frame-blend pair).
 *
 * Keyed by CLIP, not source (plan text says source): two clips on the same source carry
 * different grades, so their developed frames differ.
 */
class LayerFrameCache(val budgetBytes: Long = defaultBudget()) {

    data class Key(val clipId: String, val frame: Int)

    private val map = LinkedHashMap<Key, LayerFrame>(16, 0.75f, true)

    /** Bytes currently held. */
    var bytes: Long = 0L
        private set

    val size: Int get() = map.size

    fun get(key: Key): LayerFrame? = map[key]

    /** Caches [frame]; a frame larger than the whole budget is not kept. Evicts least-recently-used first. */
    fun put(key: Key, frame: LayerFrame) {
        val b = frame.bytes
        if (b > budgetBytes) return
        map.put(key, frame)?.let { bytes -= it.bytes }
        bytes += b
        val it = map.entries.iterator()
        while (bytes > budgetBytes && it.hasNext()) {
            val e = it.next()
            if (e.key == key) continue
            bytes -= e.value.bytes
            it.remove()
        }
    }

    fun clear() {
        map.clear()
        bytes = 0L
    }

    companion object {
        const val MAX_BUDGET: Long = 256L * 1024L * 1024L

        /** Plan WP 1.3: min(256 MB, maxMemory / 4). */
        fun defaultBudget(maxMemory: Long = Runtime.getRuntime().maxMemory()): Long =
            minOf(MAX_BUDGET, maxMemory / 4)
    }
}

/**
 * WP 1.3 (plan §3.2): executes a [TimelineRenderPlan] one output frame at a time.
 *
 * Per frame: find the run -> each [LayerTrack] (bottom to top) fetches its source frame(s)
 * from [frameCache] or develops them through [sessions] -> [LayerCompositor.upload] (skipped
 * when the slot already holds that very frame) -> draw -> [LayerCompositor.readWorking16] ->
 * [postComposite] (the render graph's POST_COMPOSITE) -> [stage] projectToDisplay/projectToHdr
 * -> [graphics] -> the caller's YUV / P010 tail.
 *
 * ERRORS (the honest-completion rule): a layer that fails to open, develop, upload or draw is
 * TRANSPARENT for that frame (logged once per clip); a failing frame (begin/read/stage) is a
 * [LayeredFrameOutcome.Failed] the caller writes black. Nothing here fails the export.
 *
 * D5 per frame: when every drawn layer carries a clip film, the project film is skipped and
 * the output is the display encode only; otherwise the full project output (+ project film).
 */
class LayeredFrameExecutor(
    private val plan: TimelineRenderPlan,
    private val sessions: LayerSourceSessions,
    private val compositor: LayerCompositor,
    private val stage: ProjectStageSession,
    private val output: LayeredOutput,
    private val graphics: GraphicsOverStage?,
    private val frameCache: LayerFrameCache,
    private val log: ((String) -> Unit)? = null,
    private val postComposite: ((ShortArray) -> Unit)? = null,
    /** (WP 13.2) Stage spans (develop, upload, composite, readback, project, graphics); null = not measured. */
    private val clock: ExportStageClock? = null,
) {
    private val width = plan.width
    private val height = plan.height
    private val canvas = ShortArray(width * height * 3)
    private val slotFrames = arrayOfNulls<LayerFrame>(slotsNeeded(plan))
    private val transparentLogged = HashSet<String>()
    private val bgLinear: FloatArray by lazy { backgroundLinear(plan.backgroundRgb, stage) }

    /** Per-frame state of the draw walk. */
    private var nextSlot = 0
    private var drawn = 0
    private var filmed = 0

    fun renderOutputFrame(i: Int): LayeredFrameOutcome {
        val run = plan.runAt(i) ?: return LayeredFrameOutcome.Failed("empty plan")
        val k = (i - run.outputStart).coerceIn(0, run.frameCount - 1)
        try {
            timed(ExportStage.COMPOSITE) { compositor.begin(bgLinear) }
        } catch (e: Exception) {
            return LayeredFrameOutcome.Failed("compositor begin: ${e.message}")
        }
        nextSlot = 0
        drawn = 0
        filmed = 0
        for (layer in run.layers) drawTrack(layer, k, i)
        try {
            timed(ExportStage.READBACK) { compositor.readWorking16(canvas) }
        } catch (e: Exception) {
            return LayeredFrameOutcome.Failed("compositor read: ${e.message}")
        }
        val displayEncode = drawn > 0 && filmed == drawn
        val film = if (displayEncode) null else output.projectFilm
        return if (output.delivery != HdrDelivery.NONE) {
            val sig = timed(ExportStage.PROJECT) {
                postComposite?.invoke(canvas)
                stage.projectToHdr(canvas, width, height, output.chainWire, film, displayEncode, i, output.delivery)
            } ?: return LayeredFrameOutcome.Failed("hdr project stage failed")
            graphics?.let { g -> timed(ExportStage.GRAPHICS) { g.applyHdr(sig, width, height, i) } }
            LayeredFrameOutcome.Hdr(sig)
        } else {
            val rgb = timed(ExportStage.PROJECT) {
                postComposite?.invoke(canvas)
                stage.projectToDisplay(canvas, width, height, output.chainWire, film, displayEncode, i)
            } ?: return LayeredFrameOutcome.Failed("project stage failed")
            graphics?.let { g -> timed(ExportStage.GRAPHICS) { g.applySdr(rgb, width, height, i) } }
            LayeredFrameOutcome.Sdr(rgb)
        }
    }

    private fun drawTrack(layer: LayerTrack, k: Int, i: Int) {
        val (opacity, mode) = compositing(layer.compositing)
        when (layer) {
            is LayerTrack.Clip -> when (val s = layer.samples) {
                is FrameSamples.Nearest -> {
                    val f = fetchClip(layer.clipId, layer.sourceId, s.frames[k], i) ?: return
                    guarded(layer.clipId) {
                        val slot = slotFor(f)
                        timed(ExportStage.COMPOSITE) { compositor.drawLayer(slot, placementOf(layer.transform, f), opacity, mode) }
                        counted(f)
                    }
                }
                is FrameSamples.Blend -> {
                    val w = s.w[k]
                    // WP 4.5: a pair that collapses to one sample (w = 0 / 1, or a == b at the clip's
                    // covered edges) draws that sample alone; the other is never developed.
                    val single = when {
                        w <= 0f || s.a[k] == s.b[k] -> s.a[k]
                        w >= 1f -> s.b[k]
                        else -> -1
                    }
                    if (single >= 0) {
                        val f = fetchClip(layer.clipId, layer.sourceId, single, i) ?: return
                        guarded(layer.clipId) {
                            val base = nextSlot
                            nextSlot += 2 // the pair's two slots stay reserved (the slot layout is fixed per run)
                            val slot = if (slotFrames.getOrNull(base + 1) === f) base + 1 else base
                            val ps = pairSlot(slot, f)
                            timed(ExportStage.COMPOSITE) { compositor.drawLayer(ps, placementOf(layer.transform, f), opacity, mode) }
                            counted(f)
                        }
                        return
                    }
                    // Both samples come from THIS clip's source (never a neighbour across a cut); the
                    // frame cache serves the one the previous output frame already developed.
                    val fa = fetchClip(layer.clipId, layer.sourceId, s.a[k], i)
                    val fb = fetchClip(layer.clipId, layer.sourceId, s.b[k], i)
                    guarded(layer.clipId) {
                        if (fa != null && fb != null) {
                            val base = nextSlot
                            nextSlot += 2
                            val (sa, sb) = pairSlots(base, fa, fb)
                            timed(ExportStage.COMPOSITE) {
                                compositor.drawBlendPair(sa, sb, w, placementOf(layer.transform, fa), opacity, mode)
                            }
                            counted(fa)
                        } else {
                            // One side failed: the surviving sample alone (never a half-dark blend).
                            val one = fa ?: fb ?: return@guarded
                            val os = slotFor(one)
                            timed(ExportStage.COMPOSITE) { compositor.drawLayer(os, placementOf(layer.transform, one), opacity, mode) }
                            counted(one)
                        }
                    }
                }
            }
            is LayerTrack.Still -> {
                val f = fetchStill(layer.clipId, layer.sourceId) ?: return
                guarded(layer.clipId) {
                    val fs = slotFor(f)
                    timed(ExportStage.COMPOSITE) { compositor.drawLayer(fs, placementOf(layer.transform, f), opacity, mode) }
                    counted(f)
                }
            }
            is LayerTrack.Transition -> {
                val p = ease(layer.easing, layer.progressStart + (k + 0.5) * layer.progressStep)
                // A side that is black by design (null) or failed to develop is black (slot -1).
                val a = layer.a?.let { sideFrame(it, k, i) }
                val b = layer.b?.let { sideFrame(it, k, i) }
                guarded(layer.transitionId) {
                    val sa = a?.let { slotFor(it.first) } ?: -1
                    val sb = b?.let { slotFor(it.first) } ?: -1
                    timed(ExportStage.COMPOSITE) {
                        compositor.drawTransition(
                            layer.type, p.toFloat(),
                            sa, a?.let { placementOf(it.second, it.first) },
                            sb, b?.let { placementOf(it.second, it.first) },
                            opacity, mode, layer.params,
                        )
                    }
                    if (a != null) counted(a.first)
                    if (b != null) counted(b.first)
                }
            }
        }
    }

    /** A transition side's frame for output k (a frame-blend side uses its nearer sample). */
    private fun sideFrame(side: LayerTrack, k: Int, i: Int): Pair<LayerFrame, ClipTransform>? = when (side) {
        is LayerTrack.Clip -> {
            val f = when (val s = side.samples) {
                is FrameSamples.Nearest -> s.frames[k]
                is FrameSamples.Blend -> if (s.w[k] < 0.5f) s.a[k] else s.b[k]
            }
            fetchClip(side.clipId, side.sourceId, f, i)?.let { it to side.transform }
        }
        is LayerTrack.Still -> fetchStill(side.clipId, side.sourceId)?.let { it to side.transform }
        is LayerTrack.Transition -> null // a transition inside a transition is not a plan shape
    }

    private fun fetchClip(clipId: String, sourceId: String, frame: Int, i: Int): LayerFrame? {
        val key = LayerFrameCache.Key(clipId, frame)
        frameCache.get(key)?.let { return it }
        val f = try {
            timed(ExportStage.DEVELOP) { sessions.develop(clipId, sourceId, frame, i) }
        } catch (e: Exception) {
            log?.invoke("timeline layered: clip=$clipId frame=$frame develop threw ${e.message}")
            null
        }
        return admit(clipId, key, f)
    }

    private fun fetchStill(clipId: String, sourceId: String): LayerFrame? {
        val key = LayerFrameCache.Key(clipId, STILL_FRAME)
        frameCache.get(key)?.let { return it }
        val f = try {
            timed(ExportStage.DEVELOP) { sessions.still(clipId, sourceId) }
        } catch (e: Exception) {
            log?.invoke("timeline layered: still clip=$clipId threw ${e.message}")
            null
        }
        return admit(clipId, key, f)
    }

    private fun admit(clipId: String, key: LayerFrameCache.Key, f: LayerFrame?): LayerFrame? {
        if (f == null || f.width <= 0 || f.height <= 0 || f.codes.size < f.width * f.height * 3) {
            transparent(clipId, if (f == null) "no frame" else "malformed ${f.width}x${f.height} frame")
            return null
        }
        frameCache.put(key, f)
        return f
    }

    /** Uploads [f] into the next slot unless that slot already holds this very frame. */
    private fun slotFor(f: LayerFrame): Int {
        val slot = nextSlot++
        check(slot < slotFrames.size) { "layer slots exhausted ($slot >= ${slotFrames.size})" }
        if (slotFrames[slot] !== f) {
            slotFrames[slot] = null // unknown content if the upload fails
            timed(ExportStage.UPLOAD) { compositor.upload(slot, f.codes, f.width, f.height) }
            slotFrames[slot] = f
        }
        return slot
    }

    /**
     * WP 4.5: the two slots [base], [base] + 1 for a blend pair, keeping a frame where it already is: a
     * playback's next pair (a+1, a+2) after (a, a+1) re-uploads ONE frame, not two.
     */
    private fun pairSlots(base: Int, fa: LayerFrame, fb: LayerFrame): Pair<Int, Int> {
        check(base + 1 < slotFrames.size) { "layer slots exhausted (${base + 1} >= ${slotFrames.size})" }
        val swap = slotFrames[base + 1] === fa || slotFrames[base] === fb
        val sa = if (swap) base + 1 else base
        val sb = if (swap) base else base + 1
        pairSlot(sa, fa)
        pairSlot(sb, fb)
        return sa to sb
    }

    /** Uploads [f] into [slot] unless that slot already holds this very frame. */
    private fun pairSlot(slot: Int, f: LayerFrame): Int {
        check(slot < slotFrames.size) { "layer slots exhausted ($slot >= ${slotFrames.size})" }
        if (slotFrames[slot] !== f) {
            slotFrames[slot] = null
            timed(ExportStage.UPLOAD) { compositor.upload(slot, f.codes, f.width, f.height) }
            slotFrames[slot] = f
        }
        return slot
    }

    private fun counted(f: LayerFrame) {
        drawn++
        if (f.filmApplied) filmed++
    }

    /** (WP 13.2) [block] inside a [clock] span; plain [block] when not measuring. */
    private inline fun <T> timed(stage: ExportStage, block: () -> T): T {
        val c = clock ?: return block()
        return c.span(stage, block)
    }

    private inline fun guarded(id: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            transparent(id, "compositor: ${e.message}")
        }
    }

    private fun transparent(id: String, why: String) {
        if (transparentLogged.add(id)) log?.invoke("timeline layered: layer=$id $why — transparent")
    }

    private fun placementOf(t: ClipTransform, f: LayerFrame): CompositorPlacement =
        CompositorPlacement.from(
            TransformMath.place(t, f.sourceFrame, width.toDouble(), height.toDouble()),
            width, height,
        )

    companion object {
        /** The cache frame index of a still (one developed frame per clip). */
        const val STILL_FRAME = -1

        /** The compositor slots one frame of [plan] can need (at least 1). */
        fun slotsNeeded(plan: TimelineRenderPlan): Int =
            plan.runs.maxOfOrNull { run -> run.layers.sumOf { slots(it) } }?.coerceAtLeast(1) ?: 1

        private fun slots(l: LayerTrack): Int = when (l) {
            is LayerTrack.Clip -> if (l.samples is FrameSamples.Blend) 2 else 1
            is LayerTrack.Still -> 1
            is LayerTrack.Transition -> 2
        }

        fun compositing(c: ClipCompositing): Pair<Float, CompositeMode> = c.opacity to c.blend.compositeMode

        /** Transition progress easing: the model's one definition ([EasingMath], WP 2.1). */
        fun ease(e: Easing, p: Double): Double = EasingMath.apply(e, p)

        /** The canvas background (0xRRGGBB, display Rec.709 codes) as DWG linear, via the working codes. */
        fun backgroundLinear(rgb: Int, stage: ProjectStageSession): FloatArray {
            if (rgb == 0) return floatArrayOf(0f, 0f, 0f)
            val px = byteArrayOf((rgb shr 16).toByte(), (rgb shr 8).toByte(), rgb.toByte())
            val codes = stage.displayToWorking(px)?.takeIf { it.size >= 3 } ?: return floatArrayOf(0f, 0f, 0f)
            return FloatArray(3) { c ->
                val di = LayerCompositorRef.DiLog.codeToDi((codes[c].toInt() and 0xFFFF).toDouble())
                LayerCompositorRef.DiLog.decode(di).toFloat()
            }
        }
    }
}
