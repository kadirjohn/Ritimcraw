package com.ritim.ritimcraw.ui.timeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** TL-P1: the selected clip's info chip text — known fields only, never a guess. */
class ClipInfoChipTest {

    @Test
    fun all_known_fields_join_with_middle_dots() {
        assertEquals(
            "1920×1080 · 24 fps · 0:12",
            ClipInfoChip.text(width = 1920, height = 1080, fps = 24.0, durationUs = 12_000_000L),
        )
    }

    @Test
    fun unknown_fields_are_skipped() {
        assertEquals("24 fps · 0:12", ClipInfoChip.text(null, null, 24.0, 12_000_000L))
        assertEquals("1920×1080 · 0:12", ClipInfoChip.text(1920, 1080, null, 12_000_000L))
        assertEquals("1920×1080 · 30 fps", ClipInfoChip.text(1920, 1080, 30.0, null))
        assertEquals("1920×1080", ClipInfoChip.text(1920, 1080, null, null))
    }

    @Test
    fun nothing_known_means_no_chip() {
        assertNull(ClipInfoChip.text(null, null, null, null))
        assertNull(ClipInfoChip.text(0, 0, 0.0, 0L))
        assertNull(ClipInfoChip.text(1920, null, null, null))
    }

    @Test
    fun fractional_fps_shows_two_decimals_like_the_export_sheet() {
        assertEquals("29.97 fps", ClipInfoChip.text(null, null, 29.97, null))
        assertEquals("30 fps", ClipInfoChip.text(null, null, 29.999, null))
    }

    @Test
    fun durations_format_as_minutes_seconds_and_hours() {
        assertEquals("0:59", ClipInfoChip.duration(59_000_000L))
        assertEquals("1:05", ClipInfoChip.duration(65_000_000L))
        assertEquals("1:02:03", ClipInfoChip.duration(3_723_000_000L))
        assertEquals("0:12", ClipInfoChip.duration(11_600_000L))
    }

    @Test
    fun sub_second_durations_show_tenths_instead_of_a_false_zero() {
        assertEquals("0.4 s", ClipInfoChip.duration(400_000L))
    }

    @Test
    fun a_resolution_string_parses_wxh() {
        assertEquals(1920 to 1080, ClipInfoChip.parseResolution("1920x1080"))
        assertNull(ClipInfoChip.parseResolution(null))
        assertNull(ClipInfoChip.parseResolution("garbage"))
        assertNull(ClipInfoChip.parseResolution("0x1080"))
    }
}
