package com.ritim.ritimcraw.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 2.2: EXIF orientation → displayed size, pixel transform plan, bounded decode size. */
class ImageOrientationTest {

    @Test
    fun the_eight_exif_values_map_to_the_standard_plan() {
        val expected = mapOf(
            1 to ImageOrientation.Plan(0, false),
            2 to ImageOrientation.Plan(0, true),
            3 to ImageOrientation.Plan(180, false),
            4 to ImageOrientation.Plan(180, true),
            5 to ImageOrientation.Plan(90, true),
            6 to ImageOrientation.Plan(90, false),
            7 to ImageOrientation.Plan(-90, true),
            8 to ImageOrientation.Plan(-90, false),
        )
        for ((exif, plan) in expected) assertEquals("exif $exif", plan, ImageOrientation.plan(exif))
    }

    @Test
    fun absent_and_garbage_orientations_are_upright() {
        for (exif in listOf(0, -1, 9, 255)) assertEquals(ImageOrientation.Plan(0, false), ImageOrientation.plan(exif))
    }

    @Test
    fun quarter_turns_swap_the_displayed_size() {
        for (exif in listOf(5, 6, 7, 8)) assertEquals(3024 to 4032, ImageOrientation.displaySize(4032, 3024, exif))
        for (exif in listOf(0, 1, 2, 3, 4)) assertEquals(4032 to 3024, ImageOrientation.displaySize(4032, 3024, exif))
    }

    @Test
    fun rotation_degrees_follow_the_exif_interface_convention() {
        assertEquals(listOf(0, 0, 0, 180, 180, 270, 90, 90, 270), (0..8).map(ImageOrientation::rotationDegrees))
        assertTrue(listOf(2, 4, 5, 7).all(ImageOrientation::isMirrored))
        assertFalse(listOf(0, 1, 3, 6, 8).any(ImageOrientation::isMirrored))
    }

    @Test
    fun the_sample_size_bounds_memory_but_never_upsamples() {
        assertEquals(1, ImageOrientation.sampleSize(200, 100, 256))
        assertEquals(1, ImageOrientation.sampleSize(511, 300, 256))
        assertEquals(2, ImageOrientation.sampleSize(512, 300, 256))
        // 48 MP (8000x6000): decoded long edge 500 >= 256 at 16.
        assertEquals(16, ImageOrientation.sampleSize(8000, 6000, 256))
        assertTrue(8000 / ImageOrientation.sampleSize(8000, 6000, 256) >= 256)
        assertEquals(1, ImageOrientation.sampleSize(0, 0, 256))
    }

    @Test
    fun fit_within_scales_the_long_edge_down_only() {
        assertEquals(256 to 192, ImageOrientation.fitWithin(500, 375, 256))
        assertEquals(144 to 256, ImageOrientation.fitWithin(1080, 1920, 256))
        assertEquals(100 to 50, ImageOrientation.fitWithin(100, 50, 256))
        assertEquals(256 to 1, ImageOrientation.fitWithin(10_000, 1, 256))
    }
}
