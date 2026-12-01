package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineOps.TrimEdge
import com.ritim.ritimcraw.ui.timeline.TimelineGestures.Action
import com.ritim.ritimcraw.ui.timeline.TimelineGestures.Hit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * TL-M4a: the timeline's ONE touch decision table (pure JVM). A single
 * hit test + a single gesture detector replace the old nested
 * pointerInputs (a body drag, two trim drags, a ruler scrub and a pinch
 * racing each other in one lane): this table says what each pointer
 * stream MEANS; the detector in TimelineScreen only feeds it facts.
 */
class TimelineGesturesTest {

    private fun classify(
        hit: Hit,
        selected: Boolean = false,
        longPressed: Boolean = false,
        pointerCount: Int = 1,
        moved: Boolean = false,
    ) = TimelineGestures.classify(hit, selected, longPressed, pointerCount, moved)

    private val allHits = Hit.values().toList()

    // ---- pinch beats everything ----

    @Test
    fun two_or_more_fingers_are_a_pinch_for_every_hit_and_state() {
        for (hit in allHits) for (sel in listOf(false, true)) for (lp in listOf(false, true)) {
            for (moved in listOf(false, true)) for (n in listOf(2, 3, 5)) {
                assertEquals(
                    "hit=$hit sel=$sel lp=$lp moved=$moved n=$n",
                    Action.Pinch,
                    classify(hit, sel, lp, n, moved),
                )
            }
        }
    }

    // ---- ruler: tap seeks, drag scrubs ----

    @Test
    fun a_ruler_tap_seeks_and_a_ruler_drag_scrubs() {
        for (sel in listOf(false, true)) for (lp in listOf(false, true)) {
            assertEquals(Action.Seek, classify(Hit.RULER, sel, lp, moved = false))
            assertEquals(Action.Scrub, classify(Hit.RULER, sel, lp, moved = true))
        }
    }

    // ---- empty lane: drag scrubs, tap does nothing ----

    @Test
    fun an_empty_lane_drag_scrubs_and_a_tap_is_ignored() {
        for (sel in listOf(false, true)) for (lp in listOf(false, true)) {
            assertEquals(Action.Scrub, classify(Hit.EMPTY, sel, lp, moved = true))
            assertEquals(Action.None, classify(Hit.EMPTY, sel, lp, moved = false))
        }
    }

    // ---- clip body ----

    @Test
    fun a_body_tap_selects_whether_or_not_it_is_already_selected() {
        assertEquals(Action.SelectTap, classify(Hit.BODY, selected = false))
        assertEquals(Action.SelectTap, classify(Hit.BODY, selected = true))
    }

    @Test
    fun a_body_drag_without_a_long_press_scrubs_selected_or_not() {
        assertEquals(Action.Scrub, classify(Hit.BODY, selected = false, moved = true))
        assertEquals(Action.Scrub, classify(Hit.BODY, selected = true, moved = true))
    }

    @Test
    fun a_long_pressed_body_moves_the_clip_selected_or_not() {
        for (sel in listOf(false, true)) for (moved in listOf(false, true)) {
            assertEquals(
                "sel=$sel moved=$moved",
                Action.MoveClip,
                classify(Hit.BODY, sel, longPressed = true, moved = moved),
            )
        }
    }

    // ---- trim handles: only the SELECTED clip's edges trim ----

    @Test
    fun a_selected_clips_edge_drag_trims_that_edge() {
        assertEquals(Action.Trim(TrimEdge.START), classify(Hit.TRIM_START, selected = true, moved = true))
        assertEquals(Action.Trim(TrimEdge.END), classify(Hit.TRIM_END, selected = true, moved = true))
    }

    @Test
    fun a_trim_zone_tap_without_movement_does_nothing() {
        for (lp in listOf(false, true)) {
            assertEquals(Action.None, classify(Hit.TRIM_START, selected = true, longPressed = lp, moved = false))
            assertEquals(Action.None, classify(Hit.TRIM_END, selected = true, longPressed = lp, moved = false))
        }
    }

