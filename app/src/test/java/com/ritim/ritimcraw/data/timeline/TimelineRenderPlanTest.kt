package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * WP 1.1 (feature expansion): the layered render plan's byte-identity guard
 * against [TimelineExportPlan] for projects that use no new feature, and the
 * [RenderPathSelector] truth table (+ the layered run split it unlocks).
 */
class TimelineRenderPlanTest {

    private fun src(id: String, kind: SourceKind = SourceKind.MCRAW) =
        MediaSource(id = id, uri = "content://x/$id", fingerprint = "fp-$id", kind = kind, access = Access.OK)

    private val sources = mapOf(
        "s30" to src("s30"), "s24" to src("s24"), "short" to src("short"),
        "nofps" to src("nofps"), "nocount" to src("nocount"), "img" to src("img", SourceKind.IMAGE),
    )
    private val fps = mapOf("s30" to 30.0, "s24" to 24.0, "short" to 30.0, "nocount" to 30.0, "img" to 30.0)
    private val counts = mapOf("s30" to 600, "s24" to 480, "short" to 20, "nofps" to 100)
    private val facts = TimelineSourceFacts(sources, { fps[it] }, { counts[it] })

    private fun clip(id: String, track: String, source: String?, srcStart: Double, start: Double, d: Double) =
        TimelineClip(id, track, source, FrameRange(srcStart, srcStart + d), FrameRange(start, start + d))

    private fun project(
        vararg clips: TimelineClip,
        tracks: List<TimelineTrack> = listOf(
            TimelineTrack("v", TrackKind.VIDEO, 0),
            TimelineTrack("a", TrackKind.AUDIO, 1),
        ),
        output: TimelineOutput = TimelineOutput(fps = 30),
        projectEnd: Double? = null,
    ) = TimelineProject(output = output, tracks = tracks, clips = clips.toList(), projectEnd = projectEnd)

    /** What one output frame shows, as a comparable string. */
    private fun exportAnswer(plan: TimelineExportPlan, k: Int): String =
        when (val e = plan.entries.first { k >= it.outputStart && k < it.outputEnd }) {
            is TimelineExportPlan.Entry.Clip -> "clip ${e.clipId}/${e.sourceId}@${e.sourceFrames[k - e.outputStart]}"
            is TimelineExportPlan.Entry.Still -> "still ${e.clipId}/${e.sourceId}"
            is TimelineExportPlan.Entry.Black -> "black"
        }

    private fun renderAnswer(plan: TimelineRenderPlan, k: Int): String {
        val run = plan.runAt(k)!!
        assertEquals("one layer at most for a legacy project", true, run.layers.size <= 1)
        return when (val l = run.layers.firstOrNull()) {
            null -> "black"
            is LayerTrack.Clip -> "clip ${l.clipId}/${l.sourceId}@${(l.samples as FrameSamples.Nearest).frames[k - run.outputStart]}"
            is LayerTrack.Still -> "still ${l.clipId}/${l.sourceId}"
            is LayerTrack.Transition -> error("no transitions in WP 1.1")
        }
    }

    private fun previewAnswer(plan: TimelinePreviewPlan, k: Int): String =
        when (val f = plan.atOutputFrame(k).frame) {
            is TimelinePreviewPlan.Frame.Clip -> "clip ${f.clipId}/${f.sourceId}@${f.sourceFrame}"
            is TimelinePreviewPlan.Frame.Still -> "still ${f.clipId}/${f.sourceId}"
            TimelinePreviewPlan.Frame.Black -> "black"
        }

