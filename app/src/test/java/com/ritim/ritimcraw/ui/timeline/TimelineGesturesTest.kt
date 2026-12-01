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
}
