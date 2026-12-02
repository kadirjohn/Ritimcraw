package com.ritim.ritimcraw.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.2: the audio window an export mixes (range rules, video-end clamp, <= 2 ms edge fades). */
class AudioExportWindowTest {

    @Test
    fun whole_project_window_spans_zero_to_video_end_with_no_fades() {
        // 60 frames @ 30 fps = 2 s = 96000 samples @ 48 kHz; mix plan total equals it.
        val w = AudioExportWindow.of(totalMixSamples = 96_000, totalFrames = 60, fps = 30, mixRateHz = 48_000)
        assertEquals(0L, w.startSample)
        assertEquals(96_000L, w.endSample)
        assertEquals(96_000L, w.frames)
        assertEquals(0, w.fadeInFrames)
        assertEquals(0, w.fadeOutFrames)
        assertEquals(1f, w.gainAt(0), 0f)
        assertEquals(1f, w.gainAt(95_999), 0f)
    }

    @Test
    fun audio_never_outlasts_the_video_end() {
        // The mix plan runs 1 s past the 2 s video (an audio tail): clamped to the last frame's end.
        val w = AudioExportWindow.of(totalMixSamples = 144_000, totalFrames = 60, fps = 30, mixRateHz = 48_000)
        assertEquals(96_000L, w.endSample)
        // A cut inside real audio gets the short fade-out so the cut does not click.
        assertEquals(96, w.fadeOutFrames)
    }

    @Test
    fun audio_shorter_than_the_video_is_not_stretched() {
        // The plan is shorter than the video (cannot normally happen, but clamp is min()).
        val w = AudioExportWindow.of(totalMixSamples = 48_000, totalFrames = 60, fps = 30, mixRateHz = 48_000)
        assertEquals(48_000L, w.endSample)
        assertEquals(0, w.fadeOutFrames)
    }

    @Test
    fun in_out_range_maps_frames_to_exact_samples_and_fades_the_cuts() {
        // In = frame 15 (0.5 s = 24000), Out = frame 45 (1.5 s = 72000).
        val w = AudioExportWindow.of(
            totalMixSamples = 96_000, totalFrames = 60, fps = 30, mixRateHz = 48_000,
            inFrame = 15, outFrame = 45,
        )
        assertEquals(24_000L, w.startSample)
        assertEquals(72_000L, w.endSample)
        assertEquals(48_000L, w.frames)
        assertEquals(96, w.fadeInFrames) // 2 ms @ 48 kHz
        assertEquals(96, w.fadeOutFrames)
        // Fade-in ramps 0 -> 1 over exactly 96 samples; sample-exact, linear.
        assertEquals(0f, w.gainAt(24_000), 0f)
        assertEquals(48f / 96f, w.gainAt(24_048), 1e-6f)
        assertEquals(1f, w.gainAt(24_096), 0f)
        // Fade-out ends at 0 on the last sample.
        assertEquals(1f, w.gainAt(72_000 - 97), 0f)
        assertEquals(0f, w.gainAt(72_000 - 1), 0f)
        assertEquals(95f / 96f, w.gainAt(72_000 - 96), 1e-6f)
    }

    @Test
    fun edge_fade_is_never_longer_than_two_milliseconds() {
        for (rate in intArrayOf(8_000, 22_050, 44_100, 48_000, 96_000)) {
            val w = AudioExportWindow.of(
                totalMixSamples = rate * 10L, totalFrames = 300, fps = 30, mixRateHz = rate,
                inFrame = 30, outFrame = 240,
            )
            assertTrue(w.fadeInFrames <= rate * 2 / 1000)
            assertTrue(w.fadeOutFrames <= rate * 2 / 1000)
            assertTrue(w.fadeInFrames > 0)
        }
    }

    @Test
    fun fades_shrink_on_a_window_shorter_than_both_fades() {
        // A 1-frame range @ 30 fps is 1600 samples; fades still fit; a 1-sample window cannot hold two.
        val tiny = AudioExportWindow(startSample = 100, endSample = 110, rateHz = 48_000, fadeInFrames = 96, fadeOutFrames = 96)
        for (i in 100L until 110L) assertTrue(tiny.gainAt(i) in 0f..1f)
        val built = AudioExportWindow.of(
            totalMixSamples = 96_000, totalFrames = 60, fps = 30, mixRateHz = 48_000, inFrame = 10, outFrame = 11,
        )
        assertEquals(1_600L, built.frames)
        assertTrue(built.fadeInFrames + built.fadeOutFrames <= built.frames)
    }

    @Test
    fun empty_or_inverted_range_yields_an_empty_window() {
        val w = AudioExportWindow.of(
            totalMixSamples = 96_000, totalFrames = 60, fps = 30, mixRateHz = 48_000, inFrame = 40, outFrame = 40,
        )
        assertEquals(0L, w.frames)
        val inv = AudioExportWindow.of(
            totalMixSamples = 96_000, totalFrames = 60, fps = 30, mixRateHz = 48_000, inFrame = 50, outFrame = 10,
        )
        assertEquals(0L, inv.frames)
    }
}
