package com.ritim.ritimcraw.ui.timeline.playback

import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineTrack
import com.ritim.ritimcraw.data.timeline.TrackKind
import com.ritim.ritimcraw.export.AudioTrackInfo
import com.ritim.ritimcraw.export.ClosablePcmBlockSource
import com.ritim.ritimcraw.export.ExportAudioSources
import java.util.Collections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.4: the engine glue on its real feeder thread (fakes for the device and the decoders). */
class PreviewAudioEngineTest {

    private class Sink : PreviewPcmSink {
        override val bufferFrames = 4_800
        @Volatile var released = false
        @Volatile var firstSample = Float.NaN
        @Volatile var queued = 0
        override fun write(interleaved: FloatArray, offsetFrames: Int, frames: Int): Int {
            if (released) return -1
            if (firstSample.isNaN()) firstSample = interleaved[offsetFrames * 2]
            val n = minOf(frames, bufferFrames - queued)
            queued += n
            return n
        }
        override fun play() {}
        override fun pause() {}
        override fun flush() {
            queued = 0
        }
        override fun release() {
            released = true
        }
        override fun underrunCount() = 0
        override fun readTimestamp(out: SinkTimestamp) = false
        override fun headPositionFrames() = 0L
    }

    private class Sources(private val events: MutableList<String>) : ExportAudioSources {
        override fun probe(sourceId: String) =
            if (sourceId == SILENT) null else AudioTrackInfo(48_000, 1, 48_000L * 5)
        override fun openRealtime(sourceId: String): ClosablePcmBlockSource {
            events.add("realtime $sourceId")
            return open(sourceId)
        }
        override fun open(sourceId: String): ClosablePcmBlockSource {
            events.add("open $sourceId")
            return object : ClosablePcmBlockSource {
                override val sampleRateHz = 48_000
                override val channels = 1
                override val frameCount = 48_000L * 5
                override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
                    java.util.Arrays.fill(out, outOffset, outOffset + frames, 0.25f)
                }
                override fun close() {
                    events.add("close $sourceId")
                }
            }
        }
        override fun close() {
            events.add("provider closed")
        }
    }

    /** withAudio: a linked pair (video + its audio half); without: a video of a source with no sound. */
    private fun project(withAudio: Boolean) = TimelineProject(
        output = TimelineOutput(width = 4, height = 4, fps = 30),
        tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0), TimelineTrack("a", TrackKind.AUDIO, 1)),
        clips = if (withAudio) {
            listOf(
                TimelineClip("va", "v", "s1", FrameRange(0.0, 90.0), FrameRange(0.0, 90.0), linkedAudioId = "aa"),
                TimelineClip("aa", "a", "s1", FrameRange(0.0, 90.0), FrameRange(0.0, 90.0)),
            )
        } else {
            listOf(TimelineClip("va", "v", SILENT, FrameRange(0.0, 90.0), FrameRange(0.0, 90.0)))
        },
    )

    private companion object {
        const val SILENT = "silent"
    }

    private fun waitFor(what: String, cond: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!cond()) {
            if (System.nanoTime() > deadline) throw AssertionError("timed out waiting for $what")
            Thread.sleep(5)
        }
    }

    @Test
    fun play_follows_the_sink_and_release_tears_everything_down() {
        val events = Collections.synchronizedList(ArrayList<String>())
        val sink = Sink()
        val engine = PreviewAudioEngine(sources = { Sources(events) }, newSink = { sink })
        val input = PreviewMixInput(project(withAudio = true), AudioProject())
        engine.prepare(input)
        engine.play(1_000_000L, input)
        waitFor("the audio epoch") { engine.clock.mode == TransportClock.Mode.AUDIO }
        assertEquals(1_000_000L, engine.clock.positionUs()) // nothing presented yet: held at the start
        assertTrue(sink.firstSample > 0f) // the mix of the clip reached the sink
        engine.pause()
        assertEquals(TransportClock.Mode.PAUSED, engine.clock.mode)
        engine.release()
        waitFor("the teardown") { sink.released && "provider closed" in events }
        assertTrue(events.contains("open s1"))
        assertTrue(events.contains("close s1"))
        // WP 4.8: the preview's pool opens through the REAL-TIME door (never a blocking whole-PCM load).
        assertTrue(events.contains("realtime s1"))
    }

    @Test
    fun a_project_without_audio_runs_the_wall_clock() {
        val engine = PreviewAudioEngine(sources = { Sources(ArrayList()) }, newSink = { Sink() })
        engine.play(0L, PreviewMixInput(project(withAudio = false), AudioProject()))
        waitFor("the monotonic fallback") { engine.clock.mode == TransportClock.Mode.MONOTONIC }
        engine.release()
    }

    @Test
    fun a_denied_focus_plays_silent_on_the_wall_clock() {
        var opened = 0
        val engine = PreviewAudioEngine(sources = { Sources(ArrayList()) }, newSink = { opened++; Sink() })
        engine.play(0L, PreviewMixInput(project(withAudio = true), AudioProject()), audible = false)
        waitFor("the monotonic fallback") { engine.clock.mode == TransportClock.Mode.MONOTONIC }
        assertEquals(0, opened)
        engine.release()
    }
}