    @Test
    fun legacy_projects_get_the_export_plans_source_indices_frame_by_frame() {
        val fixtures = listOf(
            // 30 -> 30 with trims, a gap and an explicit project-end tail.
            project(clip("c1", "v", "s30", 10.0, 0.0, 45.0), clip("c2", "v", "s30", 200.0, 60.0, 30.0), projectEnd = 120.0),
            // 24 fps source in a 29.97 project, fractional placement.
            project(
                clip("c1", "v", "s24", 3.0, 0.4, 100.0), clip("c2", "v", "s24", 0.0, 100.4, 50.0),
                output = TimelineOutput().withRate(FrameRate.NTSC_29_97),
            ),
            // Honest skips (missing, fps unknown, count unknown) render black.
            project(
                clip("m", "v", "gone", 0.0, 0.0, 10.0), clip("f", "v", "nofps", 0.0, 10.0, 10.0),
                clip("n", "v", "nocount", 0.0, 20.0, 10.0), clip("ok", "v", "s30", 0.0, 30.0, 10.0),
            ),
            // A still, a missing still and a video clip.
            project(
                clip("v1", "v", "s30", 0.0, 0.0, 12.0), StillClips.newStill("st", "v", "img", 12.0, 30.0),
                StillClips.newStill("gone", "v", "nope", 50.0, 10.0),
            ),
            // Overlap on one track (the earlier clip wins) + a clamp past a short source.
            project(clip("a", "v", "s30", 0.0, 0.0, 40.0), clip("b", "v", "short", 0.0, 30.0, 40.0)),
            // A hidden second video track, an audio tail, a soloed visible track.
            project(
                clip("v1", "v", "s30", 0.0, 5.0, 30.0), clip("h1", "v2", "s30", 0.0, 0.0, 60.0),
                clip("au", "a", "s30", 0.0, 0.0, 90.0),
                tracks = listOf(
                    TimelineTrack("v", TrackKind.VIDEO, 0, solo = true),
                    TimelineTrack("v2", TrackKind.VIDEO, 1, hidden = true),
                    TimelineTrack("a", TrackKind.AUDIO, 2),
                ),
            ),
        )
        for ((i, p) in fixtures.withIndex()) {
            assertEquals("fixture $i path", RenderPath.LEGACY, RenderPathSelector.select(p))
            val export = TimelineExportPlan.build(p, facts.sources, facts.fpsMeasured, facts.frameCount)
            val render = TimelineRenderPlan.build(p, facts)
            val preview = TimelinePreviewPlan.fromRenderPlan(render)
            val legacyPreview = TimelinePreviewPlan.build(p, facts.sources, facts.fpsMeasured, facts.frameCount)
            assertEquals("fixture $i total", export.totalFrames, render.totalFrames)
            assertEquals(listOf(export.width, export.height, export.backgroundRgb), listOf(render.width, render.height, render.backgroundRgb))
            assertEquals(export.rate, render.rate)
            assertEquals("fixture $i skips", export.skips, render.skips)
            assertEquals(0, render.runs.firstOrNull()?.outputStart ?: 0)
            assertEquals(render.totalFrames, render.runs.sumOf { it.frameCount })
            for (k in 0 until export.totalFrames) {
                val want = exportAnswer(export, k)
                assertEquals("fixture $i frame $k (render)", want, renderAnswer(render, k))
                assertEquals("fixture $i frame $k (preview)", want, previewAnswer(preview, k))
                assertEquals("fixture $i frame $k (legacy preview)", want, previewAnswer(legacyPreview, k))
            }
        }
    }

    @Test
    fun selector_truth_table_and_layered_runs() {
        val two = listOf(
            TimelineTrack("v", TrackKind.VIDEO, 0),
            TimelineTrack("v2", TrackKind.VIDEO, 1),
        )
        val base = clip("b", "v", "s30", 0.0, 0.0, 60.0)
        val top = clip("t", "v2", "s30", 100.0, 20.0, 20.0)
        fun sel(tracks: List<TimelineTrack>, vararg c: TimelineClip) = RenderPathSelector.select(project(*c, tracks = tracks))

        assertEquals(RenderPath.LEGACY, RenderPathSelector.select(TimelineProject()))
        assertEquals(RenderPath.LEGACY, sel(two, base)) // the second track is empty
        assertEquals(RenderPath.LAYERED, sel(two, base, top))
        assertEquals(RenderPath.LEGACY, sel(listOf(two[0], two[1].copy(hidden = true)), base, top))
        assertEquals(RenderPath.LAYERED, sel(listOf(two[0], two[1].copy(solo = true)), base, top))
        assertEquals(RenderPath.LAYERED, sel(listOf(two[0], two[1].copy(solo = true)), base)) // solo hides the only layer
        assertEquals(RenderPath.LEGACY, sel(listOf(two[0].copy(solo = true), two[1]), base))

        // Layered: edges 0 / 20 / 40 / 60 -> three runs; the middle stacks bottom -> top.
        val plan = TimelineRenderPlan.build(project(base, top, tracks = two), facts)
        assertEquals(listOf(0 to 20, 20 to 40, 40 to 60), plan.runs.map { it.outputStart to it.outputEnd })
        assertEquals(listOf(1, 2, 1), plan.runs.map { it.layers.size })
        val mid = plan.runs[1].layers.map { it as LayerTrack.Clip }
        assertEquals(listOf("b", "t"), mid.map { it.clipId })
        assertEquals(FrameSamples.Nearest(IntArray(20) { 20 + it }), mid[0].samples)
        assertEquals(FrameSamples.Nearest(IntArray(20) { 100 + it }), mid[1].samples)
        assertEquals(1, plan.runIndexAt(25))
        assertEquals(2, plan.runIndexAt(999)) // clamped to the last frame
    }
}
