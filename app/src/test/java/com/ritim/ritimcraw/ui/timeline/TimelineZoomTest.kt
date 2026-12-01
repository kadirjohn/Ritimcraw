package com.ritim.ritimcraw.ui.timeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TL-M3 zoom rules (pure JVM — the pinch/fit WIRING is device-verified,
 * the RULES are tested here). Units: zoom is DP PER FRAME (the saved,
 * density-independent value); pxPerFrame = dp * density.
 *
 * TL-M4a: the content-width CAP is GONE. The centre-fixed playhead lays out
 * only the viewport (TimelineViewport), so the range is the FIXED
 * [MIN_DP_PER_FRAME, MAX_DP_PER_FRAME] for every length — a 2h project
 * zooms to frame level like a 10s one. The fit zoom has no scroll tail
 * (fit = viewport / length) and the pinch's anchor is the playhead, so the
 * scroll-anchor math (anchoredScroll) is deleted along with its tests.
 */
class TimelineZoomTest {

    private val eps = 1e-4f
    private val density = 3f
    private val viewportPx = 900f

    // ---- constants ----

    @Test
    fun default_is_todays_fixed_scale() {
        assertEquals(4f, TimelineZoom.DEFAULT_DP_PER_FRAME, 0f)
    }

    @Test
    fun the_range_is_a_fixed_pair_of_constants() {
        assertEquals(64f, TimelineZoom.MAX_DP_PER_FRAME, 0f)
        assertEquals(0.0001f, TimelineZoom.MIN_DP_PER_FRAME, 0f)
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
        assertEquals(4f, TimelineZoom.clamp(4f, 300.0, viewportPx, density), eps)
    }

    @Test
    fun clamp_caps_at_max_for_a_short_timeline() {
        assertEquals(
            TimelineZoom.MAX_DP_PER_FRAME,
            TimelineZoom.clamp(500f, 100.0, viewportPx, density),
            eps,
        )
    }

    @Test
    fun clamp_is_not_held_down_by_a_long_timeline_the_content_cap_is_gone() {
        // TL-M3 cut MAX to ~0.3dp/frame for 2h; TL-M4a lays out only the
        // viewport, so ANY length reaches MAX.
        for (length in listOf(18_000.0, 432_000.0, 7_200_000.0, 1e9)) {
            assertEquals(
                "length=$length",
                TimelineZoom.MAX_DP_PER_FRAME,
                TimelineZoom.clamp(TimelineZoom.MAX_DP_PER_FRAME, length, viewportPx, density),
                eps,
            )
            assertEquals(
                "length=$length (over-request)",
                TimelineZoom.MAX_DP_PER_FRAME,
                TimelineZoom.clamp(1e9f, length, viewportPx, density),
                eps,
            )
        }
    }

    @Test
    fun a_two_hour_timeline_at_7_2_million_frames_clamps_to_max() {
        assertEquals(
            TimelineZoom.MAX_DP_PER_FRAME,
            TimelineZoom.clamp(64f, 7_200_000.0, viewportPx, density),
            0f,
        )
    }

    @Test
    fun clamp_floors_at_fit_for_a_long_timeline() {
        val length = 30_000.0
        val fit = TimelineZoom.fitDpPerFrame(length, viewportPx, density)
        assertEquals(
            fit,
            TimelineZoom.clamp(0.0001f, length, viewportPx, density),
            eps * 0.01f,
        )
        assertTrue(fit < TimelineZoom.DEFAULT_DP_PER_FRAME)
    }

    @Test
    fun clamp_floors_at_default_for_a_short_timeline_where_fit_exceeds_default() {
        // 50 frames: fit = 900/50/3 = 6 > DEFAULT
        assertEquals(
            TimelineZoom.DEFAULT_DP_PER_FRAME,
            TimelineZoom.clamp(0.01f, 50.0, viewportPx, density),
            eps,
        )
    }

    @Test
    fun clamp_never_goes_below_the_absolute_min_even_for_an_absurd_length() {
        assertEquals(
            TimelineZoom.MIN_DP_PER_FRAME,
            TimelineZoom.clamp(0f, 1e12, viewportPx, density),
            0f,
        )
    }

