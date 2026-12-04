package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.timeline.ClipKind
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineEdit
import com.ritim.ritimcraw.data.timeline.TimelineHistory
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineTrack
import com.ritim.ritimcraw.data.timeline.TrackKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 2.3 · where the media panel's picked sources land (docs/MEDIA_PANEL.md §4). */
class MediaPanelPlannerTest {

    private fun video(id: String, frames: Int = 100, access: Access = Access.OK) = MediaSource(
        id = id, uri = "content://$id", fingerprint = "fp-$id",
        kind = SourceKind.ENCODED, access = access, frameCount = frames,
    )

    private fun audio(id: String, durationUs: Long = 2_000_000L) = MediaSource(
        id = id, uri = "content://$id", fingerprint = "fp-$id",
        kind = SourceKind.AUDIO, access = Access.OK, durationUs = durationUs,
    )

    private fun image(id: String) = MediaSource(
        id = id, uri = "content://$id", fingerprint = "fp-$id",
        kind = SourceKind.IMAGE, access = Access.OK, width = 100, height = 100,
    )

    /** v (video), a1 + a2 (audio), t (text) at 30 fps. */
    private fun project(vararg clips: TimelineClip) = TimelineProject(
        output = TimelineOutput(fps = 30),
        tracks = listOf(
            TimelineTrack("v", TrackKind.VIDEO, 0),
            TimelineTrack("a1", TrackKind.AUDIO, 1),
            TimelineTrack("a2", TrackKind.AUDIO, 2),
            TimelineTrack("t", TrackKind.TEXT, 3),
        ),
        clips = clips.toList(),
    )

    private fun clip(id: String, track: String, start: Double, end: Double) =
        TimelineClip(id, track, "x", FrameRange(0.0, end - start), FrameRange(start, end))

    private fun ids(): () -> String {
        var n = 0
        return { "n${n++}" }
    }

    private fun plan(
        p: TimelineProject,
        type: MediaPanelType,
        picked: List<MediaSource>,
        playhead: Double = 0.0,
        pair: (MediaSource) -> Boolean = { false },
    ) = MediaPanelPlanner.plan(p, type, picked, playhead, pair, ids())

    // ---- video: the pre-WP 2.3 rule verbatim --------------------------------

    @Test
    fun video_appends_at_the_end_of_the_video_track_whatever_the_playhead() {
        val p = project(clip("c0", "v", 0.0, 50.0))
        val r = plan(p, MediaPanelType.VIDEO, listOf(video("s", 120)), playhead = 10.0)!!
        val placed = r.placed.single()
        assertEquals("v", placed.trackId)
        assertEquals(FrameRange(50.0, 170.0), placed.timelineRange)
        assertEquals(FrameRange(0.0, 120.0), placed.sourceRange)
        assertEquals(ClipKind.VIDEO, placed.kind)
        assertTrue(r.edit is TimelineEdit.AddClip)
        assertEquals(placed.id, r.selectClipId)
    }

    @Test
    fun an_unprobed_video_gets_the_documented_placeholder_length() {
        val r = plan(project(), MediaPanelType.VIDEO, listOf(video("s", 0)))!!
        assertEquals(TimelineGeometry.UNKNOWN_DURATION_FRAMES, r.placed.single().timelineRange.duration, 0.0)
    }

    @Test
    fun video_with_known_audio_enters_as_the_linked_pair() {
        val r = plan(project(), MediaPanelType.VIDEO, listOf(video("s", 60)), pair = { true })!!
        val edit = r.edit as TimelineEdit.AddClipPair
        assertEquals("a1", edit.audio.trackId)
        assertEquals(edit.video.timelineRange, edit.audio.timelineRange)
        val after = edit.apply(project())
        assertEquals(edit.audio.id, after.clip(edit.video.id)!!.linkedAudioId)
    }

    @Test
    fun several_videos_go_back_to_back_as_one_undo_step() {
        val p = project(clip("c0", "v", 0.0, 30.0))
        val r = plan(p, MediaPanelType.VIDEO, listOf(video("s1", 10), video("s2", 20), video("s3", 5)), pair = { it.id == "s2" })!!
        assertEquals(listOf(30.0, 40.0, 60.0), r.placed.map { it.timelineRange.start })
        assertEquals(r.placed.last().id, r.selectClipId)
        val h = TimelineHistory(p)
        val after = h.apply(r.edit)
        assertEquals(1 + 3 + 1, after.clips.size) // c0 + three videos + s2's audio half
        h.undo()
        assertEquals(p, h.project)
        val redone = h.redo()
        assertEquals(after, redone) // the SAME ids come back
        assertFalse(h.canRedo)
    }

