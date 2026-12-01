package com.ritim.ritimcraw.ui.timeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TL-M3 ruler rules: the TIME-ALIGNED major step ladder, the three-regime
 * label text (far/mid/near), minor subdivisions, the visible-window tick
 * plan, and the px-based snap threshold + sticky label offset. Pure JVM.
 *
 * The owner's rule, locked here: "salise ve saniye kısmı yalnızca timeline
 * çok detaylı olursa gösterilsin" — fractions of a second are NEVER in a
 * label while the major step is >= 1 second.
 */
class TimelineRulerZoomTest {

    private val fpsList = listOf(24, 25, 30, 50, 60, 120)
    private val flat60: (TimelineGeometry.RulerLabelStyle) -> Float = { 60f }

    // ---- step candidates ----

    @Test
    fun candidates_are_ascending_and_whole_second_beyond_a_second() {
        for (fps in fpsList) {
            val c = TimelineGeometry.rulerStepCandidatesFrames(fps)
            assertEquals(c, c.sorted())
            assertEquals(c.distinct(), c)
            assertEquals(1, c.first())
            for (step in c.filter { it >= fps }) {
                assertEquals("fps=$fps step=$step", 0, step % fps)
            }
        }
    }

    @Test
    fun candidates_include_the_documented_sub_second_and_second_ladder_at_30fps() {
        val c = TimelineGeometry.rulerStepCandidatesFrames(30)
        assertEquals(listOf(1, 2, 5, 10, 15), c.filter { it < 30 })
        val seconds = c.filter { it >= 30 }.map { it / 30 }
        assertEquals(
            listOf(1, 2, 5, 10, 15, 30, 60, 120, 300, 600, 900, 1800, 3600, 7200, 18000, 36000),
            seconds,
        )
    }

    @Test
    fun candidates_at_24fps_add_quarter_and_half_second() {
        val c = TimelineGeometry.rulerStepCandidatesFrames(24)
        assertEquals(listOf(1, 2, 5, 6, 10, 12), c.filter { it < 24 })
    }

    @Test
    fun candidates_at_25fps_have_no_odd_half_second() {
        val c = TimelineGeometry.rulerStepCandidatesFrames(25)
        assertEquals(listOf(1, 2, 5, 10), c.filter { it < 25 })
    }

    @Test
    fun candidates_fall_back_to_the_house_default_fps_for_a_bad_fps() {
        assertEquals(
            TimelineGeometry.rulerStepCandidatesFrames(com.ritim.ritimcraw.util.Format.DEFAULT_FPS),
            TimelineGeometry.rulerStepCandidatesFrames(0),
        )
    }

    // ---- step choice ----

    @Test
    fun step_is_the_smallest_candidate_that_clears_the_label_spacing_30fps() {
        // 64px/frame: one frame is 64 >= 60
        assertEquals(1, TimelineGeometry.majorStepFramesFor(64f, 30, 300.0, flat60))
        // 4px/frame: 10 frames = 40 < 60, 15 frames = 60 >= 60
        assertEquals(15, TimelineGeometry.majorStepFramesFor(4f, 30, 300.0, flat60))
        // 2px/frame: 15 frames = 30 < 60; 1s = 30 frames = 60 >= 60
        assertEquals(30, TimelineGeometry.majorStepFramesFor(2f, 30, 300.0, flat60))
        // just under: 2s
        assertEquals(60, TimelineGeometry.majorStepFramesFor(1.99f, 30, 300.0, flat60))
    }

    @Test
    fun step_boundary_between_half_second_and_one_second() {
        // 30fps at 4px/frame: the 0.5s step is 60px. With a 60px budget it
        // wins (sub-second label); with 61 the ladder moves to 1s.
        assertEquals(15, TimelineGeometry.majorStepFramesFor(4f, 30, 300.0) { 60f })
        assertEquals(30, TimelineGeometry.majorStepFramesFor(4f, 30, 300.0) { 61f })
    }

    @Test
    fun step_at_24_and_60fps() {
        // 24fps, 5px/frame: 10 frames = 50, 12 frames (0.5s) = 60 -> 12
        assertEquals(12, TimelineGeometry.majorStepFramesFor(5f, 24, 300.0, flat60))
        // 60fps, 2px/frame: 30 frames (0.5s) = 60 -> 30
        assertEquals(30, TimelineGeometry.majorStepFramesFor(2f, 60, 300.0, flat60))
        // 60fps, 1px/frame: 1s = 60 frames = 60 -> 60
        assertEquals(60, TimelineGeometry.majorStepFramesFor(1f, 60, 300.0, flat60))
    }

