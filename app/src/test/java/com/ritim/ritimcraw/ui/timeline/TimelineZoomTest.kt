package com.ritim.ritimcraw.ui.timeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TL-M3 zoom rules (pure JVM — the pinch/fit WIRING is device-verified,
 * the RULES are tested here). Units: zoom is DP PER FRAME (the saved,
 * density-independent value); pxPerFrame = dp * density.
 */
class TimelineZoomTest {

    private val eps = 1e-4f
    private val density = 3f
    private val viewportPx = 900f
    private val tailPx = 192f

    // ---- constants ----

    @Test
    fun default_is_todays_fixed_scale() {
        assertEquals(4f, TimelineZoom.DEFAULT_DP_PER_FRAME, 0f)
    }

    @Test
    fun a_two_hour_60fps_timeline_fits_a_narrow_phone_at_the_absolute_min() {
        val frames = 2.0 * 3600.0 * 60.0 // 432000
        val contentDp = frames * TimelineZoom.MIN_DP_PER_FRAME
        assertTrue("2h@60 content at MIN must be < 240dp, was $contentDp", contentDp < 240.0)
    }

    // ---- clamp ----

    @Test
    fun clamp_keeps_a_value_inside_the_range() {
        assertEquals(
            4f,
            TimelineZoom.clamp(4f, 300.0, viewportPx, density, tailPx),
            eps,
        )
    }

    @Test
    fun clamp_caps_at_max_for_a_short_timeline() {
        assertEquals(
            TimelineZoom.MAX_DP_PER_FRAME,
            TimelineZoom.clamp(500f, 100.0, viewportPx, density, tailPx),
            eps,
        )
    }

    @Test
    fun clamp_floors_at_fit_for_a_long_timeline() {
        val length = 30_000.0
        val fit = TimelineZoom.fitDpPerFrame(length, viewportPx, density, tailPx)
        assertEquals(
            fit,
            TimelineZoom.clamp(0.0001f, length, viewportPx, density, tailPx),
            eps * 0.01f,
        )
        assertTrue(fit < TimelineZoom.DEFAULT_DP_PER_FRAME)
    }

    @Test
    fun clamp_floors_at_default_for_a_short_timeline_where_fit_exceeds_default() {
        // 50 frames: fit = ~(900-192)/50/3 = 4.7 > DEFAULT
        assertEquals(
            TimelineZoom.DEFAULT_DP_PER_FRAME,
            TimelineZoom.clamp(0.01f, 50.0, viewportPx, density, tailPx),
            eps,
        )
    }

    @Test
    fun clamp_content_width_cap_prevents_the_compose_constraint_crash() {
        // The trap: Compose cannot represent a layout size > ~262143px on
        // an axis. A 10-minute 30fps timeline at MAX zoom would be
        // 18000 * 64dp * 3 = 3.4M px. The clamp must keep content (plus
        // tail) under the 262143 ceiling.
        val length = 18_000.0
        val dp = TimelineZoom.clamp(TimelineZoom.MAX_DP_PER_FRAME, length, viewportPx, density, tailPx)
        val contentPx = length * dp * density + tailPx
        assertTrue("content $contentPx must stay under 262143", contentPx < 262_143.0)
        assertTrue(dp < TimelineZoom.MAX_DP_PER_FRAME)
        assertTrue(dp > 0f)
    }

    @Test
    fun clamp_content_cap_holds_for_extreme_lengths_at_any_requested_zoom() {
        for (length in listOf(1.0, 90.0, 5_000.0, 50_000.0, 500_000.0, 5_000_000.0)) {
            for (req in listOf(0.0001f, 0.5f, 4f, 64f, 1e9f)) {
                val dp = TimelineZoom.clamp(req, length, viewportPx, density, tailPx)
                val contentPx = length * dp * density + tailPx
                assertTrue(
                    "length=$length req=$req dp=$dp content=$contentPx",
                    contentPx < 262_143.0 || dp <= TimelineZoom.MIN_DP_PER_FRAME,
                )
            }
        }
    }

