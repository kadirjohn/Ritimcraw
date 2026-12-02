package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineProject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 1.6 · in-screen autosave rule + the pre-export missing-source list (owner rule: few tests). */
class OfflineMediaTest {

    private fun clip(id: String, src: String?, at: Double, track: String = "t0") =
        TimelineClip(id, track, src, FrameRange(0.0, 10.0), FrameRange(at, at + 10.0))

    @Test
    fun committed_steps_are_scheduled_drag_frames_and_repeats_are_not_and_a_refusal_pauses_autosave() {
        val p0 = TimelineProject()
        val saved = ArrayList<TimelineProject>()
        var accept = true
        val autosave = TimelineAutosave(p0) { saved += it; accept }

        assertFalse("the loaded state is not re-saved", autosave.commit(p0))
        val p1 = p0.copy(clips = listOf(clip("c1", "v1", 0.0)))
        assertTrue(autosave.commit(p1))
        assertFalse("same committed state twice = one save", autosave.commit(p1))
        val drag = p1.copy(projectEnd = 50.0)
        assertFalse("a Light drag frame is not saved", autosave.commit(drag, dragging = true))
        assertTrue("the finger lifts: the last frame is saved", autosave.commit(drag))
        assertEquals(listOf(p1, drag), saved)

        accept = false // read-only project: the store refuses
        val p2 = drag.copy(projectEnd = 60.0)
        assertFalse(autosave.commit(p2))
        assertFalse(autosave.active)
        assertFalse(autosave.commit(p2.copy(projectEnd = 70.0)))
        assertEquals("no retries after a refusal", 3, saved.size)
    }

    @Test
    fun export_lists_each_offline_source_once_in_timeline_order_never_unreachable_or_unused() {
        val project = TimelineProject(
            clips = listOf(
                clip("c3", "b", 30.0),
                clip("c1", "a", 0.0),
                clip("c2", "b", 10.0),
                clip("a1", "b", 10.0, track = "t1"), // linked audio half: same source, once
                clip("c4", "slow", 40.0),
                clip("t1", null, 50.0), // text clip: no source
                clip("c5", "ok", 60.0),
            ),
        )
        val offline = mapOf(
            "b" to MediaOffline.NOT_FOUND,
            "a" to MediaOffline.ACCESS_REQUIRED,
            "unused" to MediaOffline.DIFFERENT_FILE,
        )
        assertEquals(listOf("a", "b"), OfflineMedia.missingSources(project, offline))
        assertTrue("nothing offline: export starts directly", OfflineMedia.missingSources(project, emptyMap()).isEmpty())

        val looks = OfflineMedia.looks(offline, setOf("slow", "b"))
        assertEquals(ClipOffline.OFFLINE, looks["b"])
        assertEquals(ClipOffline.UNREACHABLE, looks["slow"])
        assertFalse("ok" in looks)
    }
}
