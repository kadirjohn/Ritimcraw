package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.LayerTrack
import com.ritim.ritimcraw.data.timeline.RenderRun
import com.ritim.ritimcraw.data.timeline.SourceFrame
import com.ritim.ritimcraw.data.timeline.SourceOrientation
import com.ritim.ritimcraw.data.timeline.StillClips
import com.ritim.ritimcraw.engine.DecodedStill
import com.ritim.ritimcraw.engine.PreviewFrame
import com.ritim.ritimcraw.engine.PreviewLayerSource
import com.ritim.ritimcraw.engine.PreviewSessionPool
import com.ritim.ritimcraw.engine.PreviewTiers
import com.ritim.ritimcraw.export.LayerFrame
import com.ritim.ritimcraw.export.ProjectStageSession
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap

/**
 * WP 1.4: the layered preview's layer develop over the [PreviewSessionPool] — the legacy preview's
 * own clip render (the clip's preview colour, exposure lane, POST_CLIP), read back into the working
 * space through the inverse Rec.709 OETF (the export's display-referred door: preview sessions have
 * no working-frame door; WP 13.3 removes the round trip), then the clip film. Exactly the legacy
 * preview's colour walk up to the project stage, which the layered executor runs once on the
 * composite.
 *
 * Runs on the layered preview thread (blocking: each render waits for the preview engine thread).
 */
internal class LayeredPreviewSources(
    private val pool: PreviewSessionPool,
    private val color: TimelinePreviewColor,
    private val stage: ProjectStageSession,
    private val postClip: (clipId: String, frame: PreviewFrame) -> PreviewFrame,
    /** The still's decoded image (blocking; the screen's still cache). */
    private val stillFor: (sourceId: String) -> DecodedStill?,
) : PreviewLayerSource {

    private val lanePts = ConcurrentHashMap<String, LongArray>()

    override fun beginFrame(run: RenderRun?) {
        val ids = HashSet<String>()
        fun add(l: LayerTrack?) {
            when (l) {
                is LayerTrack.Clip -> ids.add(l.sourceId)
                is LayerTrack.Transition -> { add(l.a); add(l.b) }
                is LayerTrack.Still, null -> Unit
            }
        }
        run?.layers?.forEach { add(it) }
        pool.pin(ids)
    }

    override fun develop(
        clipId: String, sourceId: String, sourceFrame: Int, outputFrame: Int,
        maxDim: Int, renderClass: PreviewTiers.RenderClass,
    ): LayerFrame? = runBlocking {
        val s = pool.acquire(sourceId) ?: return@runBlocking null
        val cc = color.clip(clipId, sourceId)
        val pts = if (!cc.needsPts) null else lanePts[sourceId] ?: LongArray(s.frames) { s.framePtsUs(it) }.also {
            if (it.none { p -> p < 0 }) lanePts[sourceId] = it
        }
        val pf = s.renderCached(
            sourceFrame, cc.gradeAt(sourceFrame, pts), maxDim,
            lutPath = cc.lutPath, renderClass = renderClass, chainWire = cc.chainWire,
        ).getOrNull()?.let { postClip(clipId, it) } ?: return@runBlocking null
        val working = toWorking(pf.argb, pf.width, pf.height) ?: return@runBlocking null
        val film = cc.film
        val filmed = film != null && stage.applyFilm(working, pf.width, pf.height, film, outputFrame)
        // The preview sessions render CONTAINER-UPRIGHT frames (ProjectCanvasPreview's orientation rule).
        val o = SourceOrientation.fromDegrees(s.orientationDeg)
        LayerFrame(working, pf.width, pf.height, SourceFrame(pf.width, pf.height, applied = o, metadata = o), filmed)
    }

    override fun still(clipId: String, sourceId: String, canvasW: Int, canvasH: Int): LayerFrame? {
        val d = stillFor(sourceId) ?: return null
        val b = d.bitmap
        if (b.isRecycled) return null
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        val pf = postClip(clipId, PreviewFrame(b.width, b.height, px))
        val working = toWorking(pf.argb, pf.width, pf.height) ?: return null
        return LayerFrame(working, pf.width, pf.height, StillClips.sourceFrame(b.width, b.height, d.exifOrientation))
    }

    private fun toWorking(argb: IntArray, w: Int, h: Int): ShortArray? {
        val n = w * h
        if (n <= 0 || argb.size < n) return null
        val rgb = ByteArray(n * 3)
        for (i in 0 until n) {
            val p = argb[i]
            rgb[3 * i] = (p shr 16).toByte()
            rgb[3 * i + 1] = (p shr 8).toByte()
            rgb[3 * i + 2] = p.toByte()
        }
        return stage.displayToWorking(rgb)?.takeIf { it.size >= n * 3 }
    }
}

/**
 * (WP 1.4) The LAYERED pump target's colour key: every clip layer's preview colour key (in plan
 * order) + the still / stage key — a colour change anywhere is a new target and a new executor cache.
 */
internal fun layeredColorKey(plan: com.ritim.ritimcraw.data.timeline.TimelineRenderPlan, color: TimelinePreviewColor): Int {
    var k = color.stillKey
    val seen = HashSet<String>()
    fun add(l: LayerTrack?) {
        when (l) {
            is LayerTrack.Clip -> if (seen.add(l.clipId)) k = 31 * k + color.clip(l.clipId, l.sourceId).key
            is LayerTrack.Transition -> { add(l.a); add(l.b) }
            is LayerTrack.Still, null -> Unit
        }
    }
    for (run in plan.runs) run.layers.forEach { add(it) }
    return k
}