    @Test
    fun video_without_an_audio_track_never_mints_a_pair() {
        val p = TimelineProject(tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)))
        val r = MediaPanelPlanner.plan(p, MediaPanelType.VIDEO, listOf(video("s")), 0.0, { true }, ids())!!
        assertTrue(r.edit is TimelineEdit.AddClip)
    }

    // ---- audio ---------------------------------------------------------------

    @Test
    fun audio_lands_at_the_playhead_on_the_first_free_audio_track_as_an_audio_clip() {
        val r = plan(project(), MediaPanelType.AUDIO, listOf(audio("m", 2_000_000L)), playhead = 45.0)!!
        val c = r.placed.single()
        assertEquals("a1", c.trackId)
        assertEquals(ClipKind.AUDIO, c.kind)
        assertEquals("m", c.sourceId)
        assertEquals(FrameRange(45.0, 105.0), c.timelineRange) // 2 s at 30 fps
        assertEquals(FrameRange(0.0, 60.0), c.sourceRange)
        assertNull(c.linkedAudioId)
    }

    @Test
    fun a_busy_first_track_sends_the_clip_to_the_next_audio_track_at_the_playhead() {
        val p = project(clip("b", "a1", 0.0, 200.0))
        val c = plan(p, MediaPanelType.AUDIO, listOf(audio("m")), playhead = 50.0)!!.placed.single()
        assertEquals("a2", c.trackId)
        assertEquals(50.0, c.timelineRange.start, 0.0)
    }

    @Test
    fun when_every_audio_track_is_busy_the_earliest_gap_that_holds_the_clip_wins() {
        // a1: busy 0..100 and 130..300 (gap 100..130 is too short for 60)
        // a2: busy 0..150 -> free from 150
        val p = project(
            clip("x1", "a1", 0.0, 100.0),
            clip("x2", "a1", 130.0, 300.0),
            clip("y1", "a2", 0.0, 150.0),
        )
        val c = plan(p, MediaPanelType.AUDIO, listOf(audio("m")), playhead = 20.0)!!.placed.single()
        assertEquals("a2", c.trackId)
        assertEquals(150.0, c.timelineRange.start, 0.0)
        // A gap that fits on the upper track wins the tie.
        val q = project(clip("x1", "a1", 0.0, 100.0), clip("y1", "a2", 0.0, 100.0))
        val d = plan(q, MediaPanelType.AUDIO, listOf(audio("m")), playhead = 20.0)!!.placed.single()
        assertEquals("a1", d.trackId)
        assertEquals(100.0, d.timelineRange.start, 0.0)
    }

    @Test
    fun touching_edges_do_not_count_as_an_overlap() {
        val p = project(clip("x1", "a1", 0.0, 50.0), clip("x2", "a1", 110.0, 200.0))
        val c = plan(p, MediaPanelType.AUDIO, listOf(audio("m")), playhead = 50.0)!!.placed.single()
        assertEquals("a1", c.trackId) // 50..110 exactly fits the 60-frame clip
        assertEquals(FrameRange(50.0, 110.0), c.timelineRange)
    }

    @Test
    fun several_audio_sources_go_back_to_back_from_the_playhead_in_one_step() {
        val r = plan(project(), MediaPanelType.AUDIO, listOf(audio("m1", 1_000_000L), audio("m2", 2_000_000L)), playhead = 10.0)!!
        assertEquals(listOf(FrameRange(10.0, 40.0), FrameRange(40.0, 100.0)), r.placed.map { it.timelineRange })
        assertTrue(r.placed.all { it.trackId == "a1" })
        assertTrue(r.edit is TimelineEdit.Batch)
    }

    @Test
    fun audio_length_is_the_floored_probe_duration_on_the_project_grid() {
        assertEquals(66.0, MediaPanelPlanner.audioDurationFrames(2_229_000L, 30), 0.0) // 66.87 -> 66
        assertEquals(1.0, MediaPanelPlanner.audioDurationFrames(1_000L, 30), 0.0)
        assertEquals(TimelineGeometry.UNKNOWN_DURATION_FRAMES, MediaPanelPlanner.audioDurationFrames(0L, 30), 0.0)
    }

    @Test
    fun a_project_without_an_audio_track_gets_no_audio_clip_and_no_new_track() {
        val p = TimelineProject(tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)))
        assertNull(MediaPanelPlanner.plan(p, MediaPanelType.AUDIO, listOf(audio("m")), 0.0, { false }, ids()))
    }

    // ---- refusals ------------------------------------------------------------

    @Test
    fun images_become_3_second_stills_from_the_playhead_one_after_another() {
        val p = plan(project(), MediaPanelType.IMAGE, listOf(image("i1"), image("i2")), playhead = 30.0)!!
        assertEquals(2, p.placed.size)
        val (a, b) = p.placed
        assertEquals(ClipKind.IMAGE, a.kind)
        assertEquals("v", a.trackId)
        assertEquals(FrameRange(30.0, 120.0), a.timelineRange) // 3 s at 30 fps
        assertEquals(FrameRange(120.0, 210.0), b.timelineRange)
        assertEquals(b.id, p.selectClipId)
        assertTrue(p.edit is TimelineEdit.Batch)
    }

    @Test
    fun offline_or_wrong_type_sources_are_skipped_and_nothing_left_is_no_plan() {
        assertNull(plan(project(), MediaPanelType.VIDEO, listOf(video("s", access = Access.GONE))))
        assertNull(plan(project(), MediaPanelType.VIDEO, listOf(audio("m"))))
        assertNull(plan(project(), MediaPanelType.AUDIO, emptyList()))
        val r = plan(project(), MediaPanelType.VIDEO, listOf(video("ok"), video("lost", access = Access.LOST)))!!
        assertEquals(listOf("ok"), r.placed.map { it.sourceId })
    }

    @Test
    fun an_empty_batch_is_a_no_op_the_history_does_not_record() {
        val p = project()
        val h = TimelineHistory(p)
        h.apply(TimelineEdit.Batch(emptyList()))
        assertFalse(h.canUndo)
    }
}
