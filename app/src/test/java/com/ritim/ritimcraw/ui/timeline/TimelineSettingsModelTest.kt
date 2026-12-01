package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.TimelineEdit
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.ui.timeline.TimelineSettingsModel.Change
import com.ritim.ritimcraw.ui.timeline.TimelineSettingsModel.Orientation
import com.ritim.ritimcraw.ui.timeline.TimelineSettingsModel.ResolutionPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TL-P1: the timeline settings sheet's pure model — option lists, the
 * current value marked selected, and the edit each change produces.
 * Only fields that REALLY reach the export/preview plan (width, height,
 * fps) are offered; colour space / transfer / HDR / orientationDeg are not.
 */
class TimelineSettingsModelTest {

    private fun project(output: TimelineOutput = TimelineOutput()) = TimelineProject(output = output)

    // ---- orientation ----

    @Test
    fun orientation_is_read_from_the_dimensions() {
        assertEquals(Orientation.LANDSCAPE, TimelineSettingsModel.orientationOf(TimelineOutput(1920, 1080)))
        assertEquals(Orientation.PORTRAIT, TimelineSettingsModel.orientationOf(TimelineOutput(1080, 1920)))
        assertEquals(Orientation.LANDSCAPE, TimelineSettingsModel.orientationOf(TimelineOutput(1080, 1080)))
    }

    @Test
    fun switching_to_portrait_swaps_the_dimensions_and_leaves_the_rest() {
        val out = TimelineOutput(width = 1920, height = 1080, fps = 24, orientationDeg = 0, hdr = false)
        val next = TimelineSettingsModel.withOrientation(out, Orientation.PORTRAIT)
        assertEquals(TimelineOutput(width = 1080, height = 1920, fps = 24), next)
    }

    @Test
    fun switching_to_the_orientation_already_active_changes_nothing() {
        val out = TimelineOutput(width = 1080, height = 1920)
        assertEquals(out, TimelineSettingsModel.withOrientation(out, Orientation.PORTRAIT))
        val sq = TimelineOutput(width = 1080, height = 1080)
        assertEquals(sq, TimelineSettingsModel.withOrientation(sq, Orientation.LANDSCAPE))
    }

    // ---- resolution ----

    @Test
    fun resolution_options_are_720_1080_1440_and_4k_in_order() {
        val opts = TimelineSettingsModel.resolutionOptions(TimelineOutput())
        assertEquals(
            listOf(ResolutionPreset.HD_720, ResolutionPreset.FHD_1080, ResolutionPreset.QHD_1440, ResolutionPreset.UHD_2160),
            opts.map { it.preset },
        )
        assertEquals(
            listOf(1280 to 720, 1920 to 1080, 2560 to 1440, 3840 to 2160),
            opts.map { it.width to it.height },
        )
    }

    @Test
    fun the_matching_preset_is_selected_and_no_custom_row_appears() {
        val opts = TimelineSettingsModel.resolutionOptions(TimelineOutput(1920, 1080))
        assertEquals(listOf(ResolutionPreset.FHD_1080), opts.filter { it.selected }.map { it.preset })
        assertTrue(opts.none { it.preset == null })
    }

    @Test
    fun portrait_projects_get_portrait_oriented_presets() {
        val opts = TimelineSettingsModel.resolutionOptions(TimelineOutput(1080, 1920))
        assertEquals(1080 to 1920, opts.first { it.selected }.let { it.width to it.height })
        assertEquals(720 to 1280, opts.first { it.preset == ResolutionPreset.HD_720 }.let { it.width to it.height })
    }

    @Test
    fun a_custom_size_appears_as_one_selected_read_only_row_last() {
        val opts = TimelineSettingsModel.resolutionOptions(TimelineOutput(1000, 562))
        val last = opts.last()
        assertNull(last.preset)
        assertTrue(last.selected)
        assertEquals(1000 to 562, last.width to last.height)
        assertEquals(1, opts.count { it.selected })
    }

    @Test
    fun choosing_a_preset_keeps_the_current_orientation_and_fps() {
        val out = TimelineOutput(width = 1080, height = 1920, fps = 25)
        val next = TimelineSettingsModel.withResolution(out, ResolutionPreset.UHD_2160)
        assertEquals(TimelineOutput(width = 2160, height = 3840, fps = 25), next)
        val land = TimelineSettingsModel.withResolution(TimelineOutput(), ResolutionPreset.HD_720)
        assertEquals(1280 to 720, land.width to land.height)
    }

