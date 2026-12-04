package com.ritim.ritimcraw.data.audio

import com.ritim.ritimcraw.data.timeline.AudioPlan
import com.ritim.ritimcraw.data.timeline.ClipAudioState
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.5: clip slice (px) -> source samples, through the trim, matching the mixer's placement. */
class WaveformMappingTest {

    private val out = LongArray(2)

    private fun clip(srcStart: Double, tlStart: Double, len: Double) = TimelineClip(
        id = "c", trackId = "t1", sourceId = "s",
        sourceRange = FrameRange(srcStart, srcStart + len),
        timelineRange = FrameRange(tlStart, tlStart + len),
    )

    @Test
    fun an_untrimmed_clip_maps_pixels_to_its_first_samples() {
        // 30 fps, 48 kHz: one frame = 1600 samples; 10 px per frame.
        WaveformMapping.sourceSpan(0.0, 0.0, 100.0, 10.0, 30, 48000, out)
        assertEquals(0L, out[0])
        assertEquals(16_000L, out[1])
    }

    @Test
    fun a_trimmed_clip_shows_the_kept_part_of_the_source_wherever_it_sits() {
        // Trimmed 2 s in, placed at 10 s: pixel 0 is source 2 s, not 0 and not 10 s.
        val c = clip(srcStart = 60.0, tlStart = 300.0, len = 90.0)
        val pxPerFrame = 4.0
        val fullWidth = c.timelineRange.duration * pxPerFrame
        WaveformMapping.sourceSpan(c.sourceRange.start, 0.0, fullWidth, pxPerFrame, 30, 48000, out)
        val placement = AudioPlan.placementOf(c, sourceRateHz = 48000, mixRateHz = 48000, projectFps = 30)
        assertEquals(placement.sourceStartSample, out[0])
        assertEquals(placement.sourceEndSample, out[1])
        assertEquals(96_000L, out[0])
    }

    @Test
    fun a_visible_slice_in_the_middle_of_a_long_clip_reads_only_its_samples() {
        // 1 h clip at 64 px/frame; the slice starts 1_000_000 px in (Double offsets).
        WaveformMapping.sourceSpan(0.0, 1_000_000.0, 1_001_080.0, 64.0, 30, 48000, out)
        // 15625 frames * 1600 and 15641.875 * 1600 (floor/ceil of a Double: within one sample).
        assertEquals(25_000_000.0, out[0].toDouble(), 1.0)
        assertEquals(25_027_000.0, out[1].toDouble(), 1.0)
    }

    @Test
    fun a_44k_source_uses_its_own_rate_with_the_mixer_rounding() {
        val c = clip(srcStart = 7.0, tlStart = 0.0, len = 23.0)
        WaveformMapping.sourceSpan(c.sourceRange.start, 0.0, 23.0 * 3.0, 3.0, 24, 44100, out)
        val p = AudioPlan.placementOf(c, sourceRateHz = 44100, mixRateHz = 48000, projectFps = 24)
        // Edges are floor/ceil of the exact positions: they contain the mixer's rounded window.
        assertTrue(out[0] <= p.sourceStartSample && p.sourceStartSample - out[0] <= 1)
        assertTrue(out[1] >= p.sourceEndSample && out[1] - p.sourceEndSample <= 1)
    }

    @Test
    fun gain_scales_the_picture_and_mute_does_not_flatten_it() {
        assertEquals(1f, WaveformMapping.visualGain(ClipAudioState.UNITY), 1e-6f)
        assertEquals(0.501f, WaveformMapping.visualGain(ClipAudioState(gainDb = -6f)), 1e-3f)
        assertEquals(2f, WaveformMapping.visualGain(ClipAudioState(gainDb = 6.0206f)), 1e-3f)
        assertEquals(1f, WaveformMapping.visualGain(ClipAudioState(muted = true)), 1e-6f)
    }
}
