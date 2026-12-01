package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.ui.timeline.PreviewRequestPolicy.Decision
import com.ritim.ritimcraw.ui.timeline.PreviewRequestPolicy.Target
import com.ritim.ritimcraw.ui.timeline.PreviewRequestPolicy.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BUG-TL1: the pure latest-wins / drag->settle decision layer. Fake clock, no coroutines. */
class PreviewRequestPolicyTest {

    private val q = PreviewRequestPolicy.SETTLE_QUIET_MS
    private fun t(frame: Int, src: String = "a") = Target(src, frame)

    @Test
    fun isolated_request_renders_straight_at_settle_tier() {
        val p = PreviewRequestPolicy()
        p.request(t(10), 1000)
        assertEquals(Decision.Render(t(10), Tier.SETTLE), p.next(1000))
    }

    @Test
    fun fifty_rapid_requests_only_ever_ask_for_the_newest_frame() {
        val p = PreviewRequestPolicy()
        var now = 0L
        p.request(t(0), now)
        // First render starts (settle, isolated) ...
        assertEquals(Decision.Render(t(0), Tier.SETTLE), p.next(now))
        // ... and while it runs 50 scrub frames arrive 16 ms apart.
        for (f in 1..50) { now += 16; p.request(t(f), now) }
        val d = p.next(now)
        // Only the newest is ever rendered, at the cheap tier. 1..49 are skipped.
        assertEquals(Decision.Render(t(50), Tier.DRAG), d)
    }

    @Test
    fun burst_settles_exactly_once_when_it_goes_quiet() {
        val p = PreviewRequestPolicy()
        p.request(t(0), 0); p.request(t(1), 16)           // burst
        val drag = p.next(16) as Decision.Render
        assertEquals(Tier.DRAG, drag.tier)
        p.onRendered(drag.target, drag.tier, ok = true, published = p.shouldPublish(drag.target, drag.tier))
        // Not quiet yet: wait the remainder, never a second render.
        assertEquals(Decision.WaitMs(q - 10), p.next(26))
        // Quiet: ONE settle on the same frame.
        val settle = p.next(16 + q) as Decision.Render
        assertEquals(Render(t(1), Tier.SETTLE), settle.let { Render(it.target, it.tier) })
        p.onRendered(settle.target, settle.tier, ok = true, published = true)
        assertEquals(Decision.Idle, p.next(16 + q + 1))
        assertEquals(Decision.Idle, p.next(5000))
    }

    private data class Render(val t: Target, val tier: Tier)

    @Test
    fun same_frame_requested_again_after_settle_does_not_render() {
        val p = PreviewRequestPolicy()
        p.request(t(7), 0)
        p.onRendered(t(7), Tier.SETTLE, ok = true, published = true)
        p.request(t(7), 500)
        assertEquals(Decision.Idle, p.next(500))
    }

    @Test
    fun stale_settle_is_dropped_but_stale_drag_is_painted_for_live_feedback() {
        val p = PreviewRequestPolicy()
        p.request(t(0), 0); p.request(t(1), 10)
        p.request(t(5), 20)
        assertFalse(p.shouldPublish(t(1), Tier.SETTLE))
        assertTrue(p.shouldPublish(t(1), Tier.DRAG))
        assertTrue(p.shouldPublish(t(5), Tier.SETTLE))
    }

    @Test
    fun foreign_source_and_gap_results_are_never_painted() {
        val p = PreviewRequestPolicy()
        p.request(t(3, "b"), 0)
        assertFalse(p.shouldPublish(t(3, "a"), Tier.DRAG))
        p.request(null, 10)
        assertFalse(p.shouldPublish(t(3, "b"), Tier.DRAG))
        assertEquals(Decision.Idle, p.next(10))
    }

    @Test
    fun hold_drops_inflight_results_and_forgets_the_shown_frame() {
        val p = PreviewRequestPolicy()
        p.request(t(9), 0)
        p.onRendered(t(9), Tier.SETTLE, ok = true, published = true)
        p.hold()
        assertFalse(p.shouldPublish(t(9), Tier.DRAG))
        assertEquals(Decision.Idle, p.next(1000))
        // Playback painted other frames meanwhile: the same frame renders again on resume.
        p.request(t(9), 2000)
        assertEquals(Decision.Render(t(9), Tier.SETTLE), p.next(2000))
    }

    @Test
    fun a_failed_render_does_not_spin_until_the_target_changes() {
        val p = PreviewRequestPolicy()
        p.request(t(2), 0)
        p.onRendered(t(2), Tier.SETTLE, ok = false, published = false)
        assertEquals(Decision.Idle, p.next(1))
        p.request(t(3), 1000)
        assertEquals(Decision.Render(t(3), Tier.SETTLE), p.next(1000))
    }

    @Test
    fun a_slow_burst_gap_over_the_quiet_window_is_not_a_burst() {
        val p = PreviewRequestPolicy()
        p.request(t(0), 0)
        p.request(t(1), q + 1)
        assertEquals(Decision.Render(t(1), Tier.SETTLE), p.next(q + 1))
    }
}
