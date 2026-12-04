package com.ritim.ritimcraw.ui.timeline.playback

import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.4: the playback clock contract — audio clock, fallbacks, generations, monotonicity. */
class TransportClockTest {

    private class FakeTime(var nanos: Long = 1_000_000_000L) {
        fun advanceMs(ms: Long) {
            nanos += ms * 1_000_000L
        }
    }

    /** A sink whose clock readings the test sets directly. */
    private class FakeSinkClock : SinkClockSource {
        var ts: Pair<Long, Long>? = null // frame, nanos
        var head = 0L
        var throwOnRead = false
        override fun readTimestamp(out: SinkTimestamp): Boolean {
            if (throwOnRead) throw IllegalStateException("released")
            val t = ts ?: return false
            out.framePosition = t.first
            out.nanoTime = t.second
            return true
        }
        override fun headPositionFrames(): Long = head
    }

    private val rate = 48_000

    private fun epoch(
        clock: TransportClock,
        time: FakeTime,
        sink: FakeSinkClock,
        originSample: Long,
        base: Long = 0L,
        written: Long = 48_000L * 60,
    ) = AudioEpoch(clock.generation, originSample, base, time.nanos, rate, sink, AtomicLong(written))

    // ---- monotonic clock ----

    @Test
    fun monotonic_clock_runs_from_its_anchor_and_freezes_on_pause() {
        val t = FakeTime()
        val c = MonotonicPlaybackClock { t.nanos }
        c.seek(2_000_000L)
        assertEquals(2_000_000L, c.positionUs())
        c.start()
        t.advanceMs(250)
        assertEquals(2_250_000L, c.positionUs())
        c.pause()
        t.advanceMs(1000)
        assertEquals(2_250_000L, c.positionUs())
        c.start()
        t.advanceMs(10)
        assertEquals(2_260_000L, c.positionUs())
        c.seek(0L) // running seek: continues from the new place
        t.advanceMs(5)
        assertEquals(5_000L, c.positionUs())
    }

    // ---- pending ----

    @Test
    fun a_start_holds_its_position_until_the_audio_plays() {
        val t = FakeTime()
        val c = TransportClock({ t.nanos })
        c.seek(1_000_000L)
        c.start()
        assertEquals(TransportClock.Mode.PENDING, c.mode)
        t.advanceMs(200)
        assertEquals(1_000_000L, c.positionUs())
    }

    @Test
    fun a_start_whose_audio_never_comes_runs_on_the_wall_clock_after_the_grace() {
        val t = FakeTime()
        val c = TransportClock({ t.nanos }, graceNanos = 500_000_000L)
        c.start()
        t.advanceMs(500)
        assertEquals(0L, c.positionUs())
        t.advanceMs(100)
        assertEquals(100_000L, c.positionUs())
    }

    // ---- audio ----

    @Test
    fun the_audio_clock_extrapolates_the_latest_timestamp_from_the_origin_sample() {
        val t = FakeTime()
        val c = TransportClock({ t.nanos })
        val sink = FakeSinkClock()
        c.seek(2_000_000L)
        c.start()
        c.onEpochStarted(epoch(c, t, sink, originSample = 96_000L))
        assertEquals(TransportClock.Mode.AUDIO, c.mode)
        t.advanceMs(100)
        // 4800 frames presented 100 ms after start, read 20 ms later -> 4800 + 960.
        sink.ts = 4_800L to t.nanos
        t.advanceMs(20)
        assertEquals(2_000_000L + 120_000L, c.positionUs())
    }

    @Test
    fun the_audio_clock_follows_the_device_not_the_wall_clock() {
        // The device presents 0.5 % slow: after 10 s of wall time only 9.95 s of audio played.
        val t = FakeTime()
        val c = TransportClock({ t.nanos })
        val sink = FakeSinkClock()
        c.start()
        c.onEpochStarted(epoch(c, t, sink, originSample = 0L))
        t.advanceMs(10_000)
        sink.ts = (48_000L * 995 / 100) to t.nanos
        assertEquals(9_950_000L, c.positionUs())
    }

