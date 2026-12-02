package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.ui.timeline.TimelineGeometry
import com.ritim.ritimcraw.ui.timeline.TimelineSettingsModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 3.0 / 2.5 (docs/RATIONAL_FPS.md): the three load-bearing rules —
 * no A/V drift on a 29.97 grid, retime keeps seconds, insertion goes
 * through seconds. Whole rates stay byte-identical.
 */
class RationalFpsTest {

    @Test
    fun ntsc_video_pts_and_audio_samples_share_one_clock_with_no_drift() {
        val r = FrameRate.NTSC_29_97
        // Frame i at exactly i * 1001 / 30000 s: 30000 frames = 1001 s, to the µs.
        assertEquals(1_001_000_000L, r.frameToUs(30_000L))
        // One hour of frames: the audio edge (48 kHz) lands on the video pts
        // (sample = pts * 48000 / 1e6) — the two legs never drift apart.
        for (i in longArrayOf(1, 29, 30, 1799, 107_892, 1_000_003)) {
            val pts = r.frameToUs(i)
            val sample = AudioPlan.sampleAt(i.toDouble(), 48_000, r)
            assertTrue("frame $i", kotlin.math.abs(sample - pts * 48_000.0 / 1_000_000.0) <= 1.0)
        }
        // The export plan carries the exact rate and maps a 29.97 source 1:1.
        val project = TimelineProject(
            output = TimelineOutput(width = 4, height = 4).withRate(r),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
            clips = listOf(TimelineClip("c", "v", "s", FrameRange(0.0, 3000.0), FrameRange(0.0, 3000.0))),
        )
        val plan = TimelineExportPlan.build(
            project,
            mapOf("s" to com.ritim.ritimcraw.data.MediaSource("s", "u", "f", com.ritim.ritimcraw.data.SourceKind.ENCODED, com.ritim.ritimcraw.data.Access.OK)),
            fpsMeasured = { 30000.0 / 1001.0 },
            frameCount = { 3000 },
        )
        assertEquals(r, plan.rate)
        assertEquals((0 until 3000).toList(), (plan.entries.single() as TimelineExportPlan.Entry.Clip).sourceFrames)
        // Whole rates: the old Int arithmetic, exactly.
        for (i in 0L..400L) assertEquals(i * 1_000_000L / 30, FrameRate(30).frameToUs(i))
    }

    @Test
    fun an_fps_change_retimes_keeping_seconds_and_is_one_edit() {
        val p = TimelineProject(
            output = TimelineOutput(fps = 30),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
            // 10 s .. 20 s at 30 fps
            clips = listOf(TimelineClip("c", "v", "s", FrameRange(30.0, 330.0), FrameRange(300.0, 600.0))),
        )
        val edit = TimelineSettingsModel.editFor(p, TimelineSettingsModel.Change.Rate(FrameRate.NTSC_29_97))
        assertEquals(TimelineEdit.RetimeTo(FrameRate.NTSC_29_97), edit)
        val out = edit!!.apply(p)
        assertEquals(FrameRate.NTSC_29_97, out.output.rate)
        val c = out.clips.single()
        val r = out.output.rate
        // Position and length in SECONDS kept to within one new frame.
        assertEquals(10.0, r.frameToSeconds(c.timelineRange.start), 1.0 / r.value)
        assertEquals(20.0, r.frameToSeconds(c.timelineRange.end), 1.0 / r.value)
        assertEquals(c.timelineRange.duration, c.sourceRange.duration, 0.0)
        // Undo returns the exact original.
        assertEquals(p, edit.inverse(p).apply(out))
    }

    @Test
    fun a_new_clip_length_goes_through_seconds() {
        // The WP 2.4 bug: a 300-frame 30 fps source in a 60 fps project is 10 s = 600 frames.
        assertEquals(600.0, TimelineGeometry.addDuration(300, 30.0, 0L, FrameRate(60)), 0.0)
        // Same rate: the frame count, unchanged.
        assertEquals(300.0, TimelineGeometry.addDuration(300, 30.0, 0L, FrameRate(30)), 0.0)
        // Unknown measured fps: derived from last - first pts (299 intervals over 9.966 s = 30 fps).
        assertEquals(240.0, TimelineGeometry.addDuration(300, null, 9_966_667L, FrameRate(24)), 0.0)
    }
}
