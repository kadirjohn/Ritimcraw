package com.ritim.ritimcraw.ui.timeline.playback

import com.ritim.ritimcraw.data.audio.AudioLinkRecord
import com.ritim.ritimcraw.data.audio.AudioLinkState
import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.timeline.ClipKind
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineTrack
import com.ritim.ritimcraw.data.timeline.TrackAudioState
import com.ritim.ritimcraw.data.timeline.TrackKind
import com.ritim.ritimcraw.export.AudioBlockSink
import com.ritim.ritimcraw.export.AudioExportPlanner
import com.ritim.ritimcraw.export.AudioExportPrep
import com.ritim.ritimcraw.export.AudioTrackInfo
import com.ritim.ritimcraw.export.ClosablePcmBlockSource
import com.ritim.ritimcraw.export.ExportAudioSources
import com.ritim.ritimcraw.export.PcmSourcePool
import com.ritim.ritimcraw.export.TimelineAudioMix
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 4.4: preview = export. The preview's mix is built by the SAME functions as the
 * export's ([TimelineAudioMix]); here the two are built side by side over the same
 * sources and must produce the same plan and the same samples (the preview's floats,
 * quantized with the export feeder's rule, equal the export's 16-bit blocks), under the
 * link gate and the WP 1.2 track mute/solo flags.
 */
class PreviewExportParityTest {

