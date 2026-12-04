package com.ritim.ritimcraw.ui.timeline.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.4: the audio focus / noisy / route event -> action table (docs/PREVIEW_AUDIO.md §6). */
class AudioFocusCoordinatorTest {

    private class FakePort(var grant: Boolean = true) : AudioFocusPort {
        var requests = 0
        var abandons = 0
        override fun request(): Boolean {
            requests++
            return grant
        }
        override fun abandon() {
            abandons++
        }
    }

    @Test
    fun play_requests_the_focus_once_and_a_denial_plays_silent() {
        val port = FakePort()
        val c = AudioFocusCoordinator(port)
        assertTrue(c.onPlayRequested())
        assertTrue(c.onPlayRequested())
        assertEquals(1, port.requests)
        val denied = AudioFocusCoordinator(FakePort(grant = false))
        assertFalse(denied.onPlayRequested())
    }

    @Test
    fun a_user_pause_gives_the_focus_back() {
        val port = FakePort()
        val c = AudioFocusCoordinator(port)
        c.onPlayRequested()
        c.onPlaybackStopped()
        assertEquals(1, port.abandons)
        c.onPlaybackStopped() // idempotent
        assertEquals(1, port.abandons)
    }

    @Test
    fun a_permanent_loss_stops_and_abandons() {
        val port = FakePort()
        val c = AudioFocusCoordinator(port)
        c.onPlayRequested()
        assertEquals(TransportAction.STOP, c.onEvent(AudioSystemEvent.FOCUS_LOST, playing = true))
        assertEquals(1, port.abandons)
        assertFalse(c.resumeOnGain)
        assertEquals(TransportAction.NONE, c.onEvent(AudioSystemEvent.FOCUS_LOST, playing = false))
    }

    @Test
    fun a_transient_loss_pauses_keeps_the_focus_and_the_gain_resumes() {
        val port = FakePort()
        val c = AudioFocusCoordinator(port)
        c.onPlayRequested()
        assertEquals(TransportAction.PAUSE, c.onEvent(AudioSystemEvent.FOCUS_LOST_TRANSIENT, playing = true))
        assertTrue(c.resumeOnGain)
        c.onPlaybackStopped() // the loop ends because of that pause: the focus stays requested
        assertEquals(0, port.abandons)
        assertEquals(TransportAction.RESUME, c.onEvent(AudioSystemEvent.FOCUS_GAINED, playing = false))
        assertFalse(c.resumeOnGain)
        // The resumed play finds the focus still held.
        assertTrue(c.onPlayRequested())
        assertEquals(1, port.requests)
    }

    @Test
    fun a_user_play_during_a_transient_loss_cancels_the_automatic_resume() {
        val c = AudioFocusCoordinator(FakePort())
        c.onPlayRequested()
        c.onEvent(AudioSystemEvent.FOCUS_LOST_TRANSIENT, playing = true)
        c.onPlayRequested()
        assertEquals(TransportAction.NONE, c.onEvent(AudioSystemEvent.FOCUS_GAINED, playing = true))
    }

    @Test
    fun a_transient_loss_while_paused_changes_nothing() {
        val c = AudioFocusCoordinator(FakePort())
        assertEquals(TransportAction.NONE, c.onEvent(AudioSystemEvent.FOCUS_LOST_TRANSIENT, playing = false))
        assertEquals(TransportAction.NONE, c.onEvent(AudioSystemEvent.FOCUS_GAINED, playing = false))
    }

    @Test
    fun ducking_is_left_to_the_system() {
        val c = AudioFocusCoordinator(FakePort())
        assertEquals(TransportAction.NONE, c.onEvent(AudioSystemEvent.FOCUS_LOST_TRANSIENT_CAN_DUCK, playing = true))
    }

    @Test
    fun unplugged_headphones_pause_without_an_automatic_resume() {
        val port = FakePort()
        val c = AudioFocusCoordinator(port)
        c.onPlayRequested()
        assertEquals(TransportAction.PAUSE, c.onEvent(AudioSystemEvent.BECOMING_NOISY, playing = true))
        assertEquals(1, port.abandons)
        assertEquals(TransportAction.NONE, c.onEvent(AudioSystemEvent.FOCUS_GAINED, playing = false))
        assertEquals(TransportAction.NONE, c.onEvent(AudioSystemEvent.BECOMING_NOISY, playing = false))
    }

    @Test
    fun a_route_change_rebuilds_the_sink_whatever_the_state() {
        val c = AudioFocusCoordinator(FakePort())
        assertEquals(TransportAction.REBUILD_SINK, c.onEvent(AudioSystemEvent.OUTPUT_ROUTE_CHANGED, playing = true))
        assertEquals(TransportAction.REBUILD_SINK, c.onEvent(AudioSystemEvent.OUTPUT_ROUTE_CHANGED, playing = false))
    }

    @Test
    fun release_abandons_even_after_a_transient_pause() {
        val port = FakePort()
        val c = AudioFocusCoordinator(port)
        c.onPlayRequested()
        c.onEvent(AudioSystemEvent.FOCUS_LOST_TRANSIENT, playing = true)
        c.release()
        assertEquals(1, port.abandons)
        assertFalse(c.resumeOnGain)
    }
}