    @Test
    fun step_beyond_a_second_is_always_on_a_whole_second_boundary() {
        for (fps in fpsList) {
            var px = 0.0001f
            while (px < 64f) {
                val step = TimelineGeometry.majorStepFramesFor(px, fps, 300.0, flat60)
                if (step >= fps) {
                    assertEquals("fps=$fps px=$px step=$step", 0, step % fps)
                }
                px *= 1.37f
            }
        }
    }

    @Test
    fun step_is_monotone_as_zoom_out_increases() {
        for (fps in fpsList) {
            var prev = 0
            var px = 64f
            while (px > 0.0001f) {
                val step = TimelineGeometry.majorStepFramesFor(px, fps, 300.0, flat60)
                assertTrue("fps=$fps px=$px", step >= prev)
                prev = step
                px /= 1.21f
            }
        }
    }

    @Test
    fun step_never_collides_spacing_budget_unless_at_the_ladder_top() {
        for (fps in fpsList) {
            var px = 0.01f
            while (px < 64f) {
                val step = TimelineGeometry.majorStepFramesFor(px, fps, 300.0, flat60)
                assertTrue("fps=$fps px=$px step=$step", step * px >= 60f)
                px *= 1.5f
            }
        }
    }

    @Test
    fun wider_label_styles_demand_more_spacing() {
        // The fractional style is wider than the plain one: with the
        // spacing lambda scaled by label width the ladder skips the
        // sub-second step that would crowd.
        val scaled: (TimelineGeometry.RulerLabelStyle) -> Float = {
            TimelineGeometry.defaultMinMajorPx(it, basePx = 40f)
        }
        // 30fps, 4px/frame: 0.5s = 60px, but its label needs 40*1.75=70.
        assertEquals(30, TimelineGeometry.majorStepFramesFor(4f, 30, 300.0, scaled))
    }

    @Test
    fun default_min_major_scales_with_label_char_count() {
        val plain = TimelineGeometry.RulerLabelStyle(showHours = false, fractionDigits = 0)
        val cs = TimelineGeometry.RulerLabelStyle(showHours = false, fractionDigits = 2)
        val hms = TimelineGeometry.RulerLabelStyle(showHours = true, fractionDigits = 0)
        assertEquals(40f, TimelineGeometry.defaultMinMajorPx(plain, 40f), 0.001f)
        assertTrue(TimelineGeometry.defaultMinMajorPx(cs, 40f) > 40f)
        assertTrue(TimelineGeometry.defaultMinMajorPx(hms, 40f) > 40f)
    }

    // ---- 2 hour timeline ----

    @Test
    fun a_two_hour_30fps_timeline_at_fit_steps_by_ten_minutes_and_labels_with_hours() {
        val length = 2.0 * 3600.0 * 30.0
        val px = 1000f / length.toFloat() // fit into 1000px
        val step = TimelineGeometry.majorStepFramesFor(px, 30, length, flat60)
        assertEquals(10 * 60 * 30, step)
        val style = TimelineGeometry.labelStyleFor(step, 30, length)
        assertEquals(TimelineGeometry.RulerLabelStyle(showHours = true, fractionDigits = 0), style)
        assertEquals("0:00:00", TimelineGeometry.timeLabelText(0.0, 30, style))
        assertEquals("0:10:00", TimelineGeometry.timeLabelText(step.toDouble(), 30, style))
        assertEquals("1:00:00", TimelineGeometry.timeLabelText(3600.0 * 30, 30, style))
    }

    // ---- label style + text ----

    @Test
    fun style_has_no_fraction_when_step_is_a_second_or_more() {
        for (fps in fpsList) {
            for (len in listOf(10.0, 300.0, 216_000.0)) {
                for (step in TimelineGeometry.rulerStepCandidatesFrames(fps).filter { it >= fps }) {
                    assertEquals(
                        "fps=$fps step=$step",
                        0,
                        TimelineGeometry.labelStyleFor(step, fps, len).fractionDigits,
                    )
                }
            }
        }
    }

    @Test
    fun style_has_fractions_only_below_a_second() {
        for (fps in fpsList) {
            for (step in TimelineGeometry.rulerStepCandidatesFrames(fps).filter { it < fps }) {
                assertTrue(
                    "fps=$fps step=$step",
                    TimelineGeometry.labelStyleFor(step, fps, 300.0).fractionDigits > 0,
                )
            }
        }
    }

