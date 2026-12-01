package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TL-M4a: the CENTER-FIXED playhead's virtual viewport (pure JVM — the
 * pointer/animation WIRING is device-verified, the RULES are tested here).
 *
 * The playhead sits at the lane area's horizontal centre; scrolling IS
 * moving the playhead frame, and every on-screen x is derived from the
 * frame DISTANCE to the playhead — so no layout anywhere is as wide as the
 * timeline (the old content box hit Compose's ~262143px ceiling).
 */
class TimelineViewportTest {

    private val eps = 1e-3f

    private fun clip(start: Double, end: Double, id: String = "c") = TimelineClip(
        id = id,
        trackId = "v",
        sourceId = "s",
        sourceRange = FrameRange(0.0, end - start),
        timelineRange = FrameRange(start, end),
    )

    // ---- frame <-> screen x ----

    @Test
    fun playhead_frame_maps_to_the_center() {
        assertEquals(500f, TimelineViewport.frameToScreenX(100.0, 100.0, 500f, 10f), 0f)
    }

    @Test
    fun later_frames_are_to_the_right_earlier_to_the_left() {
        assertEquals(600f, TimelineViewport.frameToScreenX(110.0, 100.0, 500f, 10f), eps)
        assertEquals(400f, TimelineViewport.frameToScreenX(90.0, 100.0, 500f, 10f), eps)
    }

    @Test
    fun a_huge_frame_keeps_single_frame_precision_because_the_distance_is_relative() {
        // 6e7 > 2^24: a Float frame would round 60000001 to 60000000 and
        // lose the whole frame. The relative (Double) distance keeps it.
        val px = 192f
        assertEquals(500f + 192f, TimelineViewport.frameToScreenX(60_000_001.0, 60_000_000.0, 500f, px), 0f)
        assertEquals(500f - 192f, TimelineViewport.frameToScreenX(59_999_999.0, 60_000_000.0, 500f, px), 0f)
    }

    @Test
    fun screen_x_to_frame_is_the_inverse_at_a_huge_frame() {
        val px = 192f
        val f = TimelineViewport.screenXToFrame(500f + 192f, 60_000_000.0, 500f, px)
        assertEquals(60_000_001.0, f, 1e-9)
        val g = TimelineViewport.screenXToFrame(500f, 60_000_000.0, 500f, px)
        assertEquals(60_000_000.0, g, 0.0)
    }

    @Test
    fun round_trip_returns_the_same_frame() {
        for (frame in listOf(0.0, 1.0, 37.0, 1234.0, 7_200_000.0)) {
            val x = TimelineViewport.frameToScreenX(frame, 1000.0, 360f, 7.5f)
            assertEquals(frame, TimelineViewport.screenXToFrame(x, 1000.0, 360f, 7.5f), 1e-3)
        }
    }

    @Test
    fun degenerate_scale_or_playhead_collapses_to_the_center_never_nan() {
        for (bad in listOf(0f, -4f, Float.NaN, Float.POSITIVE_INFINITY)) {
            val x = TimelineViewport.frameToScreenX(50.0, 10.0, 500f, bad)
            assertTrue("px=$bad -> $x", x.isFinite())
            assertEquals(500f, TimelineViewport.frameToScreenX(50.0, 10.0, 500f, bad), 0f)
            assertEquals(10.0, TimelineViewport.screenXToFrame(123f, 10.0, 500f, bad), 0.0)
        }
        assertEquals(500f, TimelineViewport.frameToScreenX(Double.NaN, 10.0, 500f, 4f), 0f)
        assertEquals(500f, TimelineViewport.frameToScreenX(5.0, Double.NaN, 500f, 4f), 0f)
    }

    @Test
    fun negative_frames_map_left_of_a_zero_playhead() {
        assertEquals(460f, TimelineViewport.frameToScreenX(-10.0, 0.0, 500f, 4f), eps)
    }

    // ---- visible window ----

    @Test
    fun visible_range_is_the_playhead_plus_minus_half_the_viewport_and_margin() {
        val w = TimelineViewport.visibleFrameRange(100.0, 1000f, 10f, 50f)
        assertEquals(45.0, w.start, 1e-9)
        assertEquals(155.0, w.end, 1e-9)
    }

    @Test
    fun visible_range_is_not_floored_at_zero_the_ruler_clamps_it_itself() {
        val w = TimelineViewport.visibleFrameRange(2.0, 1000f, 10f, 0f)
        assertEquals(-48.0, w.start, 1e-9)
    }

    @Test
    fun visible_range_degenerate_scale_is_the_empty_window_at_the_playhead() {
        for (bad in listOf(0f, -1f, Float.NaN)) {
            val w = TimelineViewport.visibleFrameRange(100.0, 1000f, bad, 50f)
            assertEquals(100.0, w.start, 0.0)
            assertEquals(100.0, w.end, 0.0)
        }
    }

    // ---- clamp + scrub delta ----

    @Test
    fun clamp_playhead_holds_zero_and_length() {
        assertEquals(0.0, TimelineViewport.clampPlayhead(-5.0, 300.0), 0.0)
        assertEquals(300.0, TimelineViewport.clampPlayhead(999.0, 300.0), 0.0)
        assertEquals(120.5, TimelineViewport.clampPlayhead(120.5, 300.0), 0.0)
    }

    @Test
    fun clamp_playhead_is_safe_for_nan_and_empty_length() {
        assertEquals(0.0, TimelineViewport.clampPlayhead(Double.NaN, 300.0), 0.0)
        assertEquals(0.0, TimelineViewport.clampPlayhead(50.0, 0.0), 0.0)
        assertEquals(0.0, TimelineViewport.clampPlayhead(50.0, -9.0), 0.0)
        assertEquals(0.0, TimelineViewport.clampPlayhead(50.0, Double.NaN), 0.0)
    }

    @Test
    fun scrub_delta_moves_the_playhead_against_the_finger() {
        // content follows the finger: finger right -> earlier time
        assertEquals(-10.0, TimelineViewport.scrubDelta(100f, 10f), 1e-9)
        assertEquals(10.0, TimelineViewport.scrubDelta(-100f, 10f), 1e-9)
        assertEquals(0.0, TimelineViewport.scrubDelta(0f, 10f), 0.0)
    }

    @Test
    fun scrub_delta_degenerate_input_is_zero() {
        assertEquals(0.0, TimelineViewport.scrubDelta(100f, 0f), 0.0)
        assertEquals(0.0, TimelineViewport.scrubDelta(100f, -1f), 0.0)
        assertEquals(0.0, TimelineViewport.scrubDelta(100f, Float.NaN), 0.0)
        assertEquals(0.0, TimelineViewport.scrubDelta(Float.NaN, 10f), 0.0)
    }

    // ---- clip rect (viewport-CLIPPED) ----

    // viewport 1000px, centre 500, 10px/frame, playhead at frame 100:
    // frame 50 -> x=0, frame 150 -> x=1000.
    private fun rect(c: TimelineClip, playhead: Double = 100.0, px: Float = 10f) =
        TimelineViewport.clipRectOnScreen(c, playhead, 500f, px, 1000f)

    @Test
    fun a_clip_fully_inside_is_unclipped() {
        val r = rect(clip(60.0, 90.0))!!
        assertEquals(100f, r.left, eps)
        assertEquals(400f, r.right, eps)
        assertFalse(r.clippedStart)
        assertFalse(r.clippedEnd)
    }

    @Test
    fun a_clip_running_off_the_right_is_cut_at_the_viewport() {
        val r = rect(clip(100.0, 200.0))!!
        assertEquals(500f, r.left, eps)
        assertEquals(1000f, r.right, eps)
        assertFalse(r.clippedStart)
        assertTrue(r.clippedEnd)
        assertEquals(1500.0, r.fullRight, 1e-6)
    }

    @Test
    fun a_clip_running_off_the_left_is_cut_at_zero() {
        val r = rect(clip(0.0, 100.0))!!
        assertEquals(0f, r.left, eps)
        assertEquals(500f, r.right, eps)
        assertTrue(r.clippedStart)
        assertFalse(r.clippedEnd)
        assertEquals(-500.0, r.fullLeft, 1e-6)
    }

    @Test
    fun a_clip_wider_than_the_viewport_is_cut_on_both_sides() {
        val r = rect(clip(0.0, 1000.0))!!
        assertEquals(0f, r.left, 0f)
        assertEquals(1000f, r.right, 0f)
        assertTrue(r.clippedStart)
        assertTrue(r.clippedEnd)
    }

    @Test
    fun a_clip_completely_outside_is_null() {
        assertNull(rect(clip(0.0, 40.0)))
        assertNull(rect(clip(200.0, 300.0)))
    }

    @Test
    fun a_clip_merely_touching_the_viewport_edge_is_null() {
        assertNull(rect(clip(0.0, 50.0))) // right edge exactly at x=0
        assertNull(rect(clip(150.0, 200.0))) // left edge exactly at x=1000
    }

    @Test
    fun a_zero_width_clip_is_null() {
        assertNull(rect(clip(100.0, 100.0)))
    }

    @Test
    fun the_clipped_width_never_exceeds_the_viewport_even_for_an_hour_at_max_zoom() {
        // 1h @ 30fps = 108000 frames at 192px/frame = 20.7M px of block:
        // the rect handed to layout is still at most the viewport wide
        // (Compose cannot represent a size above 262143px).
        val px = 192f
        val r = TimelineViewport.clipRectOnScreen(
            clip(0.0, 108_000.0), playhead = 54_000.0, centerX = 500f, pxPerFrame = px, viewportPx = 1000f,
        )!!
        assertTrue(r.right - r.left <= 1000f)
        assertTrue(r.fullRight - r.fullLeft > 20_000_000.0)
        assertTrue((r.right - r.left) < 262_143f)
    }

    @Test
    fun the_rect_of_a_two_hour_60fps_timeline_at_max_zoom_stays_finite_and_in_viewport() {
        val len = 7_200_000.0
        val r = TimelineViewport.clipRectOnScreen(
            clip(0.0, len), playhead = len / 2, centerX = 500f, pxPerFrame = 192f, viewportPx = 1000f,
        )!!
        assertTrue(r.left.isFinite() && r.right.isFinite())
        assertTrue(r.left >= 0f && r.right <= 1000f)
    }

    @Test
    fun rect_edge_precision_holds_at_a_huge_playhead() {
        // clip starts exactly 1 frame after a 6e7 playhead
        val r = TimelineViewport.clipRectOnScreen(
            clip(60_000_001.0, 60_000_011.0), 60_000_000.0, 500f, 10f, 1000f,
        )!!
        assertEquals(510f, r.left, 0f)
        assertEquals(610f, r.right, 0f)
    }

    @Test
    fun rect_degenerate_scale_is_null() {
        assertNull(TimelineViewport.clipRectOnScreen(clip(0.0, 10.0), 5.0, 500f, 0f, 1000f))
        assertNull(TimelineViewport.clipRectOnScreen(clip(0.0, 10.0), 5.0, 500f, Float.NaN, 1000f))
        assertNull(TimelineViewport.clipRectOnScreen(clip(0.0, 10.0), 5.0, 500f, 10f, 0f))
    }

    // ---- auto-scroll (drag near the lane edge) ----

    private fun v(x: Float, zone: Float = 100f, max: Double = 60.0, vp: Float = 1000f) =
        TimelineViewport.autoScrollVelocity(x, vp, zone, max)

    @Test
    fun auto_scroll_is_zero_outside_the_edge_zones() {
        assertEquals(0.0, v(500f), 0.0)
        assertEquals(0.0, v(101f), 0.0)
        assertEquals(0.0, v(899f), 0.0)
    }

    @Test
    fun auto_scroll_is_zero_exactly_at_the_zone_boundary() {
        assertEquals(0.0, v(100f), 1e-9)
        assertEquals(0.0, v(900f), 1e-9)
    }

    @Test
    fun auto_scroll_is_max_at_the_edge_and_beyond() {
        assertEquals(-60.0, v(0f), 1e-9)
        assertEquals(60.0, v(1000f), 1e-9)
        assertEquals(-60.0, v(-40f), 1e-9)
        assertEquals(60.0, v(1100f), 1e-9)
    }

    @Test
    fun auto_scroll_ramps_linearly_with_proximity() {
        assertEquals(-30.0, v(50f), 1e-9)
        assertEquals(30.0, v(950f), 1e-9)
        assertEquals(-15.0, v(75f), 1e-9)
    }

    @Test
    fun auto_scroll_is_symmetric() {
        for (d in listOf(0f, 10f, 40f, 77f, 99f)) {
            assertEquals(-v(d), v(1000f - d), 1e-9)
        }
    }

    @Test
    fun auto_scroll_degenerate_input_is_zero() {
        assertEquals(0.0, v(0f, zone = 0f), 0.0)
        assertEquals(0.0, v(0f, zone = -5f), 0.0)
        assertEquals(0.0, v(0f, vp = 0f), 0.0)
        assertEquals(0.0, v(Float.NaN), 0.0)
        assertEquals(0.0, v(0f, max = 0.0), 0.0)
        assertEquals(0.0, v(0f, max = Double.NaN), 0.0)
    }

    @Test
    fun overlapping_edge_zones_are_capped_at_half_the_viewport() {
        // viewport 100, zone 100 -> effective zone 50; the centre is silent
        assertEquals(0.0, v(50f, zone = 100f, vp = 100f), 1e-9)
        assertEquals(-30.0, v(25f, zone = 100f, vp = 100f), 1e-9)
    }

    // ---- playhead snap ----

    @Test
    fun snap_pulls_to_a_candidate_within_the_threshold() {
        assertEquals(100.0, TimelineViewport.snapPlayhead(101.5, listOf(0.0, 100.0, 300.0), 2.0), 0.0)
    }

    @Test
    fun snap_leaves_a_far_frame_alone_and_ties_go_to_the_earlier_point() {
        assertEquals(150.0, TimelineViewport.snapPlayhead(150.0, listOf(0.0, 100.0, 300.0), 2.0), 0.0)
        assertEquals(98.0, TimelineViewport.snapPlayhead(99.0, listOf(98.0, 100.0), 1.5), 0.0)
        assertEquals(7.0, TimelineViewport.snapPlayhead(7.0, emptyList(), 5.0), 0.0)
    }

    // ---- virtualisation: coarse composed window ----

    @Test
    fun the_bucket_only_changes_in_coarse_steps() {
        val step = 100.0
        assertEquals(0L, TimelineViewport.windowBucket(0.0, step))
        assertEquals(0L, TimelineViewport.windowBucket(49.0, step))
        assertEquals(1L, TimelineViewport.windowBucket(51.0, step))
        assertEquals(-1L, TimelineViewport.windowBucket(-60.0, step))
    }

    @Test
    fun bucket_degenerate_step_is_zero() {
        assertEquals(0L, TimelineViewport.windowBucket(500.0, 0.0))
        assertEquals(0L, TimelineViewport.windowBucket(500.0, Double.NaN))
        assertEquals(0L, TimelineViewport.windowBucket(Double.NaN, 10.0))
    }

    @Test
    fun the_composed_window_always_covers_the_true_visible_range() {
        val viewport = 1000f
        val px = 8f
        val stepFrames = (viewport / 2f / px).toDouble()
        var p = -50.0
        while (p < 5000.0) {
            val bucket = TimelineViewport.windowBucket(p, stepFrames)
            val composed = TimelineViewport.composeWindow(bucket, stepFrames, viewport, px, marginPx = 0f)
            val visible = TimelineViewport.visibleFrameRange(p, viewport, px, 0f)
            assertTrue("p=$p start", composed.start <= visible.start + 1e-9)
            assertTrue("p=$p end", composed.end >= visible.end - 1e-9)
            p += 3.7
        }
    }

    @Test
    fun a_margin_widens_the_composed_window_beyond_the_visible_range() {
        val composed = TimelineViewport.composeWindow(10L, 50.0, 1000f, 10f, marginPx = 200f)
        val visible = TimelineViewport.visibleFrameRange(500.0, 1000f, 10f, 0f)
        assertTrue(composed.start <= visible.start - 20.0)
        assertTrue(composed.end >= visible.end + 20.0)
    }

    @Test
    fun the_composed_window_is_stable_while_the_bucket_is_stable() {
        val a = TimelineViewport.composeWindow(3L, 50.0, 1000f, 10f, 100f)
        val b = TimelineViewport.composeWindow(3L, 50.0, 1000f, 10f, 100f)
        assertEquals(a, b)
        assertNotNull(a)
    }

    @Test
    fun a_bucket_of_hundreds_of_thousands_of_frames_still_covers() {
        val len = 7_200_000.0
        val px = 0.0023f
        val stepFrames = 1000f / 2f / px.toDouble()
        val p = len / 2 + 12_345.6
        val composed = TimelineViewport.composeWindow(
            TimelineViewport.windowBucket(p, stepFrames), stepFrames, 1000f, px, 0f,
        )
        val visible = TimelineViewport.visibleFrameRange(p, 1000f, px, 0f)
        assertTrue(composed.start <= visible.start && composed.end >= visible.end)
    }

    // ---- TL-M4a follow-up F5: the move drag's auto-scroll stops at a fixed bound ----

    @Test
    fun the_auto_scroll_advances_the_playhead_by_velocity_times_dt() {
        assertEquals(
            110.0,
            TimelineViewport.autoScrollPlayhead(100.0, 100.0, 0.1, liveLength = 1000.0, moveLimit = 500.0),
            1e-9,
        )
    }

    @Test
    fun the_auto_scroll_stops_at_the_frozen_move_limit_even_as_the_live_length_grows() {
        // The preview's length keeps growing with the dragged clip (1e6 here),
        // but the bound is the limit frozen at gesture start: no chase.
        val atLimit = TimelineViewport.autoScrollPlayhead(
            499.0, 1000.0, 1.0, liveLength = 1_000_000.0, moveLimit = 500.0,
        )
        assertEquals(500.0, atLimit, 0.0)
        // And it stays there on every further frame.
        assertEquals(
            500.0,
            TimelineViewport.autoScrollPlayhead(500.0, 1000.0, 1.0, 2_000_000.0, 500.0),
            0.0,
        )
    }

    @Test
    fun the_auto_scroll_is_also_bounded_by_the_live_length_and_zero() {
        assertEquals(
            80.0,
            TimelineViewport.autoScrollPlayhead(79.0, 1000.0, 1.0, liveLength = 80.0, moveLimit = 500.0),
            0.0,
        )
        assertEquals(
            0.0,
            TimelineViewport.autoScrollPlayhead(5.0, -1000.0, 1.0, liveLength = 80.0, moveLimit = 500.0),
            0.0,
        )
    }

    @Test
    fun the_auto_scroll_survives_garbage_input() {
        assertEquals(
            100.0,
            TimelineViewport.autoScrollPlayhead(100.0, Double.NaN, 0.1, 1000.0, 500.0),
            0.0,
        )
        assertEquals(
            100.0,
            TimelineViewport.autoScrollPlayhead(100.0, 50.0, Double.NaN, 1000.0, 500.0),
            0.0,
        )
        assertEquals(
            0.0,
            TimelineViewport.autoScrollPlayhead(Double.NaN, 0.0, 0.1, 1000.0, 500.0),
            0.0,
        )
    }

    // ---- TL-M4a follow-up F6: TalkBack scroll ----

    @Test
    fun an_accessibility_scroll_forward_moves_the_playhead_by_the_pixels_over_the_scale() {
        // 200px at 4px/frame = 50 frames forward.
        assertEquals(150.0, TimelineViewport.scrollByPixels(100.0, 200f, 4f, 1000.0)!!, 0.0)
    }

    @Test
    fun an_accessibility_scroll_backward_moves_the_playhead_earlier() {
        assertEquals(50.0, TimelineViewport.scrollByPixels(100.0, -200f, 4f, 1000.0)!!, 0.0)
    }

    @Test
    fun an_accessibility_scroll_lands_on_a_whole_frame() {
        assertEquals(103.0, TimelineViewport.scrollByPixels(100.0, 10f, 4f, 1000.0)!!, 0.0)
    }

    @Test
    fun an_accessibility_scroll_is_held_to_zero_and_the_length() {
        assertEquals(1000.0, TimelineViewport.scrollByPixels(990.0, 4000f, 4f, 1000.0)!!, 0.0)
        assertEquals(0.0, TimelineViewport.scrollByPixels(10.0, -4000f, 4f, 1000.0)!!, 0.0)
    }

    @Test
    fun an_accessibility_scroll_at_a_wall_reports_nothing_moved() {
        assertNull(TimelineViewport.scrollByPixels(1000.0, 400f, 4f, 1000.0))
        assertNull(TimelineViewport.scrollByPixels(0.0, -400f, 4f, 1000.0))
    }

    @Test
    fun an_accessibility_scroll_too_small_to_move_a_frame_reports_nothing_moved() {
        assertNull(TimelineViewport.scrollByPixels(100.0, 1f, 4f, 1000.0))
        assertNull(TimelineViewport.scrollByPixels(100.0, 0f, 4f, 1000.0))
    }

    @Test
    fun an_accessibility_scroll_refuses_garbage() {
        assertNull(TimelineViewport.scrollByPixels(100.0, Float.NaN, 4f, 1000.0))
        assertNull(TimelineViewport.scrollByPixels(100.0, 200f, 0f, 1000.0))
        assertNull(TimelineViewport.scrollByPixels(100.0, 200f, Float.NaN, 1000.0))
        assertNull(TimelineViewport.scrollByPixels(100.0, 200f, 4f, 0.0))
    }

    // ---- TL-M4b: the "+" add button's position ----

    @Test
    fun the_add_button_sits_a_gap_right_of_the_clip_end_when_the_end_is_on_screen() {
        // end frame 120, playhead 100, centre 500, 10px/frame -> end x 700.
        assertEquals(712f, TimelineViewport.addButtonLeft(120.0, 100.0, 500f, 10f, 1000f, 12f)!!, eps)
    }

    @Test
    fun the_add_button_is_hidden_when_the_clip_end_is_off_screen() {
        // end x 1500 > viewport 1000.
        assertNull(TimelineViewport.addButtonLeft(200.0, 100.0, 500f, 10f, 1000f, 12f))
        // end x -100 < 0 (scrolled off the left edge).
        assertNull(TimelineViewport.addButtonLeft(40.0, 100.0, 500f, 10f, 1000f, 12f))
    }

    @Test
    fun the_add_button_shows_when_the_end_is_exactly_at_the_viewport_edges() {
        assertEquals(1012f, TimelineViewport.addButtonLeft(150.0, 100.0, 500f, 10f, 1000f, 12f)!!, eps)
        assertEquals(12f, TimelineViewport.addButtonLeft(50.0, 100.0, 500f, 10f, 1000f, 12f)!!, eps)
    }

    @Test
    fun the_add_button_is_hidden_when_it_would_be_cut_by_the_right_edge() {
        // (audit) end x 960 + gap 12 + a 48px button = 1020 > viewport 1000:
        // a half-cut button is hidden until the end scrolls in (sizePx given).
        assertNull(TimelineViewport.addButtonLeft(146.0, 100.0, 500f, 10f, 1000f, 12f, sizePx = 48f))
        // end x 930 + 12 + 48 = 990 <= 1000: the whole button fits.
        assertEquals(942f, TimelineViewport.addButtonLeft(143.0, 100.0, 500f, 10f, 1000f, 12f, sizePx = 48f)!!, eps)
        // exactly flush at the right edge still shows (<=).
        assertEquals(940f, TimelineViewport.addButtonLeft(142.8, 100.0, 500f, 10f, 1000f, 12f, sizePx = 48f)!!, 0.5f)
    }

    @Test
    fun the_add_button_refuses_garbage() {
        assertNull(TimelineViewport.addButtonLeft(Double.NaN, 100.0, 500f, 10f, 1000f, 12f))
        assertNull(TimelineViewport.addButtonLeft(120.0, Double.NaN, 500f, 10f, 1000f, 12f))
        assertNull(TimelineViewport.addButtonLeft(120.0, 100.0, 500f, 0f, 1000f, 12f))
        assertNull(TimelineViewport.addButtonLeft(120.0, 100.0, 500f, 10f, 0f, 12f))
    }

    // ---- TL-M4a follow-up F8: the total readout yields to the playhead timecode ----

    @Test
    fun the_total_readout_fits_on_a_normal_phone() {
        // viewport 1080, playhead readout half 90, total 160, gutter 16.
        assertTrue(TimelineViewport.totalTimecodeFits(1080f, 90f, 160f, 16f))
    }

    @Test
    fun the_total_readout_is_hidden_when_a_big_font_makes_it_collide() {
        // fontScale 2.0: readouts twice as wide; centre 540 + 220 + 16 > 1080 - 340.
        assertFalse(TimelineViewport.totalTimecodeFits(1080f, 220f, 340f, 16f))
    }

    @Test
    fun the_total_readout_needs_the_gutter_of_air_exactly() {
        // playhead right edge = 500 + 100 = 600; total left = 1000 - 385 = 615: 15px of air < 16 -> collide.
        assertFalse(TimelineViewport.totalTimecodeFits(1000f, 100f, 385f, 16f))
        // exactly the gutter (16px) of air -> fits.
        assertTrue(TimelineViewport.totalTimecodeFits(1000f, 100f, 384f, 16f))
    }

    @Test
    fun the_total_readout_rule_tolerates_garbage_by_showing_nothing_extra() {
        // A not-yet-measured viewport (0) cannot be judged: stay visible.
        assertTrue(TimelineViewport.totalTimecodeFits(0f, 90f, 160f, 16f))
        assertTrue(TimelineViewport.totalTimecodeFits(Float.NaN, 90f, 160f, 16f))
    }

    // ---- TL-S1: the ruler labels fade out smoothly near a readout band ----

    @Test
    fun label_fade_is_zero_inside_the_band_and_one_beyond_the_fade() {
        assertEquals(0f, TimelineViewport.labelFade(0f, 100f, 40f), 0f)
        assertEquals(0f, TimelineViewport.labelFade(100f, 100f, 40f), 0f)
        assertEquals(1f, TimelineViewport.labelFade(140f, 100f, 40f), 0f)
        assertEquals(1f, TimelineViewport.labelFade(900f, 100f, 40f), 0f)
    }

    @Test
    fun label_fade_is_half_at_the_middle_of_the_fade_zone() {
        assertEquals(0.5f, TimelineViewport.labelFade(120f, 100f, 40f), eps)
    }

    @Test
    fun label_fade_is_a_smoothstep_not_linear() {
        // smoothstep(0.25) = 0.15625, smoothstep(0.75) = 0.84375
        assertEquals(0.15625f, TimelineViewport.labelFade(110f, 100f, 40f), eps)
        assertEquals(0.84375f, TimelineViewport.labelFade(130f, 100f, 40f), eps)
    }

    @Test
    fun label_fade_is_symmetric_around_the_middle() {
        for (d in 100..140 step 5) {
            val a = TimelineViewport.labelFade(d.toFloat(), 100f, 40f)
            val b = TimelineViewport.labelFade((240 - d).toFloat(), 100f, 40f)
            assertEquals(1f, a + b, eps)
        }
    }

    @Test
    fun label_fade_never_decreases_as_the_label_moves_away() {
        var prev = -1f
        for (d in 0..300) {
            val f = TimelineViewport.labelFade(d.toFloat(), 100f, 40f)
            assertTrue("fade dipped at distance $d", f >= prev)
            assertTrue(f in 0f..1f)
            prev = f
        }
    }

    @Test
    fun label_fade_with_no_fade_width_is_a_hard_step() {
        assertEquals(0f, TimelineViewport.labelFade(100f, 100f, 0f), 0f)
        assertEquals(1f, TimelineViewport.labelFade(100.5f, 100f, 0f), 0f)
        assertEquals(1f, TimelineViewport.labelFade(100.5f, 100f, -5f), 0f)
    }

    @Test
    fun label_fade_survives_garbage() {
        // Unjudgeable input draws normally (the overlapsBand garbage rule).
        assertEquals(1f, TimelineViewport.labelFade(Float.NaN, 100f, 40f), 0f)
        assertEquals(1f, TimelineViewport.labelFade(50f, Float.NaN, 40f), 0f)
        assertEquals(1f, TimelineViewport.labelFade(50f, 100f, Float.NaN), 0f)
        assertEquals(1f, TimelineViewport.labelFade(Float.POSITIVE_INFINITY, 100f, 40f), 0f)
        // A negative distance is a distance (the label left of the band centre).
        assertEquals(0.5f, TimelineViewport.labelFade(-120f, 100f, 40f), eps)
        // A negative band half acts as an empty band.
        assertEquals(0.5f, TimelineViewport.labelFade(20f, -10f, 40f), eps)
    }

    @Test
    fun band_fade_agrees_with_the_overlap_rule_at_the_edges() {
        // playhead band 400..600, label half 20, gutter 16: overlaps while centre in (364, 636) exclusive.
        assertTrue(TimelineViewport.overlapsBand(365f, 20f, 400f, 600f, 16f))
        assertEquals(0f, TimelineViewport.bandFade(365f, 20f, 400f, 600f, 16f, 40f), 0f)
        assertEquals(0f, TimelineViewport.bandFade(364f, 20f, 400f, 600f, 16f, 40f), 0f)
        assertEquals(1f, TimelineViewport.bandFade(324f, 20f, 400f, 600f, 16f, 40f), 0f)
        assertEquals(0.5f, TimelineViewport.bandFade(344f, 20f, 400f, 600f, 16f, 40f), eps)
        // Symmetric on the right side of the band.
        assertEquals(0.5f, TimelineViewport.bandFade(656f, 20f, 400f, 600f, 16f, 40f), eps)
        assertEquals(1f, TimelineViewport.bandFade(676f, 20f, 400f, 600f, 16f, 40f), 0f)
    }

    @Test
    fun band_fade_of_an_empty_or_garbage_band_is_one() {
        assertEquals(1f, TimelineViewport.bandFade(500f, 20f, 600f, 400f, 16f, 40f), 0f)
        assertEquals(1f, TimelineViewport.bandFade(500f, 20f, Float.NaN, 400f, 16f, 40f), 0f)
        assertEquals(1f, TimelineViewport.bandFade(Float.NaN, 20f, 400f, 600f, 16f, 40f), 0f)
    }
}
