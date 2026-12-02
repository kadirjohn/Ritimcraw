package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 3.1 critical track rules only (owner: minimal tests) — docs/TRACKS.md. */
class TimelineTracksTest {

    private fun clip(id: String, track: String, start: Double, dur: Double) = TimelineClip(
        id = id,
        trackId = track,
        sourceId = "s1",
        sourceRange = FrameRange(0.0, dur),
        timelineRange = FrameRange(start, start + dur),
    )

    private val project = TimelineProject(
        tracks = listOf(
            TimelineTrack("v", TrackKind.VIDEO, 0),
            TimelineTrack("a1", TrackKind.AUDIO, 1),
            TimelineTrack("a2", TrackKind.AUDIO, 2),
        ),
        clips = listOf(clip("cv", "v", 0.0, 30.0), clip("ca", "a2", 10.0, 20.0)),
    )

    @Test
    fun delete_track_removes_its_clips_and_undo_brings_them_back_exactly() {
        val h = TimelineHistory(project)
        h.apply(TimelineEdit.DeleteTrack("a2"))
        assertNull(h.project.track("a2"))
        assertNull(h.project.clip("ca"))
        assertEquals(project, h.undo())
        // The last video track and a locked track cannot be deleted.
        assertSame(project, TimelineEdit.DeleteTrack("v").apply(project))
        val locked = TimelineEdit.SetTrackFlags("a2", locked = true).apply(project)
        assertSame(locked, TimelineEdit.DeleteTrack("a2").apply(locked))
    }

    @Test
    fun a_hidden_video_track_renders_black_in_the_export_and_preview_plan() {
        val sources = mapOf("s1" to MediaSource("s1", "content://x/s1", "fp", SourceKind.MCRAW, Access.OK))
        val hidden = TimelineEdit.SetTrackFlags("v", hidden = true).apply(project)
        val plan = TimelineExportPlan.build(hidden, sources, { 30.0 }, { 300 })
        assertTrue(plan.entries.none { it is TimelineExportPlan.Entry.Clip })
        assertEquals(TimelineExportPlan.build(project, sources, { 30.0 }, { 300 }).totalFrames, plan.totalFrames)
    }

    @Test
    fun a_locked_track_refuses_clip_edits_but_not_flags() {
        val locked = TimelineEdit.SetTrackFlags("a2", locked = true).apply(project)
        assertEquals("a2", TimelineTracks.lockedTrackFor(locked, TimelineEdit.MoveClip("ca", 40.0))?.id)
        assertEquals("a2", TimelineTracks.lockedTrackFor(locked, TimelineEdit.MoveClip("cv", 0.0, "a2"))?.id)
        assertEquals("a2", TimelineTracks.lockedTrackFor(locked, TimelineEdit.Batch(listOf(TimelineEdit.RemoveClip("ca"))))?.id)
        assertNull(TimelineTracks.lockedTrackFor(locked, TimelineEdit.SetTrackFlags("a2", muted = true)))
        assertNull(TimelineTracks.lockedTrackFor(locked, TimelineEdit.MoveClip("cv", 5.0)))
    }
}