    @Test
    fun style_uses_milliseconds_when_a_frame_is_shorter_than_a_centisecond() {
        // 240fps: 1 frame = 4.17ms -> 2 digits would repeat labels
        assertEquals(3, TimelineGeometry.labelStyleFor(1, 240, 300.0).fractionDigits)
        // 120fps: 8.33ms -> still distinct at centiseconds? 1 frame < 10ms -> 3 digits
        assertEquals(3, TimelineGeometry.labelStyleFor(1, 120, 300.0).fractionDigits)
        // 60fps: 16.7ms -> centiseconds
        assertEquals(2, TimelineGeometry.labelStyleFor(1, 60, 300.0).fractionDigits)
        // exactly 10ms is centiseconds
        assertEquals(2, TimelineGeometry.labelStyleFor(1, 100, 300.0).fractionDigits)
    }

    @Test
    fun hours_field_appears_iff_the_timeline_is_an_hour_or_longer() {
        assertFalse(TimelineGeometry.labelStyleFor(30, 30, 30.0 * 3599).showHours)
        assertTrue(TimelineGeometry.labelStyleFor(30, 30, 30.0 * 3600).showHours)
    }

    @Test
    fun far_labels_are_minutes_seconds_only() {
        val style = TimelineGeometry.labelStyleFor(150, 30, 9000.0) // 5s step
        assertEquals("0:00", TimelineGeometry.timeLabelText(0.0, 30, style))
        assertEquals("0:05", TimelineGeometry.timeLabelText(150.0, 30, style))
        assertEquals("1:40", TimelineGeometry.timeLabelText(3000.0, 30, style))
        val minuteStyle = TimelineGeometry.labelStyleFor(1800, 30, 54_000.0) // 1min step
        assertEquals("5:00", TimelineGeometry.timeLabelText(9000.0, 30, minuteStyle))
        assertEquals("10:00", TimelineGeometry.timeLabelText(18000.0, 30, minuteStyle))
    }

    @Test
    fun near_labels_show_centiseconds() {
        val style = TimelineGeometry.labelStyleFor(10, 30, 300.0)
        assertEquals("0:00.00", TimelineGeometry.timeLabelText(0.0, 30, style))
        assertEquals("0:00.33", TimelineGeometry.timeLabelText(10.0, 30, style))
        assertEquals("0:00.67", TimelineGeometry.timeLabelText(20.0, 30, style))
        assertEquals("0:01.00", TimelineGeometry.timeLabelText(30.0, 30, style))
        assertEquals("0:01.33", TimelineGeometry.timeLabelText(40.0, 30, style))
        val half = TimelineGeometry.labelStyleFor(15, 30, 300.0)
        assertEquals("0:00.50", TimelineGeometry.timeLabelText(15.0, 30, half))
    }

    @Test
    fun near_labels_at_24_and_60fps() {
        val s24 = TimelineGeometry.labelStyleFor(6, 24, 300.0)
        assertEquals("0:00.25", TimelineGeometry.timeLabelText(6.0, 24, s24))
        assertEquals("0:00.96", TimelineGeometry.timeLabelText(23.0, 24, s24))
        val s60 = TimelineGeometry.labelStyleFor(1, 60, 300.0)
        assertEquals("0:00.98", TimelineGeometry.timeLabelText(59.0, 60, s60))
        assertEquals("0:01.02", TimelineGeometry.timeLabelText(61.0, 60, s60))
    }

    @Test
    fun rounding_carries_into_the_next_second() {
        // 300fps frame 299 = 0.99667s -> 99.67cs -> rounds to 100cs = 1.00
        val style = TimelineGeometry.RulerLabelStyle(showHours = false, fractionDigits = 2)
        assertEquals("0:01.00", TimelineGeometry.timeLabelText(299.0, 300, style))
        // and across a minute
        assertEquals("1:00.00", TimelineGeometry.timeLabelText(300.0 * 60 - 1, 300, style))
    }

    @Test
    fun millisecond_labels_for_very_high_fps() {
        val style = TimelineGeometry.labelStyleFor(1, 240, 300.0)
        assertEquals("0:00.004", TimelineGeometry.timeLabelText(1.0, 240, style))
        assertEquals("0:00.021", TimelineGeometry.timeLabelText(5.0, 240, style))
        assertEquals("0:01.000", TimelineGeometry.timeLabelText(240.0, 240, style))
    }

    @Test
    fun hour_timeline_near_labels_keep_the_hour_prefix() {
        val style = TimelineGeometry.labelStyleFor(30, 60, 2.0 * 3600 * 60) // 0.5s step, 2h
        assertEquals("1:00:00.50", TimelineGeometry.timeLabelText(3600.0 * 60 + 30, 60, style))
    }

