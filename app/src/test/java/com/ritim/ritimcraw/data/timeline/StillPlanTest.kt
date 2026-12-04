package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 3.2: the export / preview plans' still branch. */
class StillPlanTest {

    private fun src(id: String, kind: SourceKind) =
        MediaSource(id = id, uri = "content://x/$id", fingerprint = "fp-$id", kind = kind, access = Access.OK)

    private val sources = mapOf(
        "img" to src("img", SourceKind.IMAGE),
        "vid" to src("vid", SourceKind.MCRAW),
    )

    private fun project(vararg clips: TimelineClip) = TimelineProject(
        output = TimelineOutput(fps = 30),
        tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0), TimelineTrack("a", TrackKind.AUDIO, 1)),
        clips = clips.toList(),
    )

    private fun video(id: String, start: Double, d: Double) =
        TimelineClip(id, "v", "vid", FrameRange(0.0, d), FrameRange(start, start + d))

    private fun build(p: TimelineProject, fps: Double? = 30.0) = TimelineExportPlan.build(
        p, sources, fpsMeasured = { id -> if (id == "vid") fps else null }, frameCount = { id -> if (id == "vid") 100 else null },
    )

    @Test
    fun a_still_is_one_run_without_fps_or_frame_count() {
        val plan = build(project(video("a", 0.0, 10.0), StillClips.newStill("s", "v", "img", 12.0, 90.0)))
        assertEquals(102, plan.totalFrames)
        assertEquals(3, plan.entries.size)
        assertTrue(plan.entries[0] is TimelineExportPlan.Entry.Clip)
        assertEquals(TimelineExportPlan.Entry.Black(10, 2), plan.entries[1])
        assertEquals(TimelineExportPlan.Entry.Still("s", "img", 12, 90), plan.entries[2])
        assertTrue(plan.skips.isEmpty())
        assertTrue(!plan.audioSkipped)
    }

    @Test
    fun a_still_with_a_missing_or_non_image_source_renders_black_with_a_reason() {
        val missing = StillClips.newStill("m", "v", "gone", 0.0, 5.0)
        val wrong = StillClips.newStill("w", "v", "vid", 5.0, 5.0)
        val plan = build(project(missing, wrong))
        assertEquals(listOf(TimelineExportPlan.Entry.Black(0, 10)), plan.entries)
        assertEquals(
            listOf(TimelineExportPlan.ClipSkip.Reason.SOURCE_MISSING, TimelineExportPlan.ClipSkip.Reason.NOT_AN_IMAGE),
            plan.skips.map { it.reason },
        )
    }

    @Test
    fun an_image_source_on_a_video_kind_clip_keeps_the_old_honest_skip() {
        // Not a still (kind VIDEO): the pre-3.2 path decides — no measured fps -> skipped.
        val c = TimelineClip("x", "v", "img", FrameRange(0.0, 5.0), FrameRange(0.0, 5.0))
        val plan = build(project(c))
        assertEquals(TimelineExportPlan.ClipSkip.Reason.FPS_UNKNOWN, plan.skips.single().reason)
    }

    @Test
    fun the_preview_shows_a_still_frame_over_the_same_span() {
        val p = project(video("a", 0.0, 10.0), StillClips.newStill("s", "v", "img", 10.0, 20.0))
        val preview = TimelinePreviewPlan.build(p, sources, { id -> if (id == "vid") 30.0 else null }, { 100 })
        assertTrue(preview.atOutputFrame(9).frame is TimelinePreviewPlan.Frame.Clip)
        for (f in 10 until 30) {
            assertEquals(TimelinePreviewPlan.Frame.Still("s", "img"), preview.atOutputFrame(f).frame)
        }
        assertEquals(build(p).entries, preview.entries) // what you preview is what you export
        assertEquals(ClipTransform.DEFAULT, preview.transformOf("s"))
    }

    @Test
    fun a_video_only_project_plans_exactly_as_before() {
        val p = project(video("a", 0.0, 10.0), video("b", 12.0, 5.0))
        val plan = build(p)
        assertTrue(plan.entries.none { it is TimelineExportPlan.Entry.Still })
        assertEquals(3, plan.entries.size)
    }
}
