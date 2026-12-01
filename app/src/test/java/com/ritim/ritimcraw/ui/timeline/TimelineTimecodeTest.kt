package com.ritim.ritimcraw.ui.timeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TL-M4a (Premiere-style ruler): the playhead's frame-accurate timecode
 * `M:SS ff` (and `H:MM:SS ff` from an hour up) and the ruler's label
 * collision rule — pure JVM. The playhead read-out is the frame-accurate
 * tool, so it shows the frame at EVERY zoom; the "centisecond only when
 * very close" rule belongs to the ruler's own labels (TimelineGeometry.
 * labelStyleFor) and is locked in TimelineRulerZoomTest.
 */
class TimelineTimecodeTest {

    private fun parts(frame: Double, fps: Int) = TimelineGeometry.timecodeParts(frame, fps)

    @Test
    fun frame_zero_is_all_zeros() {
        val p = parts(0.0, 30)
        assertEquals("0:00", p.main)
        assertEquals("00", p.frames)
    }

    @Test
    fun the_frame_digits_are_the_frame_within_the_second() {
        val p = parts(45.0, 30) // 1s + 15f
        assertEquals("0:01", p.main)
        assertEquals("15", p.frames)
    }

    @Test
    fun the_frame_field_is_playhead_modulo_fps() {
        for (frame in listOf(0, 1, 29, 30, 31, 59, 60, 1234, 108_000)) {
            val p = parts(frame.toDouble(), 30)
            assertEquals("frame=$frame", (frame % 30).toString().padStart(2, '0'), p.frames)
        }
    }

    @Test
    fun minutes_roll_over_without_an_hour_field() {
        val p = parts(30.0 * 65 + 3, 30) // 1:05 + 3f
        assertEquals("1:05", p.main)
        assertEquals("03", p.frames)
        assertEquals("59:59", parts(30.0 * 3599, 30).main)
    }

    @Test
    fun an_hour_or_more_switches_to_the_hour_form() {
        val p = parts(30.0 * (3600 + 61) + 7, 30) // 1:01:01 + 7f
        assertEquals("1:01:01", p.main)
        assertEquals("07", p.frames)
        assertEquals("2:00:00", parts(30.0 * 7200, 30).main)
    }

    @Test
    fun the_frame_field_widens_for_a_high_frame_rate() {
        // 120fps: frames 0..119 need three digits so the field never changes width
        assertEquals("007", parts(127.0, 120).frames)
        assertEquals("119", parts(119.0, 120).frames)
        assertEquals("00", parts(0.0, 60).frames) // 60fps stays two
        assertEquals(2, TimelineGeometry.frameDigits(24))
        assertEquals(2, TimelineGeometry.frameDigits(100)) // 0..99
        assertEquals(3, TimelineGeometry.frameDigits(101))
    }

    @Test
    fun a_fractional_mid_scrub_playhead_reads_the_nearest_whole_frame() {
        assertEquals("15", parts(45.4, 30).frames)
        assertEquals("16", parts(45.6, 30).frames)
        // a rounding carry rolls into the seconds, never prints "30"
        val p = parts(29.6, 30)
        assertEquals("0:01", p.main)
        assertEquals("00", p.frames)
    }

    @Test
    fun degenerate_input_reads_zero() {
        for (bad in listOf(Double.NaN, -5.0, Double.NEGATIVE_INFINITY)) {
            assertEquals("0:00", parts(bad, 30).main)
            assertEquals("00", parts(bad, 30).frames)
        }
        // a non-positive fps falls back to the house default (24)
        assertEquals("0:01", parts(24.0, 0).main)
        assertEquals("0:01", parts(24.0, -3).main)
    }

    @Test
    fun a_huge_frame_stays_exact() {
        // 6e7 frames @ 30fps = 2,000,000 s = 555:33:20
        val p = parts(60_000_007.0, 30)
        assertEquals("555:33:20", p.main)
        assertEquals("07", p.frames)
    }

    @Test
    fun the_text_form_is_main_space_frames() {
        assertEquals("0:20 24", TimelineGeometry.timecodeText(30.0 * 20 + 24, 30))
        assertEquals("0:01 15", TimelineGeometry.timecodeText(45.0, 30))
        assertEquals("1:01:01 07", TimelineGeometry.timecodeText(30.0 * 3661 + 7, 30))
    }

    // ---- ruler label collision ----

    @Test
    fun a_label_overlapping_the_blocked_band_is_hidden() {
        // label centre 500, half-width 20 => 480..520; band 490..560
        assertTrue(TimelineViewport.overlapsBand(500f, 20f, 490f, 560f, gutterPx = 0f))
    }

    @Test
    fun a_label_clear_of_the_band_by_more_than_the_gutter_is_kept() {
        // label right edge 520, band starts at 540: 20px clear
        assertFalse(TimelineViewport.overlapsBand(500f, 20f, 540f, 600f, gutterPx = 10f))
        // the gutter eats the gap: 20px clear < 25px gutter
        assertTrue(TimelineViewport.overlapsBand(500f, 20f, 540f, 600f, gutterPx = 25f))
    }

    @Test
    fun the_band_is_symmetric_left_and_right() {
        assertTrue(TimelineViewport.overlapsBand(100f, 20f, 110f, 200f, 0f))
        assertTrue(TimelineViewport.overlapsBand(300f, 20f, 100f, 290f, 0f))
        assertFalse(TimelineViewport.overlapsBand(50f, 20f, 100f, 200f, 0f))
    }

    @Test
    fun an_empty_or_degenerate_band_blocks_nothing() {
        assertFalse(TimelineViewport.overlapsBand(500f, 20f, 600f, 590f, 0f)) // end < start
        assertFalse(TimelineViewport.overlapsBand(500f, 20f, Float.NaN, 600f, 0f))
        assertFalse(TimelineViewport.overlapsBand(Float.NaN, 20f, 400f, 600f, 0f))
    }
}
