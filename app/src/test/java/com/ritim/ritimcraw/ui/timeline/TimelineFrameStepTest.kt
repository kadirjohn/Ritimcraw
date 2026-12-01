package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.ui.timeline.TimelineFrameStep.Direction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TL-M4b: the transport's one-frame step + press-and-hold repeat rules (pure
 * JVM — the pointer wiring is device-verified, the RULES are tested here).
 *
 *  - [TimelineFrameStep.next]: exactly +-1 WHOLE frame, held to 0..length (the
 *    ends do not move), a fractional playhead sits on the nearest whole frame
 *    FIRST and then steps (the rest position is always whole).
 *  - [TimelineFrameStep.repeatIntervalMs]: how long to wait before the next
 *    repeat step while the button stays down: the initial 400ms hold, then
 *    ~10 steps/s, then ~20 steps/s once held 1.5 s.
 *  - [TimelineFrameStep.atBoundary] + [TimelineHaptics.shouldBoundaryTick]:
 *    ONE tick on reaching an end, never one per repeat step.
 */
class TimelineFrameStepTest {

    // ---- next ----

    @Test
    fun forward_steps_exactly_one_frame() {
        assertEquals(11.0, TimelineFrameStep.next(10.0, Direction.FORWARD, 100.0), 0.0)
    }

    @Test
    fun back_steps_exactly_one_frame() {
        assertEquals(9.0, TimelineFrameStep.next(10.0, Direction.BACK, 100.0), 0.0)
    }

    @Test
    fun back_at_zero_does_not_move() {
        assertEquals(0.0, TimelineFrameStep.next(0.0, Direction.BACK, 100.0), 0.0)
    }

    @Test
    fun forward_at_the_length_does_not_move() {
        assertEquals(100.0, TimelineFrameStep.next(100.0, Direction.FORWARD, 100.0), 0.0)
    }

    @Test
    fun forward_one_before_the_end_lands_on_the_end() {
        assertEquals(100.0, TimelineFrameStep.next(99.0, Direction.FORWARD, 100.0), 0.0)
    }

    @Test
    fun a_fractional_playhead_sits_on_the_nearest_whole_frame_then_steps() {
        // 5.4 -> 5 -> forward 6 / back 4.
        assertEquals(6.0, TimelineFrameStep.next(5.4, Direction.FORWARD, 100.0), 0.0)
        assertEquals(4.0, TimelineFrameStep.next(5.4, Direction.BACK, 100.0), 0.0)
        // 5.6 -> 6 -> forward 7 / back 5.
        assertEquals(7.0, TimelineFrameStep.next(5.6, Direction.FORWARD, 100.0), 0.0)
        assertEquals(5.0, TimelineFrameStep.next(5.6, Direction.BACK, 100.0), 0.0)
    }

    @Test
    fun a_fractional_playhead_just_below_the_end_cannot_pass_it() {
        // 99.7 -> 100 -> forward is already at the end.
        assertEquals(100.0, TimelineFrameStep.next(99.7, Direction.FORWARD, 100.0), 0.0)
    }

    @Test
    fun a_fractional_playhead_just_above_zero_back_stays_at_zero() {
        assertEquals(0.0, TimelineFrameStep.next(0.3, Direction.BACK, 100.0), 0.0)
    }

    @Test
    fun a_playhead_past_the_length_is_pulled_back_in() {
        assertEquals(100.0, TimelineFrameStep.next(250.0, Direction.FORWARD, 100.0), 0.0)
        assertEquals(99.0, TimelineFrameStep.next(250.0, Direction.BACK, 100.0), 0.0)
    }

    @Test
    fun a_negative_playhead_is_pulled_back_in() {
        assertEquals(1.0, TimelineFrameStep.next(-5.0, Direction.FORWARD, 100.0), 0.0)
        assertEquals(0.0, TimelineFrameStep.next(-5.0, Direction.BACK, 100.0), 0.0)
    }

    @Test
    fun a_nan_playhead_reads_as_zero() {
        assertEquals(1.0, TimelineFrameStep.next(Double.NaN, Direction.FORWARD, 100.0), 0.0)
        assertEquals(0.0, TimelineFrameStep.next(Double.NaN, Direction.BACK, 100.0), 0.0)
    }

    @Test
    fun an_empty_or_nan_length_never_moves_off_zero() {
        assertEquals(0.0, TimelineFrameStep.next(0.0, Direction.FORWARD, 0.0), 0.0)
        assertEquals(0.0, TimelineFrameStep.next(3.0, Direction.FORWARD, Double.NaN), 0.0)
        assertEquals(0.0, TimelineFrameStep.next(3.0, Direction.BACK, -10.0), 0.0)
        assertEquals(0.0, TimelineFrameStep.next(3.0, Direction.FORWARD, Double.POSITIVE_INFINITY), 0.0)
    }

    @Test
    fun a_fractional_length_ends_on_its_last_whole_frame() {
        // The rest position is always whole: 100.5 holds at 100, never 100.5.
        assertEquals(100.0, TimelineFrameStep.next(99.0, Direction.FORWARD, 100.5), 0.0)
        assertEquals(100.0, TimelineFrameStep.next(100.0, Direction.FORWARD, 100.5), 0.0)
    }

