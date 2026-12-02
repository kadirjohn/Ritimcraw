package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineTrack
import com.ritim.ritimcraw.data.timeline.TrackKind
import com.ritim.ritimcraw.ui.timeline.MediaPanelPlanner
import com.ritim.ritimcraw.ui.timeline.MediaPanelType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 2.3 · an AUDIO Library source placed by the media panel is heard in the
 * export: the export opens it by its own Library uri (the kind-agnostic
 * MediaCodecExportAudioSources path — the device half), and the host half
 * (mix plan, window, pool) places the standalone [com.ritim.ritimcraw.data.timeline.ClipKind.AUDIO]
 * clip on the project grid with the SOURCE's own rate. No video is needed.
 */
class MediaPanelAudioExportTest {

    /** The export's window onto its sources, keyed by source id (the device one is uri-backed). */
    private class OneSource(val id: String, val info: AudioTrackInfo) : ExportAudioSources {
        val opened = ArrayList<String>()
        override fun probe(sourceId: String): AudioTrackInfo? = if (sourceId == id) info else null
        override fun open(sourceId: String): ClosablePcmBlockSource {
            opened.add(sourceId)
            return object : ClosablePcmBlockSource {
                override val sampleRateHz = info.sampleRateHz
                override val channels = info.channels
                override val frameCount = info.frameCount
                override fun read(sourceSampleStart: Long, frames: Int, out: FloatArray, outOffset: Int) {
                    for (i in 0 until frames * channels) out[outOffset + i] = 0.1f
                }
                override fun close() = Unit
            }
        }
        override fun close() = Unit
    }

    private val song = MediaSource(
        id = "song", uri = "content://music/song.mp3", fingerprint = "fp",
        kind = SourceKind.AUDIO, access = Access.OK, durationUs = 3_000_000L,
    )

    @Test
    fun a_panel_placed_audio_clip_mixes_at_its_own_rate_from_the_playhead() {
        val empty = TimelineProject(
            output = TimelineOutput(width = 4, height = 4, fps = 30),
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0), TimelineTrack("a", TrackKind.AUDIO, 1)),
        )
        val plan = MediaPanelPlanner.plan(empty, MediaPanelType.AUDIO, listOf(song), 30.0, { false }, { "c1" })!!
        val project = plan.edit.apply(empty)
        val sources = OneSource("song", AudioTrackInfo(44_100, 2, 44_100L * 3))
        val prep = AudioExportPlanner.prepare(project, AudioProject(), totalFrames = 120, fps = 30, sources = sources)
        val active = prep as AudioExportPrep.Active
        try {
            val placed = active.session.mixPlan.placed.single()
            assertEquals("c1", placed.clipId)
            assertNull(placed.boundVideoId) // independent: no video clip links it
            assertEquals(44_100, placed.placement.sourceRateHz)
            assertEquals(0L, placed.placement.sourceStartSample)
            assertEquals(44_100L * 3, placed.placement.sourceEndSample) // 90 frames = 3 s at the source rate
            assertEquals(48_000L, placed.placement.mixStartSample) // the playhead (frame 30 = 1 s)
            assertEquals(48_000L * 4, placed.placement.mixEndSample)
            assertTrue(active.session.mixPlan.skips.isEmpty())
            assertEquals(listOf("song"), sources.opened) // the preflight opened it by its id
        } finally {
            active.session.close()
        }
    }
}