    @Test
    fun label_text_survives_a_bad_fps_and_negative_frame() {
        val style = TimelineGeometry.RulerLabelStyle(showHours = false, fractionDigits = 0)
        assertEquals("0:00", TimelineGeometry.timeLabelText(-5.0, 30, style))
        // bad fps -> Format.DEFAULT_FPS (24): 30 frames = 1.25s
        assertEquals("0:01", TimelineGeometry.timeLabelText(30.0, 0, style))
    }

    // ---- THE OWNER'S INVARIANT ----

    @Test
    fun no_fractions_in_any_label_while_the_step_is_a_second_or_more() {
        // Property-style sweep: every fps x every zoom x short/long
        // timelines. Whenever the chosen step is >= 1s, NO label on the
        // ruler may carry a '.' (centisecond/millisecond field) or an 'f'.
        for (fps in fpsList) {
            for (length in listOf(60.0, 3_000.0, 54_000.0, 216_000.0, 432_000.0)) {
                var px = 0.0005f
                while (px < 64f) {
                    val step = TimelineGeometry.majorStepFramesFor(px, fps, length, flat60)
                    val style = TimelineGeometry.labelStyleFor(step, fps, length)
                    val ticks = TimelineGeometry.rulerTicksIn(
                        length, step, 1, 0.0, minOf(length, step * 12.0),
                    ).filter { it.major }
                    for (t in ticks) {
                        val text = TimelineGeometry.timeLabelText(t.frame, fps, style)
                        if (step >= fps) {
                            assertFalse(
                                "fps=$fps px=$px step=$step -> '$text'",
                                text.contains('.') || text.contains('f'),
                            )
                        }
                    }
                    px *= 1.29f
                }
            }
        }
    }

    @Test
    fun fractions_do_appear_when_zoomed_in_far_enough() {
        val step = TimelineGeometry.majorStepFramesFor(64f, 30, 300.0, flat60)
        assertTrue(step < 30)
        val style = TimelineGeometry.labelStyleFor(step, 30, 300.0)
        assertTrue(TimelineGeometry.timeLabelText(1.0, 30, style).contains('.'))
    }

    // ---- minor subdivisions + ticks ----

    @Test
    fun subdivisions_divide_the_step_exactly() {
        for (fps in fpsList) {
            for (step in TimelineGeometry.rulerStepCandidatesFrames(fps)) {
                val d = TimelineGeometry.minorDivisionsFor(step, 100f, 4f)
                assertTrue(d >= 1)
                assertEquals("fps=$fps step=$step d=$d", 0, step % d)
            }
        }
    }

    @Test
    fun subdivisions_respect_the_minimum_minor_spacing() {
        // 1s step at 30fps, 2px/frame: majors 60px apart; the finest
        // legal subdivision (thirds = 20px, fifths = 12px) cannot reach 40px.
        assertEquals(1, TimelineGeometry.minorDivisionsFor(30, 2f, 40f))
        assertTrue(TimelineGeometry.minorDivisionsFor(30, 2f, 8f) > 1)
        // single-frame step has nothing to subdivide
        assertEquals(1, TimelineGeometry.minorDivisionsFor(1, 64f, 4f))
    }

    @Test
    fun ticks_in_window_are_aligned_and_majors_are_step_multiples() {
        val ticks = TimelineGeometry.rulerTicksIn(
            lengthFrames = 600.0, stepFrames = 30, divisions = 5,
            fromFrame = 0.0, toFrame = 600.0,
        )
        // 21 majors (0..600) + 4 minors between each of the 20 gaps
        assertEquals(21, ticks.count { it.major })
        assertEquals(20 * 4, ticks.count { !it.major })
        assertTrue(ticks.filter { it.major }.all { it.frame % 30.0 == 0.0 })
        assertTrue(ticks.filter { !it.major }.all { it.frame % 6.0 == 0.0 && it.frame % 30.0 != 0.0 })
        assertEquals(ticks.map { it.frame }, ticks.map { it.frame }.sorted())
    }

    @Test
    fun ticks_in_window_only_cover_the_window_and_the_length() {
        val ticks = TimelineGeometry.rulerTicksIn(
            lengthFrames = 600.0, stepFrames = 30, divisions = 1,
            fromFrame = 100.0, toFrame = 200.0,
        )
        assertEquals(listOf(120.0, 150.0, 180.0), ticks.map { it.frame })
        val past = TimelineGeometry.rulerTicksIn(600.0, 30, 1, 500.0, 5000.0)
        assertEquals(600.0, past.last().frame, 0.0)
        assertTrue(TimelineGeometry.rulerTicksIn(600.0, 30, 1, 700.0, 900.0).isEmpty())
    }

