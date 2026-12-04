package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.fixtures.ProjectFixtures
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** WP 4.1: the time-map golden table (+ its path through both plans) and the no-drift check. */
class TimeMapMathTest {

    private fun near(map: ClipTimeMap, d: Int) = TimeMapMath.nearestFrames(map, d)

    @Test
    fun nearest_frames_golden_table_and_both_plans() {
        // Centre sampling (D5): pos = s(k + 0.5) - 0.5; reverse pos = L - s(k + 0.5) - 0.5.
        assertArrayEquals(intArrayOf(0, 1, 2, 3, 4, 5, 6, 7), near(ClipTimeMap.constant(8.0, 1.0), 8))
        assertArrayEquals(intArrayOf(1, 3, 5, 7), near(ClipTimeMap.constant(4.0, 2.0), 4))
        assertArrayEquals(intArrayOf(0, 0, 1, 1, 2, 2, 3, 3), near(ClipTimeMap.constant(8.0, 0.5), 8))
        val ramp = ClipTimeMap(listOf(SpeedSegment.Ramp(4.0, 1.0, 3.0, RampCurve.LINEAR)))
        assertArrayEquals(intArrayOf(0, 2, 4, 6), near(ramp, 4))
        val freeze = ClipTimeMap(listOf(SpeedSegment.Constant(2.0, 1.0), SpeedSegment.Freeze(3.0)))
        assertArrayEquals(intArrayOf(0, 1, 1, 1, 1), near(freeze, 5))
        assertArrayEquals(intArrayOf(4, 3, 2, 1, 0), near(ClipTimeMap.constant(5.0, 1.0, reverse = true), 5))
        assertArrayEquals(intArrayOf(5, 3, 1), near(ClipTimeMap.constant(3.0, 2.0, reverse = true), 3))
        // Smooth ramp 1 -> 3 consumes the same as linear (mean speed 2); the inverse finds t back; a freeze answers its start.
        val smooth = TimeMapMath.Table(ClipTimeMap(listOf(SpeedSegment.Ramp(4.0, 1.0, 3.0, RampCurve.SMOOTH))))
        assertEquals(8.0, smooth.s(4.0), 1e-12)
        assertEquals(2.7, smooth.timeAt(smooth.s(2.7)), 1e-9)
        assertEquals(2.0, TimeMapMath.Table(freeze).timeAt(2.0), 1e-9)

        // Both plans: speedBase (2x from source frame 60) shows source 61, 63, ... on the LEGACY path.
        val sources = mapOf("src-s" to MediaSource(id = "src-s", uri = "content://x/s", fingerprint = "fp", kind = SourceKind.MCRAW, access = Access.OK))
        val project = ProjectFixtures.speedBase()
        assertEquals(RenderPath.LEGACY, RenderPathSelector.select(project))
        val export = TimelineExportPlan.build(project, sources, { 30.0 }, { 1000 })
        val clip = export.entries.single() as TimelineExportPlan.Entry.Clip
        assertEquals(List(120) { 61 + 2 * it }, clip.sourceFrames)
        val render = TimelineRenderPlan.build(project, TimelineSourceFacts(sources, { 30.0 }, { 1000 }))
        val layer = render.runs.single().layers.single() as LayerTrack.Clip
        assertEquals(clip.sourceFrames, (layer.samples as FrameSamples.Nearest).frames.toList())

        // A 1x map at a 24 fps source in a 30 fps project = the plain mapping, frame for frame.
        val plain = ProjectFixtures.singleClip()
        val oneX = plain.copy(clips = plain.clips.map { it.copy(timeMap = ClipTimeMapWire.encode(ClipTimeMap.constant(150.0, 1.0))) })
        val src1 = mapOf("src-c1" to MediaSource(id = "src-c1", uri = "content://x/c1", fingerprint = "fp", kind = SourceKind.MCRAW, access = Access.OK))
        assertEquals(
            TimelineExportPlan.build(plain, src1, { 24.0 }, { 500 }).entries,
            TimelineExportPlan.build(oneX, src1, { 24.0 }, { 500 }).entries,
        )

        // Frame blend is layered-only.
        val blend = ProjectFixtures.speedBase(ClipTimeMap(listOf(SpeedSegment.Constant(120.0, 0.5)), frameInterp = FrameInterp.BLEND))
        assertEquals(RenderPath.LAYERED, RenderPathSelector.select(blend))
    }

    @Test
    fun one_hour_clip_does_not_drift() {
        // 23.976: 3600 one-second constant 2x segments (fractional frame lengths), 1 hour of output.
        val ntsc = FrameRate.NTSC_23_976.value
        val d1 = (3600 * ntsc).toInt()
        val nearNtsc = TimeMapMath.nearestFrames(ClipTimeMap(List(3600) { SpeedSegment.Constant(ntsc, 2.0) }), d1)
        assertEquals(2 * (d1 - 1) + 1, nearNtsc.last())

        // The same through the source grid: a 23.976 source in a 23.976 project, from source frame 10.
        val map = ClipTimeMap(List(3600) { SpeedSegment.Constant(ntsc, 2.0) })
        val sampler = ClipTimeSampler(map, d1.toDouble(), 10.0, SourceGridMap(ntsc, ntsc, 400_000))
        assertEquals(10 + 2 * (d1 - 1) + 1, sampler.nearest(d1 - 1))

        // 30 fps: alternating 1 s at 2x and 1 s at 0.5x (75 frames per 60): L = 135000, last = L - 1.
        val alt = ClipTimeMap(List(3600) { SpeedSegment.Constant(30.0, if (it % 2 == 0) 2.0 else 0.5) })
        assertEquals(135_000.0, TimeMapMath.consumed(alt, 108_000.0), 1e-6)
        assertEquals(134_999, TimeMapMath.nearestFrames(alt, 108_000).last())
    }
}
