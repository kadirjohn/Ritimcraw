package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.text.StyledCue
import com.ritim.ritimcraw.data.text.TextCue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TL-P1: changing the project fps RE-INTERPRETS every frame-grid number
 * (the TIMEBASE CONTRACT), so [TimelineOps.retime] re-samples all of them
 * with the DURATION preserved: frame' = round(frame * newFps / oldFps).
 */
class TimelineRetimeTest {

    private fun clip(
        id: String,
        trackId: String,
        start: Double,
        end: Double,
        srcStart: Double = start,
        linked: String? = null,
        cues: List<StyledCue>? = null,
    ) = TimelineClip(
        id = id,
        trackId = trackId,
        sourceId = "s-$id",
        sourceRange = FrameRange(srcStart, srcStart + (end - start)),
        timelineRange = FrameRange(start, end),
        linkedAudioId = linked,
        subtitleCues = cues,
    )

    private fun project(
        clips: List<TimelineClip>,
        fps: Int = 30,
        projectEnd: Double? = null,
        backgroundDuration: Double? = null,
    ) = TimelineProject(
        output = TimelineOutput(fps = fps),
        tracks = listOf(
            TimelineTrack("v", TrackKind.VIDEO, 0),
            TimelineTrack("a", TrackKind.AUDIO, 1),
            TimelineTrack("x", TrackKind.TEXT, 2),
        ),
        clips = clips,
        projectEnd = projectEnd,
        backgroundDuration = backgroundDuration,
    )

    private fun seconds(frames: Double, fps: Int) = frames / fps

    @Test
    fun same_fps_returns_the_same_project_instance() {
        val p = project(listOf(clip("c1", "v", 0.0, 90.0)))
        assertSame(p, TimelineOps.retime(p, 30))
    }

    @Test
    fun thirty_to_twentyfour_scales_ranges_and_sets_the_fps() {
        val p = project(listOf(clip("c1", "v", 30.0, 120.0, srcStart = 60.0)))
        val r = TimelineOps.retime(p, 24)
        assertEquals(24, r.output.fps)
        val c = r.clip("c1")!!
        assertEquals(FrameRange(24.0, 96.0), c.timelineRange)
        assertEquals(FrameRange(48.0, 120.0), c.sourceRange)
        // one real second in, three real seconds long — preserved
        assertEquals(1.0, seconds(c.timelineRange.start, 24), 1e-9)
        assertEquals(3.0, seconds(c.timelineRange.duration, 24), 1e-9)
    }

    @Test
    fun twentyfour_to_sixty_scales_up() {
        val p = project(listOf(clip("c1", "v", 24.0, 72.0)), fps = 24)
        val r = TimelineOps.retime(p, 60)
        assertEquals(FrameRange(60.0, 180.0), r.clip("c1")!!.timelineRange)
        assertEquals(60, r.output.fps)
    }

    @Test
    fun source_and_timeline_duration_stay_equal_after_rounding() {
        // 7 frames at 30 -> 5.6 at 24: edges round independently, but the
        // model's equal-duration invariant must still hold (init require).
        val p = project(listOf(clip("c1", "v", 3.0, 10.0, srcStart = 11.0)))
        val r = TimelineOps.retime(p, 24)
        val c = r.clip("c1")!!
        assertEquals(c.sourceRange.duration, c.timelineRange.duration, 0.0)
    }

    @Test
    fun adjacent_clips_stay_adjacent() {
        val p = project(listOf(clip("a", "v", 0.0, 37.0), clip("b", "v", 37.0, 91.0)))
        val r = TimelineOps.retime(p, 24)
        assertEquals(r.clip("a")!!.timelineRange.end, r.clip("b")!!.timelineRange.start, 0.0)
    }

    @Test
    fun a_one_frame_clip_stays_at_least_one_frame_when_downscaled() {
        val p = project(listOf(clip("c1", "v", 10.0, 11.0)))
        val r = TimelineOps.retime(p, 24)
        assertTrue(r.clip("c1")!!.timelineRange.duration >= 1.0)
        val r2 = TimelineOps.retime(project(listOf(clip("c1", "v", 10.0, 11.0)), fps = 60), 24)
        assertTrue(r2.clip("c1")!!.timelineRange.duration >= 1.0)
    }

    @Test
    fun a_zero_duration_clip_stays_zero_duration() {
        val p = project(listOf(clip("c1", "v", 10.0, 10.0)))
        assertEquals(0.0, TimelineOps.retime(p, 24).clip("c1")!!.timelineRange.duration, 0.0)
    }

    @Test
    fun fractional_edges_round_to_whole_frames() {
        val p = project(listOf(clip("c1", "v", 0.0, 4.0)))
        // 4 * 24/30 = 3.2 -> 3
        assertEquals(3.0, TimelineOps.retime(p, 24).clip("c1")!!.timelineRange.end, 0.0)
        // half rounds up: 5 * 24/30 = 4.0 exact; 15 * 25/30 = 12.5 -> 13
        val q = project(listOf(clip("c1", "v", 0.0, 15.0)))
        assertEquals(13.0, TimelineOps.retime(q, 25).clip("c1")!!.timelineRange.end, 0.0)
    }