    @Test
    fun a_long_press_on_a_trim_zone_never_moves_the_clip() {
        assertEquals(
            Action.Trim(TrimEdge.START),
            classify(Hit.TRIM_START, selected = true, longPressed = true, moved = true),
        )
    }

    @Test
    fun a_trim_zone_of_an_unselected_clip_behaves_like_the_body() {
        for (hit in listOf(Hit.TRIM_START, Hit.TRIM_END)) {
            assertEquals(Action.SelectTap, classify(hit, selected = false, moved = false))
            assertEquals(Action.Scrub, classify(hit, selected = false, moved = true))
            assertEquals(Action.MoveClip, classify(hit, selected = false, longPressed = true, moved = true))
        }
    }

    // ---- hit test: edgeHit ----

    private val zone = 48f // px

    @Test
    fun edge_hit_finds_the_start_and_end_zones_of_a_wide_clip() {
        // clip occupies x 1000..2000
        assertEquals(Hit.TRIM_START, TimelineGestures.edgeHit(1010.0, 1000.0, 2000.0, zone))
        assertEquals(Hit.TRIM_START, TimelineGestures.edgeHit(1000.0 - 20.0, 1000.0, 2000.0, zone))
        assertEquals(Hit.TRIM_START, TimelineGestures.edgeHit(1000.0 + 23.0, 1000.0, 2000.0, zone))
        assertEquals(Hit.TRIM_END, TimelineGestures.edgeHit(1990.0, 1000.0, 2000.0, zone))
        assertEquals(Hit.TRIM_END, TimelineGestures.edgeHit(2000.0 + 20.0, 1000.0, 2000.0, zone))
    }

    @Test
    fun edge_hit_is_null_in_the_middle_of_the_clip_and_far_outside() {
        assertNull(TimelineGestures.edgeHit(1500.0, 1000.0, 2000.0, zone))
        assertNull(TimelineGestures.edgeHit(1000.0 - 30.0, 1000.0, 2000.0, zone))
        assertNull(TimelineGestures.edgeHit(2000.0 + 30.0, 1000.0, 2000.0, zone))
        assertNull(TimelineGestures.edgeHit(1000.0 + 25.0, 1000.0, 2000.0, zone))
    }

    @Test
    fun a_narrow_clip_keeps_a_body_in_the_middle() {
        // 40px wide clip: inward reach is capped at 40% of the width (16px)
        assertEquals(Hit.TRIM_START, TimelineGestures.edgeHit(1010.0, 1000.0, 1040.0, zone))
        assertNull(TimelineGestures.edgeHit(1020.0, 1000.0, 1040.0, zone))
        assertEquals(Hit.TRIM_END, TimelineGestures.edgeHit(1030.0, 1000.0, 1040.0, zone))
    }

    @Test
    fun an_offscreen_edge_cannot_be_hit_from_the_visible_part_of_a_huge_clip() {
        // a clip whose true start is 5e8px to the left: a finger at x=10
        // is nowhere near either edge
        assertNull(TimelineGestures.edgeHit(10.0, -5.0e8, 5.0e8, zone))
    }

    @Test
    fun edge_hit_degenerate_zone_is_null() {
        assertNull(TimelineGestures.edgeHit(1000.0, 1000.0, 2000.0, 0f))
        assertNull(TimelineGestures.edgeHit(1000.0, 1000.0, 2000.0, Float.NaN))
    }

    // ---- hit test: targetAt (one lane) ----

    private fun clip(id: String, start: Double, end: Double) = TimelineClip(
        id = id,
        trackId = "v",
        sourceId = "s",
        sourceRange = FrameRange(0.0, end - start),
        timelineRange = FrameRange(start, end),
    )

    // playhead 100 at centre x=500, 10px/frame => frame f sits at 500+(f-100)*10
    private val a = clip("a", 0.0, 100.0) // x -500..500
    private val b = clip("b", 100.0, 150.0) // x 500..1000

    private fun target(x: Float, selected: String? = null) =
        TimelineGestures.targetAt(listOf(a, b), selected, x, 100.0, 500f, 10f, zone)

