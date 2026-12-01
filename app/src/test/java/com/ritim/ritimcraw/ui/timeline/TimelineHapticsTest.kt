package com.ritim.ritimcraw.ui.timeline

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TL-M2 haptic TRIGGER rules (pure JVM tests — the haptic calls themselves
 * are owner device tests, this codebase's split: the RULE is tested, the
 * wiring is device-verified). Two triggers, both Klipp's concepts ported
 * onto Ritimcraw's own gesture layer:
 *
 *  - SNAP TICK: while a move/trim drag runs, the moment the clip's snapped
 *    position CHANGES to a non-null snap point. [shouldTick] decides from
 *    the previous and new snap point (Klipp's `lastSnap != point && point
 *    != null` rule): null→null no, null→point yes, point→other point yes
 *    (the clip jumped to a different magnet), point→same point no (the
 *    drag moves WITHIN the snapped zone — no re-tick), point→null no
 *    (leaving a snap zone is not a landing).
 *
 *  - RULER SCRUB EDGE TICK: while scrubbing, the playhead crossing a clip
 *    edge. [crossedEdge] decides from the previous frame, the new frame,
 *    and the edge list (Klipp's `it > lo && it <= hi` rule, which works in
 *    BOTH directions because lo/hi are min/max): an edge exactly AT the
 *    previous frame is excluded (it was announced when it was LANDED ON),
 *    an edge exactly AT the new frame is included (the crossing completes
 *    on arrival), and many edges inside one big jump still tick exactly
 *    once (one tick per crossing event, not per edge).
 */
class TimelineHapticsTest {

    // ---- snap tick (drag) ----

    @Test
    fun snap_null_to_null_does_not_tick() {
        assertFalse(TimelineHaptics.shouldTick(previousSnap = null, newSnap = null))
    }

    @Test
    fun snap_null_to_a_point_ticks() {
        // The first landing: the clip enters a snap zone.
        assertTrue(TimelineHaptics.shouldTick(previousSnap = null, newSnap = 12.0))
    }

    @Test
    fun snap_point_to_a_different_point_ticks() {
        // The clip jumps to another magnet (a drag across the boundary).
        assertTrue(TimelineHaptics.shouldTick(previousSnap = 12.0, newSnap = 90.0))
    }

    @Test
    fun snap_point_to_the_same_point_does_not_tick() {
        // The drag keeps the clip inside the same snap zone: the snap
        // value does not change, so the finger should feel nothing new.
        assertFalse(TimelineHaptics.shouldTick(previousSnap = 12.0, newSnap = 12.0))
    }

    @Test
    fun snap_point_to_null_does_not_tick() {
        // Leaving a snap zone: a release, not a landing — no tick.
        assertFalse(TimelineHaptics.shouldTick(previousSnap = 12.0, newSnap = null))
    }

    // ---- ruler scrub edge tick ----

    @Test
    fun scrub_forward_across_an_edge_ticks() {
        // Playhead moves 5 -> 15, an edge at 10 is between: tick.
        assertTrue(TimelineHaptics.crossedEdge(from = 5.0, to = 15.0, edges = listOf(10.0)))
    }

    @Test
    fun scrub_backward_across_an_edge_ticks() {
        // Playhead moves 15 -> 5 (min/max make the rule direction-free):
        // the same edge at 10 is crossed — tick.
        assertTrue(TimelineHaptics.crossedEdge(from = 15.0, to = 5.0, edges = listOf(10.0)))
    }

    @Test
    fun scrub_edge_exactly_at_the_previous_frame_does_not_tick() {
        // Klipp's `> lo` rule: an edge AT the previous position was
        // already ticked when it was landed ON — crossing OFF it now is
        // not a new event.
        assertFalse(TimelineHaptics.crossedEdge(from = 10.0, to = 15.0, edges = listOf(10.0)))
    }

    @Test
    fun scrub_edge_exactly_at_the_new_frame_ticks() {
        // Klipp's `<= hi` rule: arriving exactly ON the edge completes
        // the crossing — tick on arrival.
        assertTrue(TimelineHaptics.crossedEdge(from = 5.0, to = 10.0, edges = listOf(10.0)))
    }

    @Test
    fun scrub_many_edges_in_one_jump_ticks_once_per_check() {
        // One jump over three edges (5 -> 50, edges 10/20/30): the
        // function is a boolean — one event, one tick, not three.
        assertTrue(
            TimelineHaptics.crossedEdge(from = 5.0, to = 50.0, edges = listOf(10.0, 20.0, 30.0)),
        )
    }

    @Test
    fun scrub_no_edges_in_the_interval_does_not_tick() {
        assertFalse(TimelineHaptics.crossedEdge(from = 5.0, to = 15.0, edges = listOf(20.0)))
    }

    @Test
    fun scrub_empty_edge_list_does_not_tick() {
        assertFalse(TimelineHaptics.crossedEdge(from = 5.0, to = 15.0, edges = emptyList()))
    }

    // ---- TL-M3: zoom limit tick ----

    @Test
    fun limit_tick_fires_on_entering_a_limit() {
        assertTrue(TimelineHaptics.shouldLimitTick(TimelineZoom.Limit.NONE, TimelineZoom.Limit.MAX))
        assertTrue(TimelineHaptics.shouldLimitTick(TimelineZoom.Limit.NONE, TimelineZoom.Limit.MIN))
    }

    @Test
    fun limit_tick_does_not_spam_while_staying_at_the_limit() {
        assertFalse(TimelineHaptics.shouldLimitTick(TimelineZoom.Limit.MAX, TimelineZoom.Limit.MAX))
        assertFalse(TimelineHaptics.shouldLimitTick(TimelineZoom.Limit.MIN, TimelineZoom.Limit.MIN))
    }

    @Test
    fun limit_tick_is_silent_when_leaving_or_free() {
        assertFalse(TimelineHaptics.shouldLimitTick(TimelineZoom.Limit.MAX, TimelineZoom.Limit.NONE))
        assertFalse(TimelineHaptics.shouldLimitTick(TimelineZoom.Limit.NONE, TimelineZoom.Limit.NONE))
    }

    @Test
    fun limit_tick_fires_again_after_leaving_and_re_entering() {
        // MAX -> NONE -> MAX: the second entry ticks.
        assertTrue(TimelineHaptics.shouldLimitTick(TimelineZoom.Limit.NONE, TimelineZoom.Limit.MAX))
    }

    @Test
    fun limit_tick_fires_when_jumping_straight_between_limits() {
        assertTrue(TimelineHaptics.shouldLimitTick(TimelineZoom.Limit.MIN, TimelineZoom.Limit.MAX))
    }
}
