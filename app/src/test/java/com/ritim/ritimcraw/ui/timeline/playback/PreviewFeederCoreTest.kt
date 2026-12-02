package com.ritim.ritimcraw.ui.timeline.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.4: the feeder state machine — priming, block order, seek/pause/stop, end, failures. */
class PreviewFeederCoreTest {

    private class FakeSink(override val bufferFrames: Int) : PreviewPcmSink {
        val samples = ArrayList<Float>() // the L channel of every accepted frame, in order
        var queued = 0
        var head = 0L
        var playing = false
        var flushes = 0
        var pauses = 0
        var released = 0
        var failWrites = false
        var underruns = 0
        var resetHeadOnFlush = false

        override fun write(interleaved: FloatArray, offsetFrames: Int, frames: Int): Int {
            if (failWrites) return -1
            val n = minOf(frames, bufferFrames - queued)
            for (i in 0 until n) samples.add(interleaved[(offsetFrames + i) * 2])
            queued += n
            return n
        }
        override fun play() {
            playing = true
        }
        override fun pause() {
            playing = false
            pauses++
        }
        override fun flush() {
            flushes++
            queued = 0
            if (resetHeadOnFlush) head = 0
        }
        override fun release() {
            released++
        }
        override fun underrunCount(): Int = underruns
        override fun readTimestamp(out: SinkTimestamp): Boolean = false
        override fun headPositionFrames(): Long = head

        /** The device presents [n] queued frames. */
        fun consume(n: Int) {
            val k = minOf(n, queued)
            queued -= k
            head += k
        }
    }

    /** Sample index k renders L = k, R = -k (exact in float for these sizes). */
    private class FakeMix(override val endSample: Long, override val hasAudio: Boolean = true) : PreviewMixSource {
        override val mixRateHz = 48_000
        val renders = ArrayList<Pair<Long, Int>>()
        var resets = 0
        override fun reset() {
            resets++
        }
        override fun render(startSample: Long, frames: Int, out: FloatArray) {
            renders.add(startSample to frames)
            for (i in 0 until frames) {
                out[i * 2] = (startSample + i).toFloat()
                out[i * 2 + 1] = -(startSample + i).toFloat()
            }
        }
    }

    private class RecordingClock : ClockLink {
        val epochs = ArrayList<AudioEpoch>()
        val unavailable = ArrayList<Int>()
        override fun onEpochStarted(epoch: AudioEpoch) {
            epochs.add(epoch)
        }
        override fun onAudioUnavailable(generation: Int, nowNanos: Long) {
            unavailable.add(generation)
        }
    }

    private var now = 0L
    private val logs = ArrayList<String>()

    private fun core(sinks: MutableList<FakeSink>, bufferFrames: Int = 2_000, clock: ClockLink = RecordingClock(), deviceOk: Boolean = true) =
        PreviewFeederCore(
            newSink = { if (deviceOk) FakeSink(bufferFrames).also { sinks.add(it) } else null },
            clock = clock,
            nanoTime = { now },
            log = { logs.add(it) },
            blockFrames = 512,
            stallNanos = 750_000_000L,
        )

    private fun assertContiguous(samples: List<Float>, from: Long) {
        for (i in samples.indices) assertEquals("frame $i", (from + i).toFloat(), samples[i], 0f)
    }

    @Test
    fun a_start_primes_the_whole_buffer_then_plays_and_publishes_the_epoch() {
        val sinks = ArrayList<FakeSink>()
        val clock = RecordingClock()
        val c = core(sinks, clock = clock)
        c.mix = FakeMix(endSample = 48_000L * 10)
        c.start(generation = 7, fromUs = 1_000_000L)
        assertEquals(PreviewFeederCore.State.PRIMING, c.state)
        val wait = c.step()
        val s = sinks.single()
        assertEquals(2_000, s.samples.size)
        assertContiguous(s.samples, 48_000L)
        assertTrue(s.playing)
        assertEquals(PreviewFeederCore.State.PLAYING, c.state)
        val e = clock.epochs.single()
        assertEquals(7, e.generation)
        assertEquals(48_000L, e.originSample)
        assertEquals(2_000L, e.writtenFrames.get())
        assertEquals(PreviewFeederCore.FULL_WAIT_MS, wait)
        // the play() came AFTER the buffer was primed (flush + pause first)
        assertEquals(1, s.flushes)
    }