    @Test
    fun a_point_on_an_unselected_clip_is_its_body() {
        assertEquals(TimelineGestures.Target(Hit.BODY, "a"), target(100f))
        assertEquals(TimelineGestures.Target(Hit.BODY, "b"), target(700f))
    }

    @Test
    fun the_edge_of_an_unselected_clip_is_still_just_its_body() {
        assertEquals(TimelineGestures.Target(Hit.BODY, "b"), target(505f))
    }

    @Test
    fun a_point_over_no_clip_is_the_empty_lane() {
        assertEquals(TimelineGestures.Target(Hit.EMPTY, null), target(1200f))
    }

    @Test
    fun the_selected_clips_edge_zones_win_over_its_neighbour() {
        // a|b share x=500; with b selected its start zone claims x 476..~520
        assertEquals(TimelineGestures.Target(Hit.TRIM_START, "b"), target(490f, selected = "b"))
        assertEquals(TimelineGestures.Target(Hit.TRIM_START, "b"), target(510f, selected = "b"))
        // with a selected, its END zone claims the same seam from the left
        assertEquals(TimelineGestures.Target(Hit.TRIM_END, "a"), target(490f, selected = "a"))
    }

    @Test
    fun the_selected_clips_end_zone_extends_over_empty_space() {
        assertEquals(TimelineGestures.Target(Hit.TRIM_END, "b"), target(1010f, selected = "b"))
        assertEquals(TimelineGestures.Target(Hit.EMPTY, null), target(1100f, selected = "b"))
    }

    @Test
    fun the_selected_clips_body_is_a_body_hit_away_from_its_edges() {
        assertEquals(TimelineGestures.Target(Hit.BODY, "b"), target(750f, selected = "b"))
    }

    @Test
    fun a_selection_on_another_lane_changes_nothing_here() {
        assertEquals(TimelineGestures.Target(Hit.BODY, "a"), target(100f, selected = "zzz"))
    }

    @Test
    fun the_last_clip_wins_where_clips_overlap() {
        val under = clip("under", 100.0, 200.0)
        val over = clip("over", 120.0, 180.0)
        val t = TimelineGestures.targetAt(listOf(under, over), null, 800f, 100.0, 500f, 10f, zone)
        assertEquals("over", t.clipId)
    }

    @Test
    fun target_at_survives_a_huge_playhead() {
        val c = clip("c", 60_000_000.0, 60_000_100.0)
        val t = TimelineGestures.targetAt(listOf(c), null, 600f, 60_000_050.0, 500f, 10f, zone)
        assertEquals(TimelineGestures.Target(Hit.BODY, "c"), t)
    }

    // ---- TL-S2: minimum touch width (hit-test only) ----

    // 10px/frame, playhead 100 at x=500: frame f sits at 500+(f-100)*10.
    private val minW = 32f

    private fun narrowTarget(
        clips: List<TimelineClip>,
        x: Float,
        selected: String? = null,
        min: Float = minW,
        ppf: Float = 10f,
        zonePx: Float = zone,
    ) = TimelineGestures.targetAt(clips, selected, x, 100.0, 500f, ppf, zonePx, min)

    @Test
    fun min_width_zero_keeps_the_old_behaviour() {
        val tiny = clip("t", 100.0, 100.5) // 5px wide at x 500..505
        assertEquals(Hit.EMPTY, narrowTarget(listOf(tiny), 495f, min = 0f).hit)
        assertEquals(Hit.EMPTY, narrowTarget(listOf(tiny), 495f, min = Float.NaN).hit)
        assertEquals(Hit.EMPTY, narrowTarget(listOf(tiny), 495f, min = -4f).hit)
    }

    @Test
    fun a_lone_five_px_clip_widens_to_the_min_width_around_its_centre() {
        val tiny = clip("t", 100.0, 100.5) // 500..505, centre 502.5 -> 486.5..518.5
        assertEquals(TimelineGestures.Target(Hit.BODY, "t"), narrowTarget(listOf(tiny), 502.5f))
        assertEquals(TimelineGestures.Target(Hit.BODY, "t"), narrowTarget(listOf(tiny), 490f))
        assertEquals(TimelineGestures.Target(Hit.BODY, "t"), narrowTarget(listOf(tiny), 516f))
        assertEquals(Hit.EMPTY, narrowTarget(listOf(tiny), 480f).hit)
        assertEquals(Hit.EMPTY, narrowTarget(listOf(tiny), 520f).hit)
    }

