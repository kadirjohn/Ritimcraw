package com.ritim.ritimcraw.ui.timeline.playback

import com.ritim.ritimcraw.engine.PtsTimeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.4: frame selection from the clock position on the plan's uniform grid. */
class TimelinePlaybackTest {

    private fun grid(frames: Int, fps: Int) = LongArray(frames) { i -> i.toLong() * 1_000_000L / fps }

    @Test
    fun frame_at_matches_the_linear_nearest_frame_rule_everywhere() {
        for (fps in listOf(24, 25, 30, 60)) {
            val p = grid(200, fps)
            var us = -5_000L
            while (us < p.last() + 50_000L) {
                assertEquals("fps $fps at $us", PtsTimeline.frameAt(p, us), TimelinePlayback.frameAt(p, us))
                us += 997L
            }
        }
    }

    @Test
    fun frame_at_ties_go_to_the_earlier_frame_and_clamps() {
        val p = longArrayOf(0L, 100L, 200L)
        assertEquals(0, TimelinePlayback.frameAt(p, 50L))
        assertEquals(1, TimelinePlayback.frameAt(p, 51L))
        assertEquals(0, TimelinePlayback.frameAt(p, -10L))
        assertEquals(2, TimelinePlayback.frameAt(p, 10_000L))
        assertEquals(-1, TimelinePlayback.frameAt(LongArray(0), 0L))
        assertEquals(0, TimelinePlayback.frameAt(longArrayOf(0L), 999L))
    }

    @Test
    fun the_end_is_the_last_frame() {
        val p = grid(10, 30)
        assertFalse(TimelinePlayback.reachedEnd(p, 8))
        assertTrue(TimelinePlayback.reachedEnd(p, 9))
        assertFalse(TimelinePlayback.reachedEnd(LongArray(0), 0))
    }

    @Test
    fun the_tick_waits_for_the_next_frame_within_bounds() {
        val p = grid(10, 30) // 33333 us apart
        assertEquals(33L, TimelinePlayback.delayMs(p, 0, 0L))
        assertEquals(1L, TimelinePlayback.delayMs(p, 0, 33_000L))
        assertEquals(1L, TimelinePlayback.delayMs(p, 0, 40_000L)) // already late
        assertEquals(TimelinePlayback.MAX_TICK_MS, TimelinePlayback.delayMs(grid(3, 1), 0, 0L))
        assertEquals(1L, TimelinePlayback.delayMs(p, 9, 0L))
    }
}
