package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 3.5: the render-graph contract (slot order, identity skipping, the
 * per-clip vs composite split), plus the WP 3.3 preview-plan plumbing:
 * the preview draws the export plan's own canvas with the same decoded
 * transforms the exporter reads.
 */
class RenderGraphTest {

    private class Recording(override val id: String, override val isIdentity: Boolean = false) : RenderStage {
        val seen = ArrayList<StageFrame>()
        override fun apply(frame: StageFrame) {
            seen += frame
        }
    }

    @Test
    fun slot_order_is_source_clip_composite_output() {
        assertEquals(
            listOf(
                RenderGraph.Slot.SOURCE, RenderGraph.Slot.POST_CLIP, RenderGraph.Slot.TRANSFORM_COMPOSITE,
                RenderGraph.Slot.POST_COMPOSITE, RenderGraph.Slot.OUTPUT,
            ),
            RenderGraph.ORDER,
        )
    }

    @Test
    fun the_empty_graph_is_identity_and_runs_nothing() {
        val g = RenderGraph.IDENTITY
        assertTrue(g.isIdentityFor("any"))
        val rgb = ByteArray(12) { 5 }
        g.runPostClip("any", StageFrame.Rgb888(rgb, 2, 2))
        g.runPostComposite(StageFrame.Rgb888(rgb, 2, 2))
        assertTrue(rgb.all { it == 5.toByte() })
    }

    @Test
    fun per_clip_stages_run_only_for_their_clip_and_identity_stages_are_skipped() {
        val gradeA = Recording("clip-grade")
        val skipped = Recording("noop", isIdentity = true)
        val project = Recording("project-grade")
        val g = RenderGraph(
            clipStages = { id -> if (id == "a") listOf(gradeA, skipped) else emptyList() },
            compositeStages = listOf(project),
        )
        assertFalse(g.isIdentityFor("a"))
        assertFalse(g.isIdentityFor("b")) // the composite stage is real for every clip
        g.runPostClip("a", StageFrame.Argb(IntArray(4), 2, 2))
        g.runPostClip("b", StageFrame.Argb(IntArray(4), 2, 2))
        g.runPostComposite(StageFrame.Rgb888(ByteArray(12), 2, 2))
        assertEquals(1, gradeA.seen.size)
        assertEquals(0, skipped.seen.size)
        assertEquals(1, project.seen.size)
    }

    // ---- WP 3.3: the preview plan carries the export's canvas + transforms ----

    private fun source(id: String) = MediaSource(
        id = id, uri = "content://x/$id", fingerprint = "fp-$id", kind = SourceKind.MCRAW, access = Access.OK,
    )

    @Test
    fun preview_plan_canvas_and_transforms_are_the_exports() {
        val fit = ClipTransform(mode = ClipTransform.Mode.FIT, rotationDeg = 12.0)
        val project = TimelineProject(
            output = TimelineOutput(width = 1081, height = 1921, fps = 30),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
            clips = listOf(
                TimelineClip("a", "v", "s1", FrameRange(0.0, 3.0), FrameRange(0.0, 3.0), transform = ClipTransformWire.encode(fit)),
                TimelineClip("b", "v", "s1", FrameRange(3.0, 6.0), FrameRange(3.0, 6.0)),
            ),
        )
        val sources = mapOf("s1" to source("s1"))
        val preview = TimelinePreviewPlan.build(project, sources, { 30.0 }, { 100 })
        val export = TimelineExportPlan.build(project, sources, { 30.0 }, { 100 })
        assertEquals(export.width, preview.canvasWidth)
        assertEquals(export.height, preview.canvasHeight)
        assertEquals(CanvasSize.of(project.output), CanvasSize(preview.canvasWidth, preview.canvasHeight))
        assertEquals(fit, preview.transformOf("a"))
        assertEquals(ClipTransform.DEFAULT, preview.transformOf("b")) // missing -> FILL
        assertEquals(ClipTransform.DEFAULT, preview.transformOf("unknown"))
    }
}
