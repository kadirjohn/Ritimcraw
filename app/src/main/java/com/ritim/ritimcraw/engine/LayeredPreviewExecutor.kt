package com.ritim.ritimcraw.engine

import com.ritim.ritimcraw.data.timeline.RenderRun
import com.ritim.ritimcraw.data.timeline.TimelineRenderPlan
import com.ritim.ritimcraw.export.LayerCompositor
import com.ritim.ritimcraw.export.LayerFrame
import com.ritim.ritimcraw.export.LayerFrameCache
import com.ritim.ritimcraw.export.LayerSourceSessions
import com.ritim.ritimcraw.export.LayeredFrameExecutor
import com.ritim.ritimcraw.export.LayeredFrameOutcome
import com.ritim.ritimcraw.export.LayeredOutput
import com.ritim.ritimcraw.export.NativeLayerCompositor
import com.ritim.ritimcraw.export.ProjectStageSession
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/**
 * One preview layer developed to Working16 at the preview tier (WP 1.4). BLOCKING: called on the
 * layered preview thread; the implementation waits for its preview session's render (which runs on
 * the preview engine thread). Null = the layer is transparent this frame.
 */
interface PreviewLayerSource {
    /** Clip [clipId]'s [sourceFrame], long edge fitted to [maxDim], as Working16 (POST_CLIP + clip film applied). */
    fun develop(
        clipId: String, sourceId: String, sourceFrame: Int, outputFrame: Int,
        maxDim: Int, renderClass: PreviewTiers.RenderClass,
    ): LayerFrame?

    /** Still clip [clipId] decoded for a [canvasW] x [canvasH] canvas, as Working16. */
    fun still(clipId: String, sourceId: String, canvasW: Int, canvasH: Int): LayerFrame?

    /** The frame about to render needs [run]'s sources (the session pool pins them). */
    fun beginFrame(run: RenderRun?) {}
}

/**
 * WP 1.4 (plan §3.2): the LAYERED preview. The SAME per-frame walk as the layered export — this
 * class runs the export's [LayeredFrameExecutor] (layer develop -> [LayerCompositor] -> project
 * stage, which always runs on the layered output) on a canvas scaled to the preview tier, and
 * returns the display frame as a canvas-sized [PreviewFrame] (placement already applied: the
 * canvas preview draws it with the identity placement).
 *
 * THREADING: one dedicated thread ("ritimcraw-layered-preview") owns the compositors (the
 * [com.ritim.ritimcraw.engine.NativeCompositor] single-thread contract) and every executor;
 * [render] hops onto it. Layer develops block that thread while the preview engine thread renders.
 *
 * CACHING: the executor + its developed-frame cache are kept per (scene, canvas, tier, render
 * class) — two at most (the scrub tier and the settle tier); compositors per canvas size, two at
 * most. A new [Scene] (project / colour change) drops every executor at the next render.
 */
