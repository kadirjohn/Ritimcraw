package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.audio.AudioProject
import com.ritim.ritimcraw.export.AudioTrackInfo
import com.ritim.ritimcraw.export.TimelineAudioMix
import com.ritim.ritimcraw.ui.timeline.AudioClipOptions
import com.ritim.ritimcraw.ui.timeline.EditJournal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * WP 4.3 + 4.6 (docs/AUDIO_CLIP_OPTIONS.md): the three critical rules — "Sesi ayır"
 * never yields double audio (and survives save/load) through the ONE mix recipe
 * preview and export share; a linked pair edits together; a level/pan/fade drag is
 * one row write and one undo step, and the mix reads exactly those values.
 */
class ClipAudioLinkTest {

    private val tracks = listOf(
        TimelineTrack(id = "v", kind = TrackKind.VIDEO, index = 0),
        TimelineTrack(id = "a1", kind = TrackKind.AUDIO, index = 1),
        TimelineTrack(id = "a2", kind = TrackKind.AUDIO, index = 2),
    )

    private fun pair(): TimelineProject {
        val r = FrameRange(0.0, 60.0)
        val video = TimelineClip(id = "vid", trackId = "v", sourceId = "src", sourceRange = r, timelineRange = r)
        val audio = TimelineClip(id = "aud", trackId = "a1", sourceId = "src", sourceRange = r, timelineRange = r, kind = ClipKind.AUDIO)
        return TimelineEdit.AddClipPair(video, audio).apply(TimelineProject(tracks = tracks))
    }

    private val probe: (String) -> AudioTrackInfo? = { AudioTrackInfo(48_000, 2, 48_000L * 10) }

    @Test
    fun detachKeepsOneSoundInTheSharedRecipeAndSurvivesReload() {
        val linked = pair()
        assertEquals("l-vid", linked.clip("aud")?.linkId)
        val before = TimelineAudioMix.plan(linked, AudioProject(), probe).placed
        assertEquals(listOf("aud"), before.map { it.clipId })
        assertEquals("vid", before.single().boundVideoId)

        val detached = TimelineEdit.DetachAudio("vid").apply(linked)
        assertNull(detached.clip("vid")?.linkedAudioId)
        assertNull(detached.clip("aud")?.linkId)
        val after = TimelineAudioMix.plan(detached, AudioProject(), probe).placed
        // The independent audio clip is the ONLY sound — the video's own sound stays off.
        assertEquals(listOf("aud"), after.map { it.clipId })
        assertNull(after.single().boundVideoId)

        // project.json round trip: the detach marker survives (no double audio on reopen).
        val reloaded = TimelineWire.decodeSection(TimelineWire.encodeSection(detached)).project
        assertEquals(listOf("aud"), TimelineAudioMix.plan(reloaded, AudioProject(), probe).placed.map { it.clipId })

        // The detached half moves to another audio track on its own; the video stays.
        val moved = TimelineEdit.MoveClip("aud", 30.0, "a2").apply(detached)
        assertEquals("a2", moved.clip("aud")?.trackId)
        assertEquals(0.0, moved.clip("vid")!!.timelineRange.start, 0.0)
    }

    @Test
    fun linkedPairMovesTrimsSplitsDuplicatesAndDeletesTogether() {
        val p = pair()
        // Move the audio half: the video follows by the same delta.
        val moved = TimelineEdit.MoveClip("aud", 10.0).apply(p)
        assertEquals(10.0, moved.clip("vid")!!.timelineRange.start, 0.0)
        // Trim the audio half's start: the pair trims (video drives).
        val trimmed = TimelineEdit.TrimClip("aud", TimelineOps.TrimEdge.START, 5.0).apply(p)
        assertEquals(5.0, trimmed.clip("vid")!!.sourceRange.start, 0.0)
        assertEquals(5.0, trimmed.clip("aud")!!.sourceRange.start, 0.0)
        // Split: the right pieces are a new pair with a new link id.
        val split = TimelineEdit.SplitClip("vid", 30.0, "vid2", "aud2").apply(p)
        assertEquals("aud2", split.clip("vid2")?.linkedAudioId)
        assertEquals("l-vid2", split.clip("aud2")?.linkId)
        assertEquals("l-vid", split.clip("aud")?.linkId)
        // Duplicate from the audio half: a whole new pair.
        val dup = TimelineEdit.DuplicateClip("aud", "aud3", "vid3").apply(p)
        assertEquals("aud3", dup.clip("vid3")?.linkedAudioId)
        assertEquals("l-vid3", dup.clip("aud3")?.linkId)
        // Delete one half: both go (one undo step).
        assertEquals(0, TimelineEdit.removeLinked(p, "aud").apply(p).clips.size)
        // Lock on the OTHER half refuses the move (the UI warns).
        val locked = p.copy(tracks = p.tracks.map { if (it.id == "v") it.copy(locked = true) else it })
        assertNotNull(TimelineTracks.lockedTrackFor(locked, TimelineEdit.MoveClip("aud", 10.0)))
    }

    @Test
    fun paramDragIsOneRowWriteAndOneUndoStepAndTheMixReadsIt() {
        val p = pair()
        var audio = AudioProject()
        val journal = EditJournal()
        val steps = listOf(
            AudioClipOptions.Param.LEVEL to -6.3f, // snaps to -6.5 dB (0.5 grid)
            AudioClipOptions.Param.PAN to 0.5f,
            AudioClipOptions.Param.FADE_IN to 250f,
            AudioClipOptions.Param.FADE_OUT to 1000f,
        )
        for ((param, v) in steps) {
            val next = AudioClipOptions.write(audio, "aud", "src", 48_000, param, v)
            journal.recordAudio(audio, next)
            audio = next
        }
        val row = audio.clip("aud")!!
        assertEquals(-6.5f, row.gainDb, 0f)
        val state = TimelineAudioMix.plan(p, audio, probe).placed.single().state
        assertEquals(-6.5f, state.gainDb, 0f)
        assertEquals(0.5f, state.pan, 1e-6f)
        assertEquals(250, state.fadeInMs)
        assertEquals(1000, state.fadeOutMs)
        // Undo the last drag: fade out back to 0, the rest kept.
        val undone = journal.undo() as EditJournal.Entry.Audio
        assertEquals(0, undone.before.clip("aud")!!.fadeOutMs)
        assertEquals(250, undone.before.clip("aud")!!.fadeInMs)
    }
}
