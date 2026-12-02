package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.timeline.AudioMixPlan
import com.ritim.ritimcraw.data.timeline.AudioPlacement
import com.ritim.ritimcraw.data.timeline.ClipAudioState
import com.ritim.ritimcraw.data.timeline.FloatPcmBlockSource
import com.ritim.ritimcraw.data.timeline.PlacedClipAudio
import com.ritim.ritimcraw.data.timeline.StreamingAudioMixer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.2: audio is fed in lock-step with video so the muxer never buffers a whole track. */
class AudioInterleavingWriterTest {

    private class Inner : Mp4MediaWriter {
        val events = ArrayList<String>()
        val videoPts = ArrayList<Long>()
        val audioPts = ArrayList<Long>()
        var finished = false
        override fun start(outPath: String, width: Int, height: Int, orientationDeg: Int, sampleRate: Int, channels: Int) {
            events.add("start")
        }
        override fun writeVideoFrame(ptsUs: Long, i420: ByteArray) {
            events.add("V")
            videoPts.add(ptsUs)
        }
        override fun writeAudioBlock(ptsUs: Long, pcm: ShortArray) {
            events.add("A")
            audioPts.add(ptsUs)
        }
        override fun finish(): Boolean {
            events.add("finish")
            finished = true
            return true
        }
        override fun release() {
            events.add("release")
        }
    }

    private fun feederFor(inner: Inner, totalFrames: Long): AudioExportFeeder {
        val clip = PlacedClipAudio(
            clipId = "c", sourceId = "s", boundVideoId = null,
            placement = AudioPlacement(48_000, 48_000, 0, totalFrames, 0, totalFrames),
            state = ClipAudioState(),
        )
        val mixer = StreamingAudioMixer(
            plan = AudioMixPlan(48_000, totalFrames, listOf(clip), emptyList()),
            sources = { FloatPcmBlockSource(48_000, 2, FloatArray((totalFrames * 2).toInt()) { 0.1f }) },
            limiter = null,
            maxBlockFrames = 1024,
        )
        return AudioExportFeeder(
            mixer, AudioExportWindow(0, totalFrames, 48_000, 0, 0),
            AudioBlockSink { pts, pcm -> inner.writeAudioBlock(pts, pcm) },
        )
    }

    @Test
    fun audio_runs_ahead_of_each_video_frame_by_the_lead_and_never_lags() {
        val inner = Inner()
        val total = 48_000L * 2 // 2 s of audio, 60 video frames @ 30 fps
        val w = AudioInterleavingWriter(inner, feederFor(inner, total), leadUs = 250_000)
        for (i in 0 until 60) w.writeVideoFrame(i * 1_000_000L / 30, ByteArray(1))
        var lastAudio = -1L
        var v = 0
        for (e in inner.events) {
            when (e) {
                "A" -> lastAudio++
                "V" -> {
                    val vPts = inner.videoPts[v++]
                    // After the audio fed for this video frame, audio blocks cover up to vPts + lead.
                    val audioCoverUs = inner.audioPts[lastAudio.toInt()] + 21_333
                    assertTrue("frame $v: audio $audioCoverUs < video ${vPts}", audioCoverUs >= minOf(vPts, 2_000_000))
                }
            }
        }
        assertTrue(inner.audioPts.size in 1..94)
    }

    @Test
    fun the_audio_tail_is_flushed_before_the_inner_finish() {
        val inner = Inner()
        val total = 48_000L // 1 s
        val w = AudioInterleavingWriter(inner, feederFor(inner, total), leadUs = 100_000)
        for (i in 0 until 30) w.writeVideoFrame(i * 1_000_000L / 30, ByteArray(1))
        assertTrue(w.finish())
        // 1 s = 46.875 blocks => 47 blocks, all written, all before "finish".
        assertEquals(47, inner.audioPts.size)
        val finishAt = inner.events.indexOf("finish")
        assertEquals(inner.events.size - 1, finishAt)
        assertEquals(47, inner.events.subList(0, finishAt).count { it == "A" })
        for (k in 1 until inner.audioPts.size) assertTrue(inner.audioPts[k] > inner.audioPts[k - 1])
    }

    @Test
    fun other_writer_calls_pass_straight_through() {
        val inner = Inner()
        val w = AudioInterleavingWriter(inner, feederFor(inner, 4096), leadUs = 0)
        w.start("x", 4, 4, 0, 48_000, 2)
        w.release()
        assertEquals(listOf("start", "release"), inner.events)
    }
}