    @Test
    fun clamp_is_safe_for_nan_infinity_zero_and_negative() {
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0f, -3f)) {
            val dp = TimelineZoom.clamp(bad, 300.0, viewportPx, density)
            assertTrue("bad=$bad -> $dp", dp.isFinite() && dp > 0f)
        }
    }

    @Test
    fun clamp_survives_degenerate_environment() {
        val dp = TimelineZoom.clamp(4f, 300.0, 0f, 0f)
        assertTrue(dp.isFinite() && dp > 0f)
        val dp2 = TimelineZoom.clamp(4f, Double.NaN, viewportPx, density)
        assertTrue(dp2.isFinite() && dp2 > 0f)
    }

    // ---- effective (the saved zoom's render value: the fixed range only) ----

    @Test
    fun effective_holds_only_the_fixed_range_and_never_refits() {
        // A saved 4dp zoom on a timeline that has since grown 100x must NOT
        // be silently re-fitted to the viewport.
        assertEquals(4f, TimelineZoom.effectiveDpPerFrame(4f), 0f)
        assertEquals(TimelineZoom.MIN_DP_PER_FRAME, TimelineZoom.effectiveDpPerFrame(0f), 0f)
        assertEquals(TimelineZoom.MIN_DP_PER_FRAME, TimelineZoom.effectiveDpPerFrame(-5f), 0f)
        assertEquals(TimelineZoom.MAX_DP_PER_FRAME, TimelineZoom.effectiveDpPerFrame(1e6f), 0f)
        assertEquals(
            TimelineZoom.DEFAULT_DP_PER_FRAME,
            TimelineZoom.effectiveDpPerFrame(Float.NaN),
            0f,
        )
    }

    // ---- fit ----

    @Test
    fun fit_of_an_empty_timeline_is_default() {
        assertEquals(
            TimelineZoom.DEFAULT_DP_PER_FRAME,
            TimelineZoom.fitDpPerFrame(0.0, viewportPx, density),
            0f,
        )
    }

    @Test
    fun fit_is_the_viewport_over_the_length_with_no_tail() {
        val length = 300.0
        val fit = TimelineZoom.fitDpPerFrame(length, viewportPx, density)
        assertEquals(viewportPx / length.toFloat() / density, fit, 1e-6f)
        // the whole timeline spans exactly the viewport
        assertEquals(viewportPx.toDouble(), length * fit * density, 0.5)
    }

    @Test
    fun fit_never_goes_below_the_absolute_min() {
        val fit = TimelineZoom.fitDpPerFrame(1e12, viewportPx, density)
        assertEquals(TimelineZoom.MIN_DP_PER_FRAME, fit, 0f)
    }

    @Test
    fun fit_never_exceeds_max_for_a_one_frame_timeline() {
        val fit = TimelineZoom.fitDpPerFrame(1.0, viewportPx, density)
        assertEquals(TimelineZoom.MAX_DP_PER_FRAME, fit, 0f)
    }

    @Test
    fun fit_with_unmeasured_viewport_is_default() {
        assertEquals(
            TimelineZoom.DEFAULT_DP_PER_FRAME,
            TimelineZoom.fitDpPerFrame(300.0, 0f, density),
            0f,
        )
        assertEquals(
            TimelineZoom.DEFAULT_DP_PER_FRAME,
            TimelineZoom.fitDpPerFrame(300.0, Float.NaN, density),
            0f,
        )
    }

    @Test
    fun fit_of_a_two_hour_timeline_is_a_valid_zoom() {
        val length = 2.0 * 3600.0 * 30.0
        val fit = TimelineZoom.fitDpPerFrame(length, 1000f, density)
        assertTrue(fit >= TimelineZoom.MIN_DP_PER_FRAME)
        assertTrue(length * fit * density <= 1000.0 + 1.0)
    }

    @Test
    fun is_fit_recognises_the_fit_zoom_within_tolerance() {
        val fit = TimelineZoom.fitDpPerFrame(300.0, viewportPx, density)
        assertTrue(TimelineZoom.isFit(fit, 300.0, viewportPx, density))
        assertTrue(TimelineZoom.isFit(fit * 1.01f, 300.0, viewportPx, density))
        assertFalse(TimelineZoom.isFit(fit * 2f, 300.0, viewportPx, density))
    }

    // ---- pinch ----

    @Test
    fun pinch_multiplies() {
        assertEquals(8f, TimelineZoom.applyPinch(4f, 2f, 300.0, viewportPx, density), eps)
        assertEquals(2f, TimelineZoom.applyPinch(4f, 0.5f, 300.0, viewportPx, density), eps)
    }

    @Test
    fun pinch_of_one_changes_nothing() {
        assertEquals(4f, TimelineZoom.applyPinch(4f, 1f, 300.0, viewportPx, density), 0f)
    }

    @Test
    fun pinch_is_clamped_at_both_ends() {
        assertEquals(
            TimelineZoom.MAX_DP_PER_FRAME,
            TimelineZoom.applyPinch(60f, 100f, 100.0, viewportPx, density),
            eps,
        )
        val fit = TimelineZoom.fitDpPerFrame(30_000.0, viewportPx, density)
        assertEquals(
            fit,
            TimelineZoom.applyPinch(fit * 2f, 1e-6f, 30_000.0, viewportPx, density),
            fit * 0.01f,
        )
    }

    @Test
    fun a_pinch_on_a_two_hour_timeline_can_reach_frame_level() {
        assertEquals(
            TimelineZoom.MAX_DP_PER_FRAME,
            TimelineZoom.applyPinch(10f, 1000f, 7_200_000.0, viewportPx, density),
            eps,
        )
    }

    @Test
    fun pinch_ignores_nan_infinity_zero_and_negative_factors() {
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0f, -2f)) {
            assertEquals(
                "factor=$bad",
                4f,
                TimelineZoom.applyPinch(4f, bad, 300.0, viewportPx, density),
                0f,
            )
        }
    }

    // ---- limits ----

    @Test
    fun limit_reports_min_max_and_none() {
        val length = 30_000.0
        val lo = TimelineZoom.clamp(0f, length, viewportPx, density)
        assertEquals(TimelineZoom.Limit.MIN, TimelineZoom.limitOf(lo, length, viewportPx, density))
        val hi = TimelineZoom.clamp(1e9f, 100.0, viewportPx, density)
        assertEquals(TimelineZoom.Limit.MAX, TimelineZoom.limitOf(hi, 100.0, viewportPx, density))
        assertEquals(TimelineZoom.Limit.NONE, TimelineZoom.limitOf(4f, 300.0, viewportPx, density))
    }

    @Test
    fun a_long_timeline_reaches_the_max_limit_at_the_fixed_max() {
        val length = 7_200_000.0
        val hi = TimelineZoom.clamp(64f, length, viewportPx, density)
        assertEquals(TimelineZoom.Limit.MAX, TimelineZoom.limitOf(hi, length, viewportPx, density))
        // and a mid zoom on that same long timeline is NOT at a limit
        assertEquals(TimelineZoom.Limit.NONE, TimelineZoom.limitOf(8f, length, viewportPx, density))
    }
}