    @Test
    fun a_wide_enough_clip_is_not_widened() {
        val wide = clip("w", 100.0, 110.0) // 100px
        assertEquals(Hit.EMPTY, narrowTarget(listOf(wide), 495f).hit)
        assertEquals(Hit.BODY, narrowTarget(listOf(wide), 505f).hit)
        assertEquals(Hit.EMPTY, narrowTarget(listOf(wide), 605f).hit)
    }

    @Test
    fun a_zero_length_clip_still_gets_a_touch_target() {
        val point = clip("p", 100.0, 100.0)
        assertEquals(TimelineGestures.Target(Hit.BODY, "p"), narrowTarget(listOf(point), 500f))
        assertEquals(TimelineGestures.Target(Hit.BODY, "p"), narrowTarget(listOf(point), 510f))
    }

    @Test
    fun the_gap_between_two_narrow_clips_goes_to_the_nearer_centre() {
        // a: 500..505 (centre 502.5), b: frame 105..105.5 -> 550..555 (centre 552.5)
        val a1 = clip("a1", 100.0, 100.5)
        val b1 = clip("b1", 105.0, 105.5)
        // widened: a1 486.5..518.5, b1 536.5..568.5 -> they do not meet; each in its own reach
        assertEquals("a1", narrowTarget(listOf(a1, b1), 515f).clipId)
        assertEquals("b1", narrowTarget(listOf(a1, b1), 540f).clipId)
        assertEquals(Hit.EMPTY, narrowTarget(listOf(a1, b1), 527f).hit)
    }

    @Test
    fun overlapping_widenings_in_one_gap_go_to_the_nearer_centre() {
        // centres 502.5 and 522.5 (20px apart): widened a1 486.5..518.5, b1 506.5..538.5
        val a1 = clip("a1", 100.0, 100.5)
        val b1 = clip("b1", 102.0, 102.5)
        assertEquals("a1", narrowTarget(listOf(a1, b1), 508f).clipId)
        assertEquals("b1", narrowTarget(listOf(a1, b1), 516f).clipId)
        // exactly midway (512.5): the left clip wins, whatever the list order
        assertEquals("a1", narrowTarget(listOf(a1, b1), 512.5f).clipId)
        assertEquals("a1", narrowTarget(listOf(b1, a1), 512.5f).clipId)
    }

    @Test
    fun a_neighbours_real_span_is_never_claimed_by_a_widening() {
        val narrow = clip("n", 100.0, 100.5) // 500..505, widened to 486.5..518.5
        val big = clip("big", 100.5, 110.0) // 505..600 real
        assertEquals("big", narrowTarget(listOf(narrow, big), 510f).clipId)
        assertEquals("big", narrowTarget(listOf(big, narrow), 510f).clipId)
        // and the narrow clip still owns the free left side of its widened span
        assertEquals("n", narrowTarget(listOf(narrow, big), 490f).clipId)
    }

    @Test
    fun touching_narrow_clips_keep_their_real_spans_and_widening_adds_nothing() {
        // three 0.5-frame clips back to back: 500..505, 505..510, 510..515 (no free pixels)
        val c1 = clip("c1", 100.0, 100.5)
        val c2 = clip("c2", 100.5, 101.0)
        val c3 = clip("c3", 101.0, 101.5)
        val all = listOf(c1, c2, c3)
        assertEquals("c1", narrowTarget(all, 503f).clipId)
        assertEquals("c2", narrowTarget(all, 507f).clipId)
        assertEquals("c3", narrowTarget(all, 512f).clipId)
    }

