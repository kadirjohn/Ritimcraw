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
 *
 * TL-Z1: the fit/floor changed. With the centre-fixed playhead the whole
 * timeline is on screen at EVERY playhead position only while
 * px <= (viewport/2 - margin) / length — the old viewport / length left half
 * the timeline off-screen with the playhead at an end. The tests below pin the
 * new value, the playhead sweep that proves visibility, and a regression test
 * that the OLD value cut the content.
 */
class TimelineZoomTest {

    private val eps = 1e-4f
    private val density = 3f
    private val viewportPx = 900f

    /** TL-Z1 edge margin in dp (mirrors TimelineZoom.FIT_MARGIN_DP on purpose: a value change must be deliberate). */
    private val marginDp = 12f

    /** The expected fit in dp/frame: (viewport/2 - margin) / length / density. */
    private fun expectedFit(length: Double, vp: Float = viewportPx, d: Float = density): Float =
        ((vp / 2f - marginDp * d) / length / d).toFloat()

    /** Both halves of the content, in px, with the playhead at [playhead]. */
    private fun leftExtentPx(playhead: Double, dp: Float, d: Float) = playhead * dp * d
    private fun rightExtentPx(length: Double, playhead: Double, dp: Float, d: Float) =
        (length - playhead) * dp * d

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
        // 20 frames: fit = (450 - 36) / 20 / 3 = 6.9 > DEFAULT (TL-Z1: was 50 frames
        // under fit = viewport/length; the half-viewport fit needs a shorter timeline)
        assertEquals(
            TimelineZoom.DEFAULT_DP_PER_FRAME,
            TimelineZoom.clamp(0.01f, 20.0, viewportPx, density),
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
    fun fit_is_half_the_viewport_minus_the_margin_over_the_length() {
        // TL-Z1 (was: viewport / length): the centre-fixed playhead shows
        // content only within viewport/2 of it on each side.
        val length = 300.0
        val fit = TimelineZoom.fitDpPerFrame(length, viewportPx, density)
        assertEquals(expectedFit(length), fit, 1e-6f)
        // the whole timeline spans half the viewport minus the margin
        assertEquals((viewportPx / 2f - marginDp * density).toDouble(), length * fit * density, 0.5)
    }

    @Test
    fun ten_clips_of_ten_seconds_at_30fps_fit_example() {
        val length = 3000.0
        val vp = 1080f
        val d = 2.6f
        val fit = TimelineZoom.fitDpPerFrame(length, vp, d)
        // (540 - 31.2) / 3000 / 2.6
        assertEquals(0.065231f, fit, 1e-5f)
        assertTrue(fit < TimelineZoom.DEFAULT_DP_PER_FRAME)
        assertEquals(fit, TimelineZoom.minDpPerFrame(length, vp, d), 0f)
    }

    @Test
    fun fit_shows_all_content_at_every_playhead_position() {
        val length = 3000.0
        val vp = 1080f
        val d = 2.6f
        val fit = TimelineZoom.fitDpPerFrame(length, vp, d)
        var p = 0.0
        while (p <= length) {
            assertTrue(
                "left of playhead=$p",
                leftExtentPx(p, fit, d) <= vp / 2.0 - marginDp * d + 0.01,
            )
            assertTrue(
                "right of playhead=$p",
                rightExtentPx(length, p, fit, d) <= vp / 2.0 - marginDp * d + 0.01,
            )
            p += 50.0
        }
        // the three named positions, margin-free bound (viewport/2)
        for (head in listOf(0.0, 1500.0, 3000.0)) {
            assertTrue(leftExtentPx(head, fit, d) <= vp / 2.0)
            assertTrue(rightExtentPx(length, head, fit, d) <= vp / 2.0)
        }
    }

    @Test
    fun the_old_viewport_over_length_fit_cut_the_content_at_an_end_playhead() {
        // REGRESSION (the reason for TL-Z1): at viewport/length the content is
        // exactly one viewport wide, centre-anchored on the playhead, so with
        // the playhead at 0 the right 3000 frames * px = 1080px overflow the
        // visible half (540px) — 5 of the 10 clips off-screen.
        val length = 3000.0
        val vp = 1080f
        val d = 2.6f
        val oldFitDp = vp / length.toFloat() / d
        assertTrue(rightExtentPx(length, 0.0, oldFitDp, d) > vp / 2.0)
        assertTrue(leftExtentPx(length, oldFitDp, d) > vp / 2.0) // playhead at end, mirror
        // visible frames at playhead 0 under the old fit: only half
        val visibleFrames = (vp / 2.0) / (oldFitDp * d)
        assertEquals(1500.0, visibleFrames, 0.5)
        // the new fit's floor is below the old one, so the new floor is reachable
        assertTrue(TimelineZoom.fitDpPerFrame(length, vp, d) < oldFitDp)
        assertTrue(TimelineZoom.minDpPerFrame(length, vp, d) < oldFitDp)
    }

    @Test
    fun a_single_short_clip_does_not_shrink_below_default() {
        // one 10s@30fps clip = 300 frames; fit = (450-36)/300/3 = 0.46 < DEFAULT
        // is a pinch-out target; but a 20-frame timeline floors AT default.
        assertEquals(
            TimelineZoom.DEFAULT_DP_PER_FRAME,
            TimelineZoom.minDpPerFrame(20.0, viewportPx, density),
            0f,
        )
        assertTrue(TimelineZoom.minDpPerFrame(300.0, viewportPx, density) <= TimelineZoom.DEFAULT_DP_PER_FRAME)
        // and it never exceeds DEFAULT for any length
        for (len in listOf(1.0, 10.0, 90.0, 300.0, 3000.0, 432_000.0)) {
            assertTrue(
                "len=$len",
                TimelineZoom.minDpPerFrame(len, viewportPx, density) <= TimelineZoom.DEFAULT_DP_PER_FRAME,
            )
        }
    }

    @Test
    fun pinch_out_stops_at_the_new_floor_and_reports_min() {
        val length = 3000.0
        val vp = 1080f
        val d = 2.6f
        val floor = TimelineZoom.minDpPerFrame(length, vp, d)
        assertEquals(floor, TimelineZoom.clamp(0.0001f, length, vp, d), 1e-7f)
        val pinched = TimelineZoom.applyPinch(floor * 1.2f, 0.1f, length, vp, d)
        assertEquals(floor, pinched, 1e-7f)
        assertEquals(TimelineZoom.Limit.MIN, TimelineZoom.limitOf(pinched, length, vp, d))
        // and a value above the floor is not a limit
        assertEquals(
            TimelineZoom.Limit.NONE,
            TimelineZoom.limitOf(floor * 2f, length, vp, d),
        )
    }

    @Test
    fun the_floor_is_finite_and_scales_inversely_with_length() {
        // not "forever": doubling the content halves the floor, and it is
        // bounded below by MIN
        val a = TimelineZoom.minDpPerFrame(3000.0, viewportPx, density)
        val b = TimelineZoom.minDpPerFrame(6000.0, viewportPx, density)
        assertEquals(a / 2f, b, a * 1e-4f)
        assertTrue(b >= TimelineZoom.MIN_DP_PER_FRAME)
    }

    @Test
    fun a_two_hour_60fps_timeline_floor_is_at_least_the_absolute_min() {
        val length = 2.0 * 3600.0 * 60.0 // 432000
        val fit = TimelineZoom.fitDpPerFrame(length, 1080f, 2.6f)
        val floor = TimelineZoom.minDpPerFrame(length, 1080f, 2.6f)
        assertTrue(fit >= TimelineZoom.MIN_DP_PER_FRAME)
        assertTrue(floor >= TimelineZoom.MIN_DP_PER_FRAME)
        // and everything is still visible from either end
        assertTrue(length * fit * 2.6f <= 1080f / 2f)
    }

    @Test
    fun degenerate_fit_inputs_are_never_negative_nan_or_zero() {
        val cases = listOf(
            // length, viewport, density
            Triple(3000.0, 0f, 2.6f),
            Triple(3000.0, -50f, 2.6f),
            Triple(3000.0, Float.NaN, 2.6f),
            Triple(3000.0, Float.POSITIVE_INFINITY, 2.6f),
            Triple(0.0, 1080f, 2.6f),
            Triple(-5.0, 1080f, 2.6f),
            Triple(Double.NaN, 1080f, 2.6f),
            Triple(3000.0, 1080f, 0f),
            Triple(3000.0, 1080f, Float.NaN),
            // margin (12dp * 3 = 36px) exceeds viewport/2 (20px): a sliver of a screen
            Triple(3000.0, 40f, 3f),
            Triple(3000.0, 72f, 3f), // margin == viewport/2 exactly
        )
        for ((len, vp, d) in cases) {
            val fit = TimelineZoom.fitDpPerFrame(len, vp, d)
            val floor = TimelineZoom.minDpPerFrame(len, vp, d)
            assertTrue("fit($len,$vp,$d)=$fit", fit.isFinite() && fit > 0f)
            assertTrue("floor($len,$vp,$d)=$floor", floor.isFinite() && floor > 0f)
            assertTrue("fit>=MIN", fit >= TimelineZoom.MIN_DP_PER_FRAME)
        }
    }

    @Test
    fun a_margin_wider_than_the_half_viewport_falls_back_to_half_of_half() {
        // viewport 40px, density 3: margin 36 > 20. fit = max(MIN, 40/2/length*0.5) / density
        val length = 3000.0
        val fit = TimelineZoom.fitDpPerFrame(length, 40f, 3f)
        assertEquals((40.0 / 2.0 / length * 0.5 / 3.0).toFloat(), fit, 1e-7f)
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
        assertTrue(length * fit * density <= 1000.0 / 2.0 + 1.0) // TL-Z1: half the viewport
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