    @Test
    fun blocks_stay_contiguous_across_partial_writes_and_top_ups() {
        val sinks = ArrayList<FakeSink>()
        val c = core(sinks, bufferFrames = 1_300)
        val mix = FakeMix(endSample = 48_000L * 10)
        c.mix = mix
        c.start(1, 0L)
        c.step()
        val s = sinks.single()
        repeat(20) {
            s.consume(333)
            now += 7_000_000L
            c.step()
        }
        assertContiguous(s.samples, 0L)
        assertEquals(1_300 + 20 * 333, s.samples.size)
        // Every render starts where the previous one ended: nothing rendered twice.
        for (i in 1 until mix.renders.size) {
            assertEquals(mix.renders[i - 1].first + mix.renders[i - 1].second, mix.renders[i].first)
        }
    }

    @Test
    fun a_seek_flushes_resets_the_mixer_and_restarts_at_the_new_sample() {
        val sinks = ArrayList<FakeSink>()
        val clock = RecordingClock()
        val c = core(sinks, clock = clock)
        val mix = FakeMix(endSample = 48_000L * 60)
        c.mix = mix
        c.start(1, 0L)
        c.step()
        val s = sinks.single()
        s.consume(1_000)
        c.start(2, 30_000_000L) // seek to 30 s
        assertEquals(2, s.flushes)
        assertEquals(2, mix.resets) // limiter re-primed on every start
        val before = s.samples.size
        c.step()
        assertContiguous(s.samples.subList(before, s.samples.size), 48_000L * 30)
        assertEquals(listOf(1, 2), clock.epochs.map { it.generation })
        assertEquals(48_000L * 30, clock.epochs[1].originSample)
        assertEquals(1, sinks.size) // the same device
    }

    @Test
    fun a_start_position_between_samples_rounds_up_to_the_next_sample() {
        val sinks = ArrayList<FakeSink>()
        val clock = RecordingClock()
        val c = core(sinks, clock = clock)
        c.mix = FakeMix(endSample = 48_000L)
        c.start(1, 33_333L) // frame 1 of a 30 fps grid
        c.step()
        assertEquals(1_600L, clock.epochs.single().originSample) // 33333 us * 48 kHz = 1599.98 -> 1600
    }

    @Test
    fun pause_stops_the_sink_and_feeds_nothing() {
        val sinks = ArrayList<FakeSink>()
        val c = core(sinks)
        c.mix = FakeMix(endSample = 48_000L * 10)
        c.start(1, 0L)
        c.step()
        val s = sinks.single()
        c.pause()
        assertFalse(s.playing)
        assertEquals(PreviewFeederCore.State.PAUSED, c.state)
        s.consume(500)
        val n = s.samples.size
        assertEquals(PreviewFeederCore.IDLE_WAIT_MS, c.step())
        assertEquals(n, s.samples.size)
    }

    @Test
    fun stop_pauses_and_drops_the_queued_tail() {
        val sinks = ArrayList<FakeSink>()
        val c = core(sinks)
        c.mix = FakeMix(endSample = 48_000L * 10)
        c.start(1, 0L)
        c.step()
        val s = sinks.single()
        c.stop()
        assertFalse(s.playing)
        assertEquals(0, s.queued)
        assertEquals(PreviewFeederCore.State.IDLE, c.state)
    }

    @Test
    fun the_movies_end_is_never_overrun_and_a_short_tail_still_plays() {
        val sinks = ArrayList<FakeSink>()
        val clock = RecordingClock()
        val c = core(sinks, bufferFrames = 4_000, clock = clock)
        c.mix = FakeMix(endSample = 1_000L)
        c.start(1, 0L)
        val wait = c.step()
        val s = sinks.single()
        assertEquals(1_000, s.samples.size) // the buffer is not full, but the movie ended
        assertTrue(s.playing)
        assertEquals(1, clock.epochs.size)
        assertEquals(PreviewFeederCore.END_WAIT_MS, wait)
        s.consume(1_000)
        now += 2_000_000_000L
        c.step() // drained: the head stops because everything was presented — not a stall
        assertEquals(PreviewFeederCore.State.PLAYING, c.state)
        assertEquals(0, s.released)
    }

    @Test
    fun a_silent_project_opens_no_device_and_runs_the_wall_clock() {
        val sinks = ArrayList<FakeSink>()
        val clock = RecordingClock()
        val c = core(sinks, clock = clock)
        c.mix = FakeMix(endSample = 48_000L, hasAudio = false)
        c.start(3, 0L)
        assertTrue(sinks.isEmpty())
        assertEquals(listOf(3), clock.unavailable)
        assertEquals(PreviewFeederCore.State.UNAVAILABLE, c.state)
    }