    /** s1: 440 Hz stereo 48 kHz; s2: 1 kHz mono 44.1 kHz (resampled); deterministic per sample index. */
    private class Sources : ExportAudioSources {
        val infos = mapOf(
            "s1" to AudioTrackInfo(48_000, 2, 48_000L * 10),
            "s2" to AudioTrackInfo(44_100, 1, 44_100L * 10),
        )
        val freq = mapOf("s1" to 440.0, "s2" to 1000.0)
        override fun probe(sourceId: String): AudioTrackInfo? = infos[sourceId]
        override fun open(sourceId: String): ClosablePcmBlockSource {
            val info = infos.getValue(sourceId)
            val f = freq.getValue(sourceId)
            return object : ClosablePcmBlockSource {
                override val sampleRateHz = info.sampleRateHz
                override val channels = info.channels
                override val frameCount = info.frameCount
                override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
                    for (i in 0 until frames) {
                        val k = sourceSampleStart + i
                        val v = if (k < 0 || k >= frameCount) 0f else (0.45 * sin(2 * PI * f * k / sampleRateHz)).toFloat()
                        for (c in 0 until channels) out[outOffset + i * channels + c] = v
                    }
                }
                override fun close() {}
            }
        }
        override fun close() {}
    }

    /** 60 frames @ 30 fps: video v (s1, linked to its audio aa on a1) + an independent audio clip ab (s2) on a2 + a still. */
    private fun project(a1Muted: Boolean = false, a2Solo: Boolean = false): TimelineProject =
        TimelineProject(
            output = TimelineOutput(width = 4, height = 4, fps = 30),
            tracks = listOf(
                TimelineTrack("v", TrackKind.VIDEO, 0),
                TimelineTrack("a1", TrackKind.AUDIO, 1, muted = a1Muted),
                TimelineTrack("a2", TrackKind.AUDIO, 2, solo = a2Solo),
            ),
            clips = listOf(
                TimelineClip("va", "v", "s1", FrameRange(0.0, 40.0), FrameRange(0.0, 40.0), linkedAudioId = "aa"),
                TimelineClip("st", "v", "img", FrameRange(0.0, 20.0), FrameRange(40.0, 60.0), kind = ClipKind.IMAGE),
                TimelineClip("aa", "a1", "s1", FrameRange(0.0, 40.0), FrameRange(0.0, 40.0)),
                TimelineClip("ab", "a2", "s2", FrameRange(5.0, 50.0), FrameRange(10.0, 55.0), kind = ClipKind.AUDIO),
            ),
        )

    private class Result(val previewPlanPlaced: List<String>, val preview: ShortArray, val export: ShortArray)

    private fun both(p: TimelineProject, audio: AudioProject = AudioProject()): Result {
        val sources = Sources()
        // Export: the WP 4.2 planner, tracks from the project's own flags (the default).
        val prep = AudioExportPlanner.prepare(p, audio, totalFrames = 60, fps = 30, sources = sources)
        val exportPcm = ArrayList<Short>()
        val exportPlan = when (prep) {
            is AudioExportPrep.Active -> {
                prep.session.newFeeder(AudioBlockSink { _, pcm -> pcm.forEach { exportPcm.add(it) } }).feedRemaining()
                prep.session.mixPlan.also { prep.session.close() }
            }
            is AudioExportPrep.VideoOnly -> null
        }
        // Preview: the WP 4.4 mix over its own pool, rendered in the feeder's 512-frame blocks.
        val previewSources = Sources()
        val pool = PcmSourcePool(3, { previewSources.probe(it) }, { previewSources.open(it) })
        val mix = PreviewMix.build(PreviewMixInput(p, audio), { previewSources.probe(it) }, pool)
        if (exportPlan != null) assertEquals(exportPlan, mix.plan)
        val total = mix.endSample.toInt()
        val floats = FloatArray(512 * 2)
        val previewPcm = ShortArray(total * 2)
        var t = 0
        mix.reset()
        while (t < total) {
            val n = minOf(512, total - t)
            mix.render(t.toLong(), n, floats)
            for (i in 0 until n * 2) {
                val r = Math.round(floats[i] * 32768f)
                previewPcm[t * 2 + i] = r.coerceIn(-32768, 32767).toShort()
            }
            t += n
        }
        pool.close()
        val exportArr = if (exportPlan == null) ShortArray(total * 2) else exportPcm.toShortArray()
        return Result(mix.plan.placed.map { it.clipId }, previewPcm, exportArr)
    }

    private fun peak(pcm: ShortArray, fromFrame: Int, toFrame: Int): Int {
        var m = 0
        for (i in fromFrame * 2 until toFrame * 2) m = maxOf(m, kotlin.math.abs(pcm[i].toInt()))
        return m
    }

    @Test
    fun the_preview_mix_equals_the_export_mix_sample_for_sample() {
        val r = both(project())
        // The video's linked sound AND the independent audio clip are both in the preview mix; the still adds nothing.
        assertEquals(listOf("aa", "ab"), r.previewPlanPlaced)
        assertEquals(96_000 * 2, r.preview.size)
        assertArrayEquals(r.export, r.preview)
        assertTrue(peak(r.preview, 0, 16_000) > 10_000) // audible, not a silent pass
    }

    @Test
    fun a_muted_track_is_silent_in_both() {
        val r = both(project(a1Muted = true))
        assertArrayEquals(r.export, r.preview)
        // 0..10 frames (0..16000 samples): only aa would sound there, and a1 is muted.
        assertEquals(0, peak(r.preview, 0, 16_000))
        assertTrue(peak(r.preview, 20_000, 60_000) > 10_000) // ab on a2 still sounds
    }

    @Test
    fun a_soloed_track_silences_the_others_in_both() {
        val r = both(project(a2Solo = true))
        assertArrayEquals(r.export, r.preview)
        assertEquals(0, peak(r.preview, 0, 16_000))
        assertTrue(peak(r.preview, 20_000, 60_000) > 10_000)
    }

    @Test
    fun a_removed_link_is_silent_in_both() {
        val audio = AudioProject(links = mapOf("s1" to AudioLinkRecord(AudioLinkState.REMOVED)))
        val r = both(project(), audio)
        assertEquals(listOf("ab"), r.previewPlanPlaced)
        assertArrayEquals(r.export, r.preview)
        assertEquals(0, peak(r.preview, 0, 16_000))
    }

    @Test
    fun master_mute_is_honored_in_both() {
        val r = both(project(), AudioProject(masterMuted = true))
        assertArrayEquals(r.export, r.preview)
        assertEquals(0, peak(r.preview, 0, 96_000))
    }

    @Test
    fun track_states_come_from_the_audio_tracks_wp_1_2_flags() {
        val states = TimelineAudioMix.trackStates(project(a1Muted = true, a2Solo = true))
        assertEquals(
            listOf(
                TrackAudioState("a1", 0f, muted = true, solo = false),
                TrackAudioState("a2", 0f, muted = false, solo = true),
            ),
            states,
        )
    }
}
