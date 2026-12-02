package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineTrack
import com.ritim.ritimcraw.data.timeline.TrackAudioState
import com.ritim.ritimcraw.data.timeline.TrackKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 4.2: project -> audio export session (honest gates, preflight, video-only fallback). */
class AudioExportPlannerTest {

    private class FakeSources(
        val infos: Map<String, AudioTrackInfo?>,
        val failOpen: Set<String> = emptySet(),
    ) : ExportAudioSources {
        val live = HashSet<Any>()
        val opens = ArrayList<String>()
        var closedAll = false
        override fun probe(sourceId: String): AudioTrackInfo? = infos[sourceId]
        override fun open(sourceId: String): ClosablePcmBlockSource {
            opens.add(sourceId)
            if (sourceId in failOpen) throw java.io.IOException("no decoder for $sourceId")
            val info = infos.getValue(sourceId)!!
            val token = Any()
            live.add(token)
            return object : ClosablePcmBlockSource {
                override val sampleRateHz = info.sampleRateHz
                override val channels = info.channels
                override val frameCount = info.frameCount
                override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
                    for (i in 0 until frames * channels) out[outOffset + i] = 0.2f
                }
                override fun close() {
                    live.remove(token)
                }
            }
        }
        override fun close() {
            closedAll = true
        }
    }

    private val good = AudioTrackInfo(48_000, 2, 48_000L * 60)

    /** v: video 0..60 (2 s @ 30), a: audio clips. */
    private fun project(vararg audio: Pair<String, String>): TimelineProject =
        TimelineProject(
            output = TimelineOutput(width = 4, height = 4, fps = 30),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0), TimelineTrack("a", TrackKind.AUDIO, 1)),
            // "v0" = a silent video source (no probe): the video clip itself adds no sound (WP 4.8 own-audio rule).
            clips = listOf(TimelineClip("va", "v", "v0", FrameRange(0.0, 60.0), FrameRange(0.0, 60.0))) +
                audio.map { (id, src) -> TimelineClip(id, "a", src, FrameRange(0.0, 60.0), FrameRange(0.0, 60.0)) },
        )

    private fun prepare(p: TimelineProject, s: ExportAudioSources, tracks: List<TrackAudioState> = emptyList()) =
        AudioExportPlanner.prepare(p, AudioProject(), totalFrames = 60, fps = 30, sources = s, tracks = tracks)

    @Test
    fun a_playable_audio_clip_yields_an_active_48k_stereo_session() {
        val s = FakeSources(mapOf("s1" to good))
        val prep = prepare(project("aa" to "s1"), s)
        val a = prep as AudioExportPrep.Active
        assertEquals(48_000, a.session.mixRateHz)
        assertEquals(2, a.session.channels)
        assertEquals(0L, a.session.window.startSample)
        assertEquals(96_000L, a.session.window.endSample)
        assertEquals(1, a.session.mixPlan.placed.size)
        // Preflight opened it once and released it again: nothing stays open until the mix runs.
        assertEquals(listOf("s1"), s.opens)
        assertTrue(s.live.isEmpty())
        a.session.close()
        assertTrue(s.closedAll)
    }

    @Test
    fun the_session_mixes_real_samples_through_the_pool() {
        val s = FakeSources(mapOf("s1" to good))
        val a = prepare(project("aa" to "s1"), s) as AudioExportPrep.Active
        val blocks = ArrayList<Pair<Long, ShortArray>>()
        val f = a.session.newFeeder(AudioBlockSink { pts, pcm -> blocks.add(pts to pcm.copyOf()) })
        f.feedRemaining()
        assertEquals(94, blocks.size) // 96000 / 1024 = 93.75
        assertEquals(0L, blocks[0].first)
        // 0.2 through the -1 dBFS limiter (no reduction below the ceiling): 0.2 * 32768 = 6554.
        assertEquals(6554, blocks[10].second[0].toInt())
        a.session.close()
        assertTrue(s.live.isEmpty())
    }

    @Test
    fun a_project_without_audio_clips_is_video_only_and_not_a_skip() {
        val s = FakeSources(mapOf("s1" to good))
        val prep = prepare(project(), s)
        prep as AudioExportPrep.VideoOnly
        assertFalse(prep.skipped)
        assertTrue(s.opens.isEmpty())
    }

    @Test
    fun an_audio_clip_whose_source_has_no_audio_track_is_a_skip_with_a_warning() {
        val s = FakeSources(mapOf("s1" to null))
        val prep = prepare(project("aa" to "s1"), s) as AudioExportPrep.VideoOnly
        assertTrue(prep.skipped)
        assertTrue(prep.warnings.any { it.contains("s1") })
    }

    @Test
    fun when_every_source_fails_to_open_the_export_falls_back_to_video_only_with_warnings() {
        val s = FakeSources(mapOf("s1" to good, "s2" to good), failOpen = setOf("s1", "s2"))
        val prep = prepare(project("aa" to "s1", "ab" to "s2"), s) as AudioExportPrep.VideoOnly
        assertTrue(prep.skipped)
        assertEquals(2, prep.warnings.count { it.contains("decoder") || it.contains("open") })
        assertTrue(s.live.isEmpty())
    }

    @Test
    fun one_bad_source_does_not_fail_the_rest() {
        val s = FakeSources(mapOf("s1" to good, "s2" to good), failOpen = setOf("s2"))
        val a = prepare(project("aa" to "s1", "ab" to "s2"), s) as AudioExportPrep.Active
        assertTrue(a.session.warnings.any { it.contains("s2") })
        a.session.close()
    }

    @Test
    fun an_unreadable_probe_in_one_source_skips_only_that_clip() {
        val s = FakeSources(mapOf("s1" to good, "s2" to null))
        val a = prepare(project("aa" to "s1", "ab" to "s2"), s) as AudioExportPrep.Active
        assertEquals(listOf("aa"), a.session.mixPlan.placed.map { it.clipId })
        assertTrue(a.session.warnings.any { it.contains("s2") })
        a.session.close()
    }

    @Test
    fun track_states_pass_through_so_mute_and_solo_can_be_wired_later() {
        val s = FakeSources(mapOf("s1" to good))
        val muted = listOf(TrackAudioState("a", muted = true))
        val a = prepare(project("aa" to "s1"), s, tracks = muted) as AudioExportPrep.Active
        val blocks = ArrayList<ShortArray>()
        a.session.newFeeder(AudioBlockSink { _, pcm -> blocks.add(pcm.copyOf()) }).feedRemaining()
        assertTrue(blocks.all { b -> b.all { it == 0.toShort() } })
        a.session.close()
    }

    @Test
    fun the_range_arguments_cut_the_window_sample_exactly() {
        val s = FakeSources(mapOf("s1" to good))
        val a = AudioExportPlanner.prepare(
            project("aa" to "s1"), AudioProject(), totalFrames = 60, fps = 30, sources = s,
            inFrame = 15, outFrame = 45,
        ) as AudioExportPrep.Active
        assertEquals(24_000L, a.session.window.startSample)
        assertEquals(72_000L, a.session.window.endSample)
        a.session.close()
        assertNull(null)
    }
}