    @Test
    fun a_single_frame_timeline_steps_between_its_two_ends() {
        assertEquals(1.0, TimelineFrameStep.next(0.0, Direction.FORWARD, 1.0), 0.0)
        assertEquals(0.0, TimelineFrameStep.next(1.0, Direction.BACK, 1.0), 0.0)
    }

    // ---- boundary ----

    @Test
    fun at_boundary_is_true_only_at_the_end_the_direction_walks_into() {
        assertTrue(TimelineFrameStep.atBoundary(0.0, Direction.BACK, 100.0))
        assertFalse(TimelineFrameStep.atBoundary(0.0, Direction.FORWARD, 100.0))
        assertTrue(TimelineFrameStep.atBoundary(100.0, Direction.FORWARD, 100.0))
        assertFalse(TimelineFrameStep.atBoundary(100.0, Direction.BACK, 100.0))
        assertFalse(TimelineFrameStep.atBoundary(50.0, Direction.FORWARD, 100.0))
        assertFalse(TimelineFrameStep.atBoundary(50.0, Direction.BACK, 100.0))
    }

    @Test
    fun at_boundary_on_an_empty_timeline_is_true_both_ways() {
        assertTrue(TimelineFrameStep.atBoundary(0.0, Direction.BACK, 0.0))
        assertTrue(TimelineFrameStep.atBoundary(0.0, Direction.FORWARD, 0.0))
    }

    @Test
    fun at_boundary_treats_a_nan_playhead_as_zero() {
        assertTrue(TimelineFrameStep.atBoundary(Double.NaN, Direction.BACK, 100.0))
    }

    @Test
    fun the_last_whole_frame_of_a_fractional_length_is_the_forward_boundary() {
        assertTrue(TimelineFrameStep.atBoundary(100.0, Direction.FORWARD, 100.5))
    }

    @Test
    fun the_boundary_tick_fires_once_on_arrival_not_while_holding_against_the_wall() {
        // Walking in: not at the wall, then at the wall -> tick.
        assertTrue(TimelineHaptics.shouldBoundaryTick(wasAtBoundary = false, nowAtBoundary = true))
        // Still pushing against the wall (repeat steps) -> silent.
        assertFalse(TimelineHaptics.shouldBoundaryTick(wasAtBoundary = true, nowAtBoundary = true))
        // Mid-timeline repeat steps -> silent.
        assertFalse(TimelineHaptics.shouldBoundaryTick(wasAtBoundary = false, nowAtBoundary = false))
        // Leaving the wall -> silent.
        assertFalse(TimelineHaptics.shouldBoundaryTick(wasAtBoundary = true, nowAtBoundary = false))
    }

    // ---- repeat cadence ----

    @Test
    fun the_first_repeat_waits_out_the_initial_hold() {
        assertEquals(400L, TimelineFrameStep.repeatIntervalMs(0L))
        assertEquals(150L, TimelineFrameStep.repeatIntervalMs(250L))
        assertEquals(1L, TimelineFrameStep.repeatIntervalMs(399L))
    }

    @Test
    fun after_the_hold_it_repeats_ten_times_a_second() {
        assertEquals(100L, TimelineFrameStep.repeatIntervalMs(400L))
        assertEquals(100L, TimelineFrameStep.repeatIntervalMs(1000L))
        assertEquals(100L, TimelineFrameStep.repeatIntervalMs(1499L))
    }

    @Test
    fun after_one_and_a_half_seconds_held_it_repeats_twenty_times_a_second() {
        assertEquals(50L, TimelineFrameStep.repeatIntervalMs(1500L))
        assertEquals(50L, TimelineFrameStep.repeatIntervalMs(60_000L))
    }

    @Test
    fun a_negative_held_time_is_treated_as_just_pressed() {
        assertEquals(400L, TimelineFrameStep.repeatIntervalMs(-5L))
    }

    @Test
    fun the_cadence_is_never_zero_so_the_repeat_loop_always_yields() {
        for (held in listOf(-1L, 0L, 1L, 399L, 400L, 1499L, 1500L, Long.MAX_VALUE)) {
            assertTrue("held=$held", TimelineFrameStep.repeatIntervalMs(held) >= 1L)
        }
    }

    @Test
    fun a_full_hold_walks_the_documented_cadence() {
        // Simulate the loop the button runs: wait, step, accumulate.
        var held = 0L
        val stepTimes = ArrayList<Long>()
        while (held < 2000L) {
            held += TimelineFrameStep.repeatIntervalMs(held)
            stepTimes.add(held)
        }
        // First repeat at 400ms, then every 100ms to 1500ms, then every 50ms.
        assertEquals(400L, stepTimes[0])
        assertEquals(500L, stepTimes[1])
        assertTrue(stepTimes.contains(1500L))
        assertTrue(stepTimes.contains(1550L))
        // 400..1500 step 100 = 12 steps, then 1550..2000 step 50 = 10 steps.
        assertEquals(22, stepTimes.size)
    }
}