    @Test
    fun subtitle_cues_in_microseconds_are_untouched() {
        val cue = StyledCue(TextCue(1_500_000L, 2_500_000L, "hi", "hi"))
        val p = project(listOf(clip("c1", "v", 0.0, 90.0, cues = listOf(cue))))
        val r = TimelineOps.retime(p, 24)
        assertEquals(listOf(cue), r.clip("c1")!!.subtitleCues)
    }

    @Test
    fun linked_pair_keeps_its_link_and_both_halves_scale_alike() {
        val v = clip("v1", "v", 30.0, 90.0, linked = "a1")
        val a = clip("a1", "a", 30.0, 90.0)
        val r = TimelineOps.retime(project(listOf(v, a)), 60)
        assertEquals("a1", r.clip("v1")!!.linkedAudioId)
        assertEquals(r.clip("v1")!!.timelineRange, r.clip("a1")!!.timelineRange)
        assertEquals(FrameRange(60.0, 180.0), r.clip("a1")!!.timelineRange)
    }

    @Test
    fun ids_tracks_and_other_clip_fields_are_preserved() {
        val p = project(listOf(clip("c1", "v", 30.0, 90.0)))
        val r = TimelineOps.retime(p, 24)
        assertEquals(p.tracks, r.tracks)
        assertEquals("v", r.clip("c1")!!.trackId)
        assertEquals("s-c1", r.clip("c1")!!.sourceId)
    }

    @Test
    fun project_end_and_background_duration_scale_too() {
        val p = project(listOf(clip("c1", "v", 0.0, 30.0)), projectEnd = 300.0, backgroundDuration = 240.0)
        val r = TimelineOps.retime(p, 24)
        assertEquals(240.0, r.projectEnd!!, 0.0)
        assertEquals(192.0, r.backgroundDuration!!, 0.0)
        val none = TimelineOps.retime(project(emptyList()), 24)
        assertEquals(null, none.projectEnd)
        assertEquals(null, none.backgroundDuration)
    }

    @Test
    fun resolved_length_in_seconds_is_preserved_within_one_frame() {
        val clips = listOf(
            clip("a", "v", 0.0, 133.0), clip("b", "v", 133.0, 301.0),
            clip("au", "a", 0.0, 420.0),
        )
        for (to in listOf(24, 25, 50, 60, 30)) {
            val p = project(clips)
            val r = TimelineOps.retime(p, to)
            val before = TimelineOps.resolveLength(p) / 30
            val after = TimelineOps.resolveLength(r) / to
            assertEquals("30 -> $to", before, after, 1.0 / to + 1e-9)
        }
    }

    @Test
    fun round_trip_back_stays_within_one_frame_per_edge() {
        val p = project(listOf(clip("c1", "v", 37.0, 211.0)))
        val back = TimelineOps.retime(TimelineOps.retime(p, 24), 30)
        val c = back.clip("c1")!!
        assertEquals(37.0, c.timelineRange.start, 1.0)
        assertEquals(211.0, c.timelineRange.end, 1.0)
    }

    @Test
    fun a_non_positive_fps_is_rejected() {
        val p = project(emptyList())
        try {
            TimelineOps.retime(p, 0)
            org.junit.Assert.fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    // ---- the transactions ----

    @Test
    fun retime_edit_is_one_history_step_and_undo_restores_the_exact_project() {
        val p = project(listOf(clip("c1", "v", 37.0, 211.0, srcStart = 5.0)), projectEnd = 250.0)
        val h = TimelineHistory(p)
        h.apply(TimelineEdit.Retime(24))
        assertEquals(24, h.project.output.fps)
        h.undo()
        assertEquals(p, h.project)
        assertTrue(!h.canUndo)
        h.redo()
        assertEquals(TimelineOps.retime(p, 24), h.project)
    }

    @Test
    fun retime_edit_to_the_same_fps_is_not_recorded() {
        val h = TimelineHistory(project(listOf(clip("c1", "v", 0.0, 90.0))))
        h.apply(TimelineEdit.Retime(30))
        assertTrue(!h.canUndo)
    }

    @Test
    fun set_output_with_an_equal_output_is_a_noop() {
        val h = TimelineHistory(project(listOf(clip("c1", "v", 0.0, 90.0))))
        h.apply(TimelineEdit.SetOutput(h.project.output))
        assertTrue(!h.canUndo)
    }

    @Test
    fun retimed_project_survives_the_store_round_trip() {
        val r = TimelineOps.retime(project(listOf(clip("c1", "v", 30.0, 120.0))), 24)
        val rendered = TimelineStore.mergeInto(null, r)
        assertEquals(r, TimelineStore.parseTimeline(rendered))
    }
}