    @Test
    fun a_widening_does_not_leap_over_a_thin_neighbour_into_the_space_behind_it() {
        // narrow 500..505 (widened to 518.5) and a thin neighbour 505..515 right next to it
        // (itself widened 494..526): x=517 is behind the neighbour, so it is the neighbour's.
        val narrow = clip("n", 100.0, 100.5)
        val thin = clip("thin", 100.5, 101.5)
        assertEquals("thin", narrowTarget(listOf(narrow, thin), 517f).clipId)
        assertEquals("thin", narrowTarget(listOf(thin, narrow), 517f).clipId)
        // the narrow clip keeps its free left side
        assertEquals("n", narrowTarget(listOf(narrow, thin), 490f).clipId)
    }

    @Test
    fun a_selected_narrow_clips_trim_zones_follow_the_widened_edges() {
        val tiny = clip("t", 100.0, 100.5) // widened 486.5..518.5 (32px)
        // inward reach = min(24, 32*0.4=12.8): start zone 462.5..499.3, end zone 505.7..542.5
        assertEquals(Hit.TRIM_START, narrowTarget(listOf(tiny), 470f, selected = "t").hit)
        assertEquals(Hit.TRIM_START, narrowTarget(listOf(tiny), 498f, selected = "t").hit)
        assertEquals(Hit.TRIM_END, narrowTarget(listOf(tiny), 507f, selected = "t").hit)
        assertEquals(Hit.TRIM_END, narrowTarget(listOf(tiny), 540f, selected = "t").hit)
        // a body keeps the middle sliver around the true centre
        assertEquals(TimelineGestures.Target(Hit.BODY, "t"), narrowTarget(listOf(tiny), 502.5f, selected = "t"))
    }

    @Test
    fun a_selected_wide_clips_trim_zones_are_unchanged_by_min_width() {
        val wide = clip("w", 100.0, 110.0) // 500..600
        for (x in listOf(480f, 500f, 510f, 590f, 600f, 620f, 550f, 700f)) {
            assertEquals(
                "x=$x",
                narrowTarget(listOf(wide), x, selected = "w", min = 0f),
                narrowTarget(listOf(wide), x, selected = "w"),
            )
        }
    }

    @Test
    fun a_narrow_clip_at_the_viewport_edge_reaches_onto_the_screen() {
        // frames 50..50.2 sit at x 0..2 (centre 1): widened -15..17
        val edge = clip("e", 50.0, 50.2)
        assertEquals("e", narrowTarget(listOf(edge), 10f).clipId)
        assertEquals("e", narrowTarget(listOf(edge), 0f).clipId)
        assertEquals(Hit.EMPTY, narrowTarget(listOf(edge), 40f).hit)
        // frames 49..49.2 sit at x -10..-8 (centre -9, OFF screen): widened -25..7 still reaches x=0
        val off = clip("o", 49.0, 49.2)
        assertEquals("o", narrowTarget(listOf(off), 0f).clipId)
        assertEquals(Hit.EMPTY, narrowTarget(listOf(off), 20f).hit)
    }

    @Test
    fun a_clip_far_offscreen_is_not_reachable_even_when_widened() {
        val far = clip("f", 1_000_000.0, 1_000_000.2)
        assertEquals(Hit.EMPTY, narrowTarget(listOf(far), 500f).hit)
        assertEquals(Hit.EMPTY, narrowTarget(listOf(far), 0f).hit)
    }

    @Test
    fun non_finite_input_never_widens_into_a_phantom_hit() {
        val tiny = clip("t", 100.0, 100.5)
        // an invalid scale collapses every clip onto the centre: still nothing to hit
        assertEquals(Hit.EMPTY, narrowTarget(listOf(tiny), 495f, ppf = Float.NaN).hit)
        assertEquals(Hit.EMPTY, narrowTarget(listOf(tiny), 495f, ppf = 0f).hit)
        assertEquals(Hit.EMPTY, narrowTarget(emptyList(), 495f).hit)
        assertEquals(Hit.EMPTY, narrowTarget(listOf(tiny), Float.NaN).hit)
        assertEquals(Hit.EMPTY, narrowTarget(listOf(tiny), 495f, min = Float.POSITIVE_INFINITY).hit)
    }
}