    @Test
    fun ticks_in_window_degenerate_inputs_are_empty() {
        assertTrue(TimelineGeometry.rulerTicksIn(0.0, 30, 1, 0.0, 100.0).isEmpty())
        assertTrue(TimelineGeometry.rulerTicksIn(600.0, 0, 1, 0.0, 100.0).isEmpty())
        assertTrue(TimelineGeometry.rulerTicksIn(600.0, 30, 1, 200.0, 100.0).isEmpty())
        assertTrue(TimelineGeometry.rulerTicksIn(Double.NaN, 30, 1, 0.0, 100.0).isEmpty())
    }

    @Test
    fun tick_count_stays_bounded_for_a_huge_timeline_window() {
        // A 2h timeline drawn through a ~1000px window must not mint
        // hundreds of thousands of ticks.
        val length = 432_000.0
        val px = 0.01f
        val step = TimelineGeometry.majorStepFramesFor(px, 60, length, flat60)
        val div = TimelineGeometry.minorDivisionsFor(step, px, 6f)
        val win = TimelineGeometry.visibleFrameWindow(scrollPx = 0f, viewportPx = 1000f, pxPerFrame = px, marginPx = 60f)
        val ticks = TimelineGeometry.rulerTicksIn(length, step, div, win.start, win.end)
        assertTrue("was ${ticks.size}", ticks.size < 400)
    }

    // ---- visible window ----

    @Test
    fun visible_window_maps_scroll_and_viewport_to_frames_with_margin() {
        val w = TimelineGeometry.visibleFrameWindow(
            scrollPx = 400f, viewportPx = 800f, pxPerFrame = 4f, marginPx = 40f,
        )
        assertEquals(90.0, w.start, 1e-6) // (400-40)/4
        assertEquals(310.0, w.end, 1e-6) // (400+800+40)/4
    }

    @Test
    fun visible_window_floors_at_zero_and_survives_bad_scale() {
        val w = TimelineGeometry.visibleFrameWindow(10f, 800f, 4f, 40f)
        assertEquals(0.0, w.start, 0.0)
        val bad = TimelineGeometry.visibleFrameWindow(0f, 800f, 0f, 0f)
        assertEquals(0.0, bad.start, 0.0)
        assertEquals(0.0, bad.end, 0.0)
    }

    // ---- snap threshold in px ----

    @Test
    fun snap_threshold_is_a_constant_on_screen_distance() {
        assertEquals(3.5, TimelineGeometry.snapThresholdFrames(4f, 14f), 1e-9)
        assertEquals(14.0 / 64.0, TimelineGeometry.snapThresholdFrames(64f, 14f), 1e-9)
        assertEquals(1400.0, TimelineGeometry.snapThresholdFrames(0.01f, 14f), 1e-2)
    }

    @Test
    fun snap_threshold_falls_back_to_two_frames_for_a_bad_scale() {
        assertEquals(2.0, TimelineGeometry.snapThresholdFrames(0f, 14f), 0.0)
        assertEquals(2.0, TimelineGeometry.snapThresholdFrames(Float.NaN, 14f), 0.0)
        assertEquals(2.0, TimelineGeometry.snapThresholdFrames(4f, Float.NaN), 0.0)
    }

    // ---- sticky label ----

    @Test
    fun sticky_label_stays_put_while_the_clip_start_is_visible() {
        assertEquals(0, TimelineGeometry.stickyLabelOffsetPx(0, 100, 5000, 120))
        assertEquals(0, TimelineGeometry.stickyLabelOffsetPx(100, 100, 5000, 120))
    }

    @Test
    fun sticky_label_follows_the_viewport_left_edge_inside_a_wide_clip() {
        assertEquals(300, TimelineGeometry.stickyLabelOffsetPx(400, 100, 5000, 120))
    }

    @Test
    fun sticky_label_never_leaves_the_clip_at_the_far_end() {
        assertEquals(4880, TimelineGeometry.stickyLabelOffsetPx(9000, 100, 5000, 120))
    }

    @Test
    fun sticky_label_wider_than_the_clip_does_not_move() {
        assertEquals(0, TimelineGeometry.stickyLabelOffsetPx(150, 100, 80, 120))
    }
}