    @Test
    fun a_stale_timestamp_from_before_the_start_never_jumps_the_picture() {
        val t = FakeTime()
        val c = TransportClock({ t.nanos })
        val sink = FakeSinkClock()
        sink.ts = 480_000L to (t.nanos - 1) // presented 10 s worth before this start
        c.start()
        c.onEpochStarted(epoch(c, t, sink, originSample = 0L, base = 0L))
        t.advanceMs(50)
        // No fresh timestamp, the head has not moved: hold at the origin.
        assertEquals(0L, c.positionUs())
        sink.head = 1_200L // head fallback: 25 ms consumed
        assertEquals(25_000L, c.positionUs())
    }

    @Test
    fun positions_are_relative_to_the_post_flush_base_frames() {
        val t = FakeTime()
        val c = TransportClock({ t.nanos })
        val sink = FakeSinkClock()
        c.start()
        // The platform did not reset its counter on flush: 1 000 000 frames already counted.
        c.onEpochStarted(epoch(c, t, sink, originSample = 48_000L, base = 1_000_000L))
        t.advanceMs(10)
        sink.ts = 1_000_480L to t.nanos
        assertEquals(1_000_000L + 10_000L, c.positionUs())
    }

    @Test
    fun the_audio_clock_never_runs_past_the_frames_written() {
        val t = FakeTime()
        val c = TransportClock({ t.nanos })
        val sink = FakeSinkClock()
        c.start()
        val e = epoch(c, t, sink, originSample = 0L, written = 4_800L)
        c.onEpochStarted(e)
        t.advanceMs(500) // an underrun: the timestamp extrapolates to 500 ms, only 100 ms exists
        sink.ts = 0L to (t.nanos - 500_000_000L)
        assertEquals(100_000L, c.positionUs())
        e.writtenFrames.set(48_000L)
        assertEquals(500_000L, c.positionUs())
    }

    @Test
    fun the_position_never_decreases_when_timestamps_replace_the_head_estimate() {
        val t = FakeTime()
        val c = TransportClock({ t.nanos })
        val sink = FakeSinkClock()
        c.start()
        c.onEpochStarted(epoch(c, t, sink, originSample = 0L))
        t.advanceMs(100)
        sink.head = 4_800L + 2_400L // the head runs ahead by the output latency (50 ms)
        assertEquals(150_000L, c.positionUs())
        sink.ts = 4_800L to t.nanos // the first real timestamp: 100 ms
        assertEquals(150_000L, c.positionUs()) // holds, never steps back
        t.advanceMs(60)
        assertEquals(160_000L, c.positionUs())
    }

    @Test
    fun a_sink_that_throws_reads_as_no_progress() {
        val t = FakeTime()
        val c = TransportClock({ t.nanos })
        val sink = FakeSinkClock().apply { throwOnRead = true }
        c.seek(40_000L)
        c.start()
        c.onEpochStarted(epoch(c, t, sink, originSample = 1_920L))
        t.advanceMs(30)
        assertEquals(40_000L, c.positionUs())
    }

    // ---- generations ----

    @Test
    fun an_epoch_of_an_older_start_is_ignored() {
        val t = FakeTime()
        val c = TransportClock({ t.nanos })
        val sink = FakeSinkClock()
        c.start()
        val old = epoch(c, t, sink, originSample = 0L)
        c.seek(5_000_000L) // a new generation while running
        c.onEpochStarted(old) // the feeder's late answer to the first start
        assertEquals(TransportClock.Mode.PENDING, c.mode)
        sink.ts = 48_000L to t.nanos
        assertEquals(5_000_000L, c.positionUs())
    }

