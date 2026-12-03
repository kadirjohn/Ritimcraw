package com.ritim.ritimcraw.data.timeline

import org.junit.Assert.assertEquals
import org.junit.Test

/** WP 4.2: speed change + ripple (with the pair's audio), and split of a retimed clip. */
class RetimeEditTest {

    private fun clip(id: String, track: String, start: Double, len: Double, src: Double = 0.0, audio: String? = null) =
        TimelineClip(
            id = id, trackId = track, sourceId = "s-$id",
            sourceRange = FrameRange(src, src + len), timelineRange = FrameRange(start, start + len),
            linkedAudioId = audio,
            kind = if (track == "t1") ClipKind.AUDIO else ClipKind.VIDEO,
        )

    @Test
    fun speed_change_ripples_and_audio_follows() {
        val p0 = TimelineProject(
            clips = listOf(
                clip("a", "t0", 0.0, 100.0, src = 10.0, audio = "aa"), clip("aa", "t1", 0.0, 100.0, src = 10.0),
                clip("b", "t0", 100.0, 50.0, audio = "ba"), clip("ba", "t1", 100.0, 50.0),
            ),
        )
        val h = TimelineHistory(p0)
        // Main video track: ripple on by default. 2x halves the duration, keeps the source.
        val edit = TimelineEdit.SetClipTimeMap.withDefaultRipple(p0, "aa", ClipTimeMap.constant(1.0, 2.0))
        assertEquals(true, edit.ripple)
        val p1 = h.apply(edit)
        for (id in listOf("a", "aa")) {
            val c = p1.clip(id)!!
            assertEquals(FrameRange(0.0, 50.0), c.timelineRange)
            assertEquals(FrameRange(10.0, 110.0), c.sourceRange)
            assertEquals(ClipTimeMap.constant(50.0, 2.0), ClipTimeMapWire.decode(c.timeMap))
        }
        assertEquals(FrameRange(50.0, 100.0), p1.clip("b")!!.timelineRange)
        assertEquals(FrameRange(50.0, 100.0), p1.clip("ba")!!.timelineRange)
        assertEquals(p0, h.undo())

        // No ripple: 0.5x would need 200 frames; clamped to the 100-frame gap, it consumes 50.
        val p2 = TimelineEdit.SetClipTimeMap("a", ClipTimeMap.constant(1.0, 0.5), ripple = false).apply(p0)
        assertEquals(FrameRange(0.0, 100.0), p2.clip("a")!!.timelineRange)
        assertEquals(FrameRange(10.0, 60.0), p2.clip("a")!!.sourceRange)
        assertEquals(FrameRange(100.0, 150.0), p2.clip("b")!!.timelineRange)

        // Freeze 2 s (60 frames at 30 fps) at local frame 10: +60, the rest ripples, frame 10 is held.
        val p3 = TimelineEdit.FreezeFrameAt.withDefaultHold(p0, "a", 10.0).apply(p0)
        assertEquals(FrameRange(0.0, 160.0), p3.clip("a")!!.timelineRange)
        assertEquals(FrameRange(160.0, 210.0), p3.clip("b")!!.timelineRange)
        val frames = ClipTimeSampler.forClip(p3.clip("a")!!, SourceGridMap(30.0, 30.0, 1000))!!.nearestFrames(0, 160)
        assertEquals((10..20).toList() + List(60) { 20 } + (21..109).toList(), frames.toList())
    }

    @Test
    fun split_pieces_concatenate_to_the_unsplit_frames() {
        val shape = listOf(
            SpeedSegment.Constant(20.0, 0.5),
            SpeedSegment.Ramp(30.0, 0.5, 3.2, RampCurve.SMOOTH),
            SpeedSegment.Freeze(5.0),
            SpeedSegment.Ramp(25.0, 3.0, 1.0, RampCurve.LINEAR),
            SpeedSegment.Constant(1000.0, 1.5),
        )
        for (reverse in listOf(false, true)) {
            for (grid in listOf(SourceGridMap(30.0, 30.0, 10_000), SourceGridMap(24.0, 30.0, 10_000))) {
                val plain = TimelineProject(clips = listOf(clip("v", "t0", 40.0, 120.0, src = 10.0)))
                val retimed = TimelineEdit.SetClipTimeMap("v", ClipTimeMap(shape, reverse = reverse), ripple = true).apply(plain)
                val whole = retimed.clip("v")!!
                assertEquals(FrameRange(40.0, 123.0), whole.timelineRange) // 83 frames consume all 120
                assertEquals(FrameRange(10.0, 130.0), whole.sourceRange)
                val all = ClipTimeSampler.forClip(whole, grid)!!.nearestFrames(0, 83).toList()
                for (at in listOf(7, 33, 52, 70, 82)) {
                    val split = TimelineOps.split(retimed, "v", 40.0 + at, "r")!!
                    val l = split.clip("v")!!
                    val r = split.clip("r")!!
                    val lf = ClipTimeSampler.forClip(l, grid)!!.nearestFrames(0, at)
                    val rf = ClipTimeSampler.forClip(r, grid)!!.nearestFrames(0, 83 - at)
                    assertEquals("reverse=$reverse at=$at", all, lf.toList() + rf.toList())
                }
            }
        }
    }
}
