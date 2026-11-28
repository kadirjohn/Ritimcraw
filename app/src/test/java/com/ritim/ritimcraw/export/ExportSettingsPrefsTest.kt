package com.ritim.ritimcraw.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The remembered export settings reopen a sheet without the target frame
 * rate: it is a per-clip choice (a remembered 30 made a 60 fps clip's sheet
 * suggest 30 fps).
 */
class ExportSettingsPrefsTest {

    @Test
    fun a_remembered_target_fps_does_not_carry_to_the_next_clip() {
        val remembered = ExportSettings(targetFps = TargetFps.FPS_30)
        assertEquals(TargetFps.SOURCE, ExportSettingsPrefs.forNewSheet(remembered).targetFps)
    }

    @Test
    fun every_other_remembered_setting_is_kept() {
        val remembered = ExportSettings(
            codec = ExportCodec.HEVC, bitDepth = 10, targetFps = TargetFps.FPS_25,
            loudnessTargetLufs = -14f, audioKbps = 192,
        )
        val reopened = ExportSettingsPrefs.forNewSheet(remembered)
        assertEquals(remembered.copy(targetFps = TargetFps.SOURCE), reopened)
        assertEquals(ExportCodec.HEVC, reopened.codec)
        assertEquals(10, reopened.bitDepth)
        assertEquals(-14f, reopened.loudnessTargetLufs)
        assertEquals(192, reopened.audioKbps)
    }

    @Test
    fun the_e5_audio_choices_round_trip_through_the_prefs() {
        // (E5-C, night 29-11) The remembered loudness/rate/channel choices
        // reopen with the sheet — the same SharedPreferences wire the
        // jobs carry (ExportSettingsWire v3), so the round trip is the
        // render/parse pair itself, never a lossy copy.
        val remembered = ExportSettings(
            loudnessTargetLufs = -16f, truePeakDbtp = -1f,
            audioSampleRateHz = 44100, audioChannels = 1,
        )
        val encoded = ExportSettingsPrefs.encode(remembered)
        val decoded = ExportSettingsPrefs.decode(encoded)
        assertEquals(remembered, decoded)
        assertEquals(-16f, decoded!!.loudnessTargetLufs)
        assertEquals(44100, decoded.audioSampleRateHz)
        assertEquals(1, decoded.audioChannels)
        // The defaults encode to the OFF/SOURCE shape and decode back to
        // exactly the default settings (the v3 omit-when-default rule).
        val defaults = ExportSettingsPrefs.decode(ExportSettingsPrefs.encode(ExportSettings()))
        assertEquals(ExportSettings(), defaults)
        assertNull(defaults!!.audioSampleRateHz)
        assertNull(defaults.audioChannels)
        assertNull(defaults.loudnessTargetLufs)
    }

    @Test
    fun a_source_target_stays_source_and_the_default_is_unchanged() {
        assertEquals(TargetFps.SOURCE, ExportSettingsPrefs.forNewSheet(ExportSettings()).targetFps)
        assertEquals(ExportSettings(), ExportSettingsPrefs.forNewSheet(ExportSettings()))
    }
}
