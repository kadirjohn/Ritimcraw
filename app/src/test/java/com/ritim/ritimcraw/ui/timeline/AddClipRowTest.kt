package com.ritim.ritimcraw.ui.timeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** TL-S1: the add-a-clip row's second line (pure JVM). Unknown facts are never written. */
class AddClipRowTest {

    @Test
    fun resolution_and_duration_join_with_a_middle_dot() {
        assertEquals("1920×1080 · 0:12", AddClipRow.subtitle(1920, 1080, 12_000_000L))
    }

    @Test
    fun unknown_resolution_is_skipped() {
        assertEquals("0:12", AddClipRow.subtitle(0, 0, 12_000_000L))
        assertEquals("0:12", AddClipRow.subtitle(1920, 0, 12_000_000L))
        assertEquals("0:12", AddClipRow.subtitle(0, 1080, 12_000_000L))
        assertEquals("0:12", AddClipRow.subtitle(-1, -1, 12_000_000L))
    }

    @Test
    fun unknown_duration_is_skipped() {
        assertEquals("1920×1080", AddClipRow.subtitle(1920, 1080, 0L))
        assertEquals("1920×1080", AddClipRow.subtitle(1920, 1080, -5L))
    }

    @Test
    fun nothing_known_means_no_line_at_all() {
        assertNull(AddClipRow.subtitle(0, 0, 0L))
        assertNull(AddClipRow.subtitle(-1, 0, -1L))
    }

    @Test
    fun duration_is_minutes_and_two_digit_seconds() {
        assertEquals("0:05", AddClipRow.formatDuration(5_000_000L))
        assertEquals("1:00", AddClipRow.formatDuration(60_000_000L))
        assertEquals("12:34", AddClipRow.formatDuration((12 * 60 + 34) * 1_000_000L))
        assertEquals("59:59", AddClipRow.formatDuration((59 * 60 + 59) * 1_000_000L))
    }

    @Test
    fun duration_from_one_hour_gains_the_hour_field() {
        assertEquals("1:00:00", AddClipRow.formatDuration(3_600_000_000L))
        assertEquals("1:02:03", AddClipRow.formatDuration((3600 + 2 * 60 + 3) * 1_000_000L))
    }

    @Test
    fun duration_rounds_to_the_nearest_second_but_never_to_zero() {
        // 0:00 would read as "empty"; a real clip of 0.4s is shown as the second it occupies.
        assertEquals("0:01", AddClipRow.formatDuration(400_000L))
        assertEquals("0:12", AddClipRow.formatDuration(11_600_000L))
    }
}