class LayeredPreviewExecutor(
    private val stage: ProjectStageSession,
    private val compositorFactory: (width: Int, height: Int, slots: Int) -> LayerCompositor = { w, h, s ->
        // Preview precision: RGBA16F accumulation (plan WP 1.2).
        NativeLayerCompositor(NativeCompositor.create(w, h, s, preferFloat32 = false))
    },
    private val log: ((String) -> Unit)? = null,
    private val cacheBudgetBytes: Long = defaultCacheBudget(),
) : AutoCloseable {

    /** What the preview composes: the render plan, the stage arguments, the layer develop, the colour key. */
    class Scene(
        val plan: TimelineRenderPlan,
        val output: LayeredOutput,
        val sources: PreviewLayerSource,
        /** Changes whenever any layer's or the stage's colour changes (executor caches are per key). */
        val colorKey: Int,
    )

    private val thread = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ritimcraw-layered-preview").apply { isDaemon = true }
    }
    private val dispatcher = thread.asCoroutineDispatcher()

    @Volatile private var scene: Scene? = null
    @Volatile private var closed = false

    // ---- confined to the layered preview thread ----
    private data class CompKey(val w: Int, val h: Int, val slots: Int)
    private data class ExecKey(val scene: Scene, val w: Int, val h: Int, val maxDim: Int, val cls: PreviewTiers.RenderClass)
    private val compositors = LinkedHashMap<CompKey, LayerCompositor>(4, 0.75f, true)
    private val compositorFailed = HashSet<CompKey>()
    private val executors = LinkedHashMap<ExecKey, LayeredFrameExecutor>(4, 0.75f, true)
    private var executorScene: Scene? = null

    /** Swaps the scene (any thread); null = nothing to compose (render answers null). */
    fun setScene(s: Scene?) {
        scene = s
    }

    /**
     * Composes output frame [outputFrame] with the canvas long edge fitted to [maxDim]
     * (<= 0 = the paused cap). Null when there is no scene, the compositor cannot start, or the
     * frame failed (the caller keeps / blanks its preview).
     */
    suspend fun render(outputFrame: Int, maxDim: Int, renderClass: PreviewTiers.RenderClass): PreviewFrame? {
        if (closed) return null
        return withContext(dispatcher) { renderOnThread(outputFrame, maxDim, renderClass) }
    }

    private fun renderOnThread(outputFrame: Int, maxDim: Int, renderClass: PreviewTiers.RenderClass): PreviewFrame? {
        val sc = scene ?: return null
        if (closed || sc.plan.totalFrames <= 0) return null
        if (executorScene !== sc) {
            executors.clear()
            compositorFailed.clear()
            executorScene = sc
        }
        val dim = if (maxDim <= 0) PreviewTiers.PAUSED_MAX_DIM else maxDim
        val (w, h) = canvasFor(sc.plan.width, sc.plan.height, dim)
        val slots = LayeredFrameExecutor.slotsNeeded(sc.plan)
        val compositor = compositorFor(CompKey(w, h, slots)) ?: return null
        val key = ExecKey(sc, w, h, dim, renderClass)
        val exec = executors[key] ?: newExecutor(sc, w, h, dim, renderClass, compositor).also {
            executors[key] = it
            while (executors.size > MAX_EXECUTORS) executors.remove(executors.keys.first())
        }
        sc.sources.beginFrame(sc.plan.runAt(outputFrame))
        return when (val o = exec.renderOutputFrame(outputFrame.coerceIn(0, sc.plan.totalFrames - 1))) {
            is LayeredFrameOutcome.Sdr -> PreviewFrame(w, h, argbOf(o.rgb, w * h))
            is LayeredFrameOutcome.Hdr -> null // the preview never asks for an HDR delivery
            is LayeredFrameOutcome.Failed -> {
                log?.invoke("timeline layered preview: frame=$outputFrame ${o.reason}")
                null
            }
        }
    }

    private fun newExecutor(
        sc: Scene, w: Int, h: Int, dim: Int, cls: PreviewTiers.RenderClass, compositor: LayerCompositor,
    ): LayeredFrameExecutor {
        val sessions = object : LayerSourceSessions {
            override fun develop(clipId: String, sourceId: String, sourceFrame: Int, outputFrame: Int): LayerFrame? =
                sc.sources.develop(clipId, sourceId, sourceFrame, outputFrame, dim, cls)

            override fun still(clipId: String, sourceId: String): LayerFrame? = sc.sources.still(clipId, sourceId, w, h)
        }
        return LayeredFrameExecutor(
            plan = sc.plan.copy(width = w, height = h),
            sessions = sessions,
            compositor = compositor,
            stage = stage,
            output = sc.output,
            graphics = null, // WP 1.5 / 5.x: titles draw in the Compose layer in the preview
            frameCache = LayerFrameCache(cacheBudgetBytes),
            log = log,
        )
    }

    private fun compositorFor(key: CompKey): LayerCompositor? {
        compositors[key]?.let { return it }
        if (key in compositorFailed) return null
        val c = try {
            compositorFactory(key.w, key.h, key.slots)
        } catch (e: Throwable) {
            compositorFailed.add(key)
            log?.invoke("timeline layered preview: compositor ${key.w}x${key.h} could not start: ${e.message}")
            return null
        }
        compositors[key] = c
        while (compositors.size > MAX_COMPOSITORS) {
            val oldKey = compositors.keys.first()
            val old = compositors.remove(oldKey) ?: break
            // Executors drawing through the closed compositor go with it.
            executors.keys.removeAll { it.w == oldKey.w && it.h == oldKey.h }
            runCatching { old.close() }
        }
        return c
    }

    /** Closes every compositor on its own thread, then the thread. Idempotent; never blocks the caller. */
    override fun close() {
        if (closed) return
        closed = true
        scene = null
        thread.execute {
            executors.clear()
            compositors.values.forEach { runCatching { it.close() } }
            compositors.clear()
        }
        thread.shutdown()
    }

    companion object {
        private const val MAX_EXECUTORS = 2
        private const val MAX_COMPOSITORS = 2

        /** Preview frame cache: min(64 MB, maxMemory / 8) — the export's rule scaled to the preview. */
        fun defaultCacheBudget(maxMemory: Long = Runtime.getRuntime().maxMemory()): Long =
            minOf(64L * 1024L * 1024L, maxMemory / 8)

        /** The project canvas with its long edge fitted to [maxDim] (aspect kept, never upscaled, >= 2 px, even). */
        fun canvasFor(width: Int, height: Int, maxDim: Int): Pair<Int, Int> {
            val long = maxOf(width, height)
            if (maxDim <= 0 || long <= maxDim) return width to height
            val s = maxDim.toDouble() / long
            fun even(v: Double) = (Math.round(v / 2.0).toInt() * 2).coerceAtLeast(2)
            return even(width * s) to even(height * s)
        }

        /** Display RGB888 -> opaque ARGB. */
        fun argbOf(rgb: ByteArray, n: Int): IntArray = IntArray(n) { i ->
            -0x1000000 or
                ((rgb[3 * i].toInt() and 0xFF) shl 16) or
                ((rgb[3 * i + 1].toInt() and 0xFF) shl 8) or
                (rgb[3 * i + 2].toInt() and 0xFF)
        }
    }
}
