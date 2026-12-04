package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.AudioRetime
import com.ritim.ritimcraw.data.timeline.ClipTimeMap
import com.ritim.ritimcraw.data.timeline.FrameInterp
import com.ritim.ritimcraw.data.timeline.RampCurve
import com.ritim.ritimcraw.data.timeline.SpeedSegment
import com.ritim.ritimcraw.data.timeline.TimeMapMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.6 acceptance: the speed sheet's draft -> ClipTimeMap conversion. */
class SpeedSheetModelTest {

    @Test
    fun draft_converts_to_a_time_map_that_consumes_the_clip_source() {
        // Untouched (1x forward, default options) = no map: the clip stays bit-identical.
        assertNull(SpeedSheetModel.toTimeMap(SpeedSheetModel.Draft(), 120.0))

        // Constant 2x over 120 source frames: one 60-frame piece, options carried.
        val c = SpeedSheetModel.toTimeMap(
            SpeedSheetModel.Draft(speed = 2.0, reverse = true, blend = true, audio = AudioRetime.VARISPEED),
            120.0,
        )!!
        assertEquals(listOf(SpeedSegment.Constant(60.0, 2.0)), c.segments)
        assertTrue(c.reverse)
        assertEquals(FrameInterp.BLEND, c.frameInterp)
        assertEquals(AudioRetime.VARISPEED, c.audio)

        // Bullet ramp: 1->0.2 / hold 0.2 / 0.2->1 in 0.3 / 0.4 / 0.3 of the time, consuming exactly L.
        val bullet = SpeedSheetModel.Draft(
            tab = SpeedSheetModel.Tab.RAMP,
            segments = SpeedSheetModel.preset(SpeedSheetModel.RampPreset.BULLET),
        )
        val b = SpeedSheetModel.toTimeMap(bullet, 100.0)!!
        assertEquals(3, b.segments.size)
        val d = b.durationFrames
        assertEquals(0.3 * d, b.segments[0].durationFrames, 1e-9)
        assertEquals(SpeedSegment.Constant(0.4 * d, 0.2), b.segments[1])
        assertEquals(RampCurve.SMOOTH, (b.segments[2] as SpeedSegment.Ramp).curve)
        assertEquals(100.0, TimeMapMath.Table(b).totalConsumed, 1e-9)

        // A clip's existing map (with a freeze) re-opens and converts back to itself.
        val existing = ClipTimeMap(
            listOf(SpeedSegment.Constant(30.0, 1.0), SpeedSegment.Freeze(48.0), SpeedSegment.Constant(20.0, 1.0)),
        )
        val reopened = SpeedSheetModel.fromMap(existing, ripple = true)
        assertEquals(SpeedSheetModel.Tab.CONSTANT, reopened.tab)
        val back = SpeedSheetModel.toTimeMap(reopened.copy(tab = SpeedSheetModel.Tab.RAMP), 50.0)!!
        assertEquals(existing.segments, back.segments)

        // Preserve pitch outside 0.25x-4x warns (the audio falls back to mute); varispeed does not.
        assertTrue(SpeedSheetModel.pitchWarning(SpeedSheetModel.Draft(speed = 8.0), 80.0))
        assertFalse(SpeedSheetModel.pitchWarning(SpeedSheetModel.Draft(speed = 8.0, audio = AudioRetime.VARISPEED), 80.0))
    }
}