    @Test
    fun an_unavailable_report_runs_the_wall_clock_from_the_report() {
        val t = FakeTime()
        val c = TransportClock({ t.nanos })
        c.seek(3_000_000L)
        c.start()
        t.advanceMs(40) // the feeder needed 40 ms to learn there is no audio
        c.onAudioUnavailable(c.generation, t.nanos)
        assertEquals(TransportClock.Mode.MONOTONIC, c.mode)
        assertEquals(3_000_000L, c.positionUs())
        t.advanceMs(100)
        assertEquals(3_100_000L, c.positionUs())
    }

    @Test
    fun a_stall_after_audio_continues_from_where_the_picture_is() {
        val t = FakeTime()
        val c = TransportClock({ t.nanos })
        val sink = FakeSinkClock()
        c.start()
        c.onEpochStarted(epoch(c, t, sink, originSample = 0L))
        t.advanceMs(1000)
        sink.ts = 48_000L to t.nanos
        assertEquals(1_000_000L, c.positionUs())
        c.onAudioUnavailable(c.generation, t.nanos)
        assertEquals(1_000_000L, c.positionUs())
        t.advanceMs(250)
        assertEquals(1_250_000L, c.positionUs())
    }

    @Test
    fun an_unavailable_report_for_an_older_start_is_ignored() {
        val t = FakeTime()
        val c = TransportClock({ t.nanos })
        c.start()
        val oldGen = c.generation
        c.seek(0L)
        c.onAudioUnavailable(oldGen, t.nanos)
        assertEquals(TransportClock.Mode.PENDING, c.mode)
    }

    // ---- pause / seek ----

    @Test
    fun pause_freezes_the_audio_position_and_a_restart_is_a_new_generation() {
        val t = FakeTime()
        val c = TransportClock({ t.nanos })
        val sink = FakeSinkClock()
        c.start()
        val g1 = c.generation
        c.onEpochStarted(epoch(c, t, sink, originSample = 0L))
        t.advanceMs(500)
        sink.ts = 24_000L to t.nanos
        c.pause()
        assertFalse(c.isRunning)
        assertEquals(TransportClock.Mode.PAUSED, c.mode)
        t.advanceMs(5_000)
        assertEquals(500_000L, c.positionUs())
        c.start()
        assertTrue(c.generation > g1)
        assertEquals(TransportClock.Mode.PENDING, c.mode)
        assertEquals(500_000L, c.positionUs())
    }

    @Test
    fun a_paused_seek_moves_the_position_without_running() {
        val c = TransportClock({ 0L })
        c.seek(7_000_000L)
        assertEquals(7_000_000L, c.positionUs())
        assertFalse(c.isRunning)
    }

    // ---- math ----

    @Test
    fun clock_math_rejects_stale_timestamps_and_rounds_down() {
        val e = AudioEpoch(1, 0L, 100L, 1_000L, 48_000, FakeSinkClock(), AtomicLong(0))
        assertEquals(-1L, AudioClockMath.framesFromTimestamp(e, 200L, 999L, 2_000L))
        assertEquals(-1L, AudioClockMath.framesFromTimestamp(e, 99L, 1_000L, 2_000L))
        // 1 ms later at 48 kHz = 48 frames.
        assertEquals(148L, AudioClockMath.framesFromTimestamp(e, 200L, 1_000L, 1_001_000L))
        assertEquals(-1L, AudioClockMath.framesFromHead(e, 100L))
        assertEquals(5L, AudioClockMath.framesFromHead(e, 105L))
        // 1024 frames from sample 0 = 21333 us (floor, from the index).
        assertEquals(21_333L, AudioClockMath.positionUs(e, 1_024L, 10_000L))
        assertEquals(PcmTimeCheck.ptsUs(500L), AudioClockMath.positionUs(e, 1_024L, 500L))
    }

    private object PcmTimeCheck {
        fun ptsUs(frames: Long) = com.ritim.ritimcraw.data.timeline.PcmTime.ptsUs(frames, 48_000)
    }
}