    @Test
    fun clamp_is_safe_for_nan_infinity_zero_and_negative() {
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0f, -3f)) {
            val dp = TimelineZoom.clamp(bad, 300.0, viewportPx, density, tailPx)
            assertTrue("bad=$bad -> $dp", dp.isFinite() && dp > 0f)
        }
    }

    @Test
    fun clamp_survives_degenerate_environment() {
        val dp = TimelineZoom.clamp(4f, 300.0, 0f, 0f, 0f)
        assertTrue(dp.isFinite() && dp > 0f)
        val dp2 = TimelineZoom.clamp(4f, Double.NaN, viewportPx, density, tailPx)
        assertTrue(dp2.isFinite() && dp2 > 0f)
    }

    // ---- effective (crash cap only, no fit floor) ----

    @Test
    fun effective_caps_only_the_content_width_and_the_absolute_floor() {
        // A saved 4dp zoom on a timeline that has since grown 100x must
        // not crash and must NOT be silently re-fit to the viewport.
        val length = 100_000.0
        val dp = TimelineZoom.effectiveDpPerFrame(4f, length, density)
        assertTrue(length * dp * density < 262_143.0)
        assertEquals(4f, TimelineZoom.effectiveDpPerFrame(4f, 300.0, density), 0f)
        assertEquals(
            TimelineZoom.MIN_DP_PER_FRAME,
            TimelineZoom.effectiveDpPerFrame(0f, 300.0, density),
            0f,
        )
        assertEquals(
            TimelineZoom.DEFAULT_DP_PER_FRAME,
            TimelineZoom.effectiveDpPerFrame(Float.NaN, 300.0, density),
            0f,
        )
    }

    // ---- fit ----

    @Test
    fun fit_of_an_empty_timeline_is_default() {
        assertEquals(
            TimelineZoom.DEFAULT_DP_PER_FRAME,
            TimelineZoom.fitDpPerFrame(0.0, viewportPx, density, tailPx),
            0f,
        )
    }

    @Test
    fun fit_of_a_single_clip_fills_the_viewport_minus_tail() {
        val length = 300.0
        val fit = TimelineZoom.fitDpPerFrame(length, viewportPx, density, tailPx)
        val contentPx = length * fit * density + tailPx
        assertEquals(viewportPx.toDouble(), contentPx, 0.5)
    }

    @Test
    fun fit_never_goes_below_the_absolute_min() {
        val fit = TimelineZoom.fitDpPerFrame(1e12, viewportPx, density, tailPx)
        assertEquals(TimelineZoom.MIN_DP_PER_FRAME, fit, 0f)
    }

    @Test
    fun fit_never_exceeds_max_for_a_one_frame_timeline() {
        val fit = TimelineZoom.fitDpPerFrame(1.0, viewportPx, density, tailPx)
        assertEquals(TimelineZoom.MAX_DP_PER_FRAME, fit, 0f)
    }

    @Test
    fun fit_with_unmeasured_viewport_is_default() {
        assertEquals(
            TimelineZoom.DEFAULT_DP_PER_FRAME,
            TimelineZoom.fitDpPerFrame(300.0, 0f, density, tailPx),
            0f,
        )
        // viewport smaller than the tail: nothing left to fit into
        assertEquals(
            TimelineZoom.DEFAULT_DP_PER_FRAME,
            TimelineZoom.fitDpPerFrame(300.0, 100f, density, tailPx),
            0f,
        )
    }

    @Test
    fun fit_of_a_two_hour_timeline_is_a_valid_zoom() {
        val length = 2.0 * 3600.0 * 30.0
        val fit = TimelineZoom.fitDpPerFrame(length, 1000f, density, tailPx)
        assertTrue(fit >= TimelineZoom.MIN_DP_PER_FRAME)
        assertTrue(length * fit * density + tailPx <= 1000.0 + 1.0)
    }

    @Test
    fun is_fit_recognises_the_fit_zoom_within_tolerance() {
        val fit = TimelineZoom.fitDpPerFrame(300.0, viewportPx, density, tailPx)
        assertTrue(TimelineZoom.isFit(fit, 300.0, viewportPx, density, tailPx))
        assertTrue(TimelineZoom.isFit(fit * 1.01f, 300.0, viewportPx, density, tailPx))
        assertFalse(TimelineZoom.isFit(fit * 2f, 300.0, viewportPx, density, tailPx))
    }

    // ---- pinch ----

    @Test
    fun pinch_multiplies() {
        assertEquals(
            8f,
            TimelineZoom.applyPinch(4f, 2f, 300.0, viewportPx, density, tailPx),
            eps,
        )
        assertEquals(
            2f,
            TimelineZoom.applyPinch(4f, 0.5f, 300.0, viewportPx, density, tailPx),
            eps,
        )
    }

    @Test
    fun pinch_of_one_changes_nothing() {
        assertEquals(
            4f,
            TimelineZoom.applyPinch(4f, 1f, 300.0, viewportPx, density, tailPx),
            0f,
        )
    }

    @Test
    fun pinch_is_clamped_at_both_ends() {
        assertEquals(
            TimelineZoom.MAX_DP_PER_FRAME,
            TimelineZoom.applyPinch(60f, 100f, 100.0, viewportPx, density, tailPx),
            eps,
        )
        val fit = TimelineZoom.fitDpPerFrame(30_000.0, viewportPx, density, tailPx)
        assertEquals(
            fit,
            TimelineZoom.applyPinch(fit * 2f, 1e-6f, 30_000.0, viewportPx, density, tailPx),
            fit * 0.01f,
        )
    }

    @Test
    fun pinch_ignores_nan_infinity_zero_and_negative_factors() {
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0f, -2f)) {
            assertEquals(
                "factor=$bad",
                4f,
                TimelineZoom.applyPinch(4f, bad, 300.0, viewportPx, density, tailPx),
                0f,
            )
        }
    }

    // ---- limits ----

    @Test
    fun limit_reports_min_max_and_none() {
        val length = 30_000.0
        val lo = TimelineZoom.clamp(0f, length, viewportPx, density, tailPx)
        assertEquals(TimelineZoom.Limit.MIN, TimelineZoom.limitOf(lo, length, viewportPx, density, tailPx))
        val hi = TimelineZoom.clamp(1e9f, 100.0, viewportPx, density, tailPx)
        assertEquals(TimelineZoom.Limit.MAX, TimelineZoom.limitOf(hi, 100.0, viewportPx, density, tailPx))
        assertEquals(TimelineZoom.Limit.NONE, TimelineZoom.limitOf(4f, 300.0, viewportPx, density, tailPx))
    }

    @Test
    fun a_content_cap_counts_as_the_max_limit() {
        val length = 18_000.0
        val capped = TimelineZoom.clamp(64f, length, viewportPx, density, tailPx)
        assertEquals(TimelineZoom.Limit.MAX, TimelineZoom.limitOf(capped, length, viewportPx, density, tailPx))
    }

    // ---- anchored scroll ----

    @Test
    fun anchor_keeps_the_frame_under_the_focal_point_fixed() {
        val oldScroll = 500f
        val oldPx = 12f
        val newPx = 30f
        val focalX = 200f
        val frameBefore = (oldScroll + focalX) / oldPx
        val newScroll = TimelineZoom.anchoredScroll(oldScroll, oldPx, newPx, focalX)
        val frameAfter = (newScroll + focalX) / newPx
        assertEquals(frameBefore, frameAfter, 1e-3f)
    }

    @Test
    fun anchor_at_focal_zero_keeps_the_left_edge_frame() {
        val newScroll = TimelineZoom.anchoredScroll(240f, 12f, 24f, 0f)
        assertEquals(480f, newScroll, 1e-3f) // frame 20 stays at x=0
    }

    @Test
    fun anchor_in_the_middle_of_the_viewport() {
        // viewport 800, focal 400, scroll 0, frame 400/4 = 100 under the finger
        val newScroll = TimelineZoom.anchoredScroll(0f, 4f, 8f, 400f)
        assertEquals(400f, newScroll, 1e-3f) // 100*8 - 400
    }

    @Test
    fun anchor_at_the_right_edge() {
        val newScroll = TimelineZoom.anchoredScroll(100f, 5f, 10f, 800f)
        // frame (100+800)/5 = 180 -> 180*10 - 800 = 1000
        assertEquals(1000f, newScroll, 1e-3f)
    }

    @Test
    fun anchor_with_no_scale_change_returns_the_same_scroll() {
        assertEquals(321f, TimelineZoom.anchoredScroll(321f, 7f, 7f, 123f), 1e-3f)
    }

    @Test
    fun anchor_zoom_in_then_out_returns_to_the_start() {
        val start = 640f
        val focal = 310f
        val inScroll = TimelineZoom.anchoredScroll(start, 6f, 18f, focal)
        val back = TimelineZoom.anchoredScroll(inScroll, 18f, 6f, focal)
        assertEquals(start, back, 1e-2f)
    }

    @Test
    fun anchor_never_goes_negative() {
        // zooming OUT near the left edge would want a negative scroll
        val s = TimelineZoom.anchoredScroll(10f, 20f, 2f, 300f)
        assertEquals(0f, s, 0f)
    }

    @Test
    fun anchor_survives_degenerate_inputs() {
        assertEquals(50f, TimelineZoom.anchoredScroll(50f, 0f, 4f, 10f), 0f)
        assertEquals(50f, TimelineZoom.anchoredScroll(50f, 4f, Float.NaN, 10f), 0f)
        // NaN scroll is treated as 0: frame 2.5 under the finger -> 2.5*8-10
        assertEquals(10f, TimelineZoom.anchoredScroll(Float.NaN, 4f, 8f, 10f), 1e-3f)
        assertEquals(0f, TimelineZoom.anchoredScroll(-30f, 4f, 4f, 10f), 0f)
    }
}