    @Test
    fun no_mix_reads_as_unavailable() {
        val clock = RecordingClock()
        val c = core(ArrayList(), clock = clock)
        c.start(4, 0L)
        assertEquals(listOf(4), clock.unavailable)
    }

    @Test
    fun no_audio_device_runs_the_wall_clock_and_says_so() {
        val clock = RecordingClock()
        val c = core(ArrayList(), clock = clock, deviceOk = false)
        c.mix = FakeMix(endSample = 48_000L)
        c.start(5, 0L)
        assertEquals(listOf(5), clock.unavailable)
        assertTrue(logs.any { "no audio output device" in it })
    }

    @Test
    fun a_failed_write_releases_the_sink_and_runs_the_wall_clock() {
        val sinks = ArrayList<FakeSink>()
        val clock = RecordingClock()
        val c = core(sinks, clock = clock)
        c.mix = FakeMix(endSample = 48_000L * 10)
        c.start(1, 0L)
        c.step()
        val s = sinks.single()
        s.failWrites = true
        s.consume(1_000)
        c.step()
        assertEquals(1, s.released)
        assertEquals(listOf(1), clock.unavailable)
        // The next start opens a fresh device.
        c.start(2, 0L)
        c.step()
        assertEquals(2, sinks.size)
        assertEquals(2, clock.epochs.last().generation)
    }

    @Test
    fun device_underruns_are_counted_and_logged() {
        val sinks = ArrayList<FakeSink>()
        val c = core(sinks)
        c.mix = FakeMix(endSample = 48_000L * 10)
        c.start(1, 0L)
        c.step()
        val s = sinks.single()
        s.consume(100)
        s.underruns = 2
        c.step()
        s.consume(100)
        s.underruns = 3
        c.step()
        assertEquals(3L, c.underruns)
        assertEquals(2, logs.count { "underrun" in it })
    }

    @Test
    fun a_stalled_device_is_released_and_the_clock_falls_back() {
        val sinks = ArrayList<FakeSink>()
        val clock = RecordingClock()
        val c = core(sinks, clock = clock)
        c.mix = FakeMix(endSample = 48_000L * 10)
        c.start(1, 0L)
        c.step()
        now += 500_000_000L
        c.step()
        assertEquals(PreviewFeederCore.State.PLAYING, c.state)
        now += 300_000_000L // 800 ms with queued frames and a frozen head
        c.step()
        assertEquals(PreviewFeederCore.State.UNAVAILABLE, c.state)
        assertEquals(1, sinks.single().released)
        assertEquals(listOf(1), clock.unavailable)
    }

    @Test
    fun a_route_rebuild_releases_the_device_and_the_next_start_opens_a_new_one() {
        val sinks = ArrayList<FakeSink>()
        val clock = RecordingClock()
        val c = core(sinks, clock = clock)
        c.mix = FakeMix(endSample = 48_000L * 10)
        c.start(1, 0L)
        c.step()
        c.rebuildSink()
        assertEquals(1, sinks[0].released)
        c.start(2, 500_000L)
        c.step()
        assertEquals(2, sinks.size)
        assertContiguous(sinks[1].samples, 24_000L)
    }

    @Test
    fun release_is_exactly_once_and_ends_everything() {
        val sinks = ArrayList<FakeSink>()
        val c = core(sinks)
        c.mix = FakeMix(endSample = 48_000L)
        c.start(1, 0L)
        c.step()
        c.release()
        c.release()
        assertEquals(1, sinks.single().released)
        c.start(2, 0L)
        assertEquals(1, sinks.size)
        assertEquals(PreviewFeederCore.IDLE_WAIT_MS, c.step())
    }

    @Test
    fun the_epoch_base_is_the_post_flush_head_whatever_the_platform_does() {
        for (reset in listOf(false, true)) {
            val sinks = ArrayList<FakeSink>()
            val clock = RecordingClock()
            val c = core(sinks, clock = clock)
            c.mix = FakeMix(endSample = 48_000L * 10)
            c.start(1, 0L)
            c.step()
            sinks[0].resetHeadOnFlush = reset
            sinks[0].consume(1_500)
            c.start(2, 0L)
            c.step()
            val e = clock.epochs.last()
            assertEquals(if (reset) 0L else 1_500L, e.baseFrames)
            assertNotNull(e.source)
        }
    }
}