    @Test
    fun every_preset_is_even_sized() {
        for (p in ResolutionPreset.entries) {
            assertEquals(0, p.long % 2)
            assertEquals(0, p.short % 2)
        }
    }

    // ---- fps ----

    @Test
    fun fps_options_are_the_export_integer_ladder() {
        assertEquals(listOf(24, 25, 30, 50, 60), TimelineSettingsModel.FPS_OPTIONS)
    }

    @Test
    fun fps_options_add_the_current_unlisted_rate_as_selected() {
        val opts = TimelineSettingsModel.fpsOptions(TimelineOutput(fps = 48))
        assertEquals(listOf(24, 25, 30, 48, 50, 60), opts.map { it.fps })
        assertEquals(listOf(48), opts.filter { it.selected }.map { it.fps })
        val std = TimelineSettingsModel.fpsOptions(TimelineOutput(fps = 30))
        assertEquals(listOf(30), std.filter { it.selected }.map { it.fps })
        assertEquals(5, std.size)
    }

    // ---- changes -> edits ----

    @Test
    fun an_unchanged_value_yields_no_edit() {
        val p = project(TimelineOutput(1920, 1080, fps = 30))
        assertNull(TimelineSettingsModel.editFor(p, Change.Resolution(ResolutionPreset.FHD_1080)))
        assertNull(TimelineSettingsModel.editFor(p, Change.Fps(30)))
        assertNull(TimelineSettingsModel.editFor(p, Change.Orient(Orientation.LANDSCAPE)))
    }

    @Test
    fun resolution_and_orientation_changes_become_set_output() {
        val p = project()
        val res = TimelineSettingsModel.editFor(p, Change.Resolution(ResolutionPreset.UHD_2160))
        assertEquals(TimelineEdit.SetOutput(TimelineOutput(width = 3840, height = 2160)), res)
        val ori = TimelineSettingsModel.editFor(p, Change.Orient(Orientation.PORTRAIT))
        assertEquals(TimelineEdit.SetOutput(TimelineOutput(width = 1080, height = 1920)), ori)
    }

    @Test
    fun an_fps_change_becomes_a_retime_edit_even_with_clips() {
        val edit = TimelineSettingsModel.editFor(project(), Change.Fps(24))
        assertEquals(TimelineEdit.Retime(24), edit)
    }

    @Test
    fun an_invalid_fps_yields_no_edit() {
        assertNull(TimelineSettingsModel.editFor(project(), Change.Fps(0)))
        assertNull(TimelineSettingsModel.editFor(project(), Change.Fps(-5)))
    }

    // ---- value text ----

    @Test
    fun size_text_uses_the_multiplication_sign() {
        assertEquals("1920×1080", TimelineSettingsModel.sizeText(1920, 1080))
    }

    @Test
    fun a_preset_has_a_short_name_from_its_short_edge() {
        assertEquals("720p", ResolutionPreset.HD_720.shortName)
        assertEquals("1080p", ResolutionPreset.FHD_1080.shortName)
        assertEquals("1440p", ResolutionPreset.QHD_1440.shortName)
        assertEquals("4K", ResolutionPreset.UHD_2160.shortName)
    }

    @Test
    fun no_unexposed_field_is_ever_edited() {
        val p = project(TimelineOutput(hdr = true, transfer = "hlg", colorSpace = "rec2020", orientationDeg = 90))
        val edit = TimelineSettingsModel.editFor(p, Change.Resolution(ResolutionPreset.HD_720)) as TimelineEdit.SetOutput
        assertTrue(edit.output.hdr)
        assertEquals("hlg", edit.output.transfer)
        assertEquals("rec2020", edit.output.colorSpace)
        assertEquals(90, edit.output.orientationDeg)
        assertNotNull(edit)
        assertFalse(edit.output.width == 0)
    }

    // ---- playhead across an fps change ----

    @Test
    fun the_playhead_keeps_its_time_across_an_fps_change() {
        // frame 90 @ 30 fps = 3.0 s -> frame 72 @ 24 fps
        assertEquals(72.0, TimelineSettingsModel.rescalePlayhead(90.0, 30, 24), 0.0)
        assertEquals(180.0, TimelineSettingsModel.rescalePlayhead(90.0, 30, 60), 0.0)
        assertEquals(0.0, TimelineSettingsModel.rescalePlayhead(0.0, 30, 24), 0.0)
        // same rate / unusable rate: untouched
        assertEquals(90.0, TimelineSettingsModel.rescalePlayhead(90.0, 30, 30), 0.0)
        assertEquals(90.0, TimelineSettingsModel.rescalePlayhead(90.0, 0, 24), 0.0)
    }
}
