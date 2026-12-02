package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.grade2.GradeNodeV2
import com.ritim.ritimcraw.data.grade2.LibraryGrade
import com.ritim.ritimcraw.data.grade2.toClipGradeV2
import com.ritim.ritimcraw.data.project2.JsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * WP 5.6 (docs/COLOR_COPY_PASTE.md): a paste onto many clips is ONE undo step and
 * carries only the chosen scopes; split pieces of a pasted clip share the snapshot;
 * "paste specific nodes" appends only the picked nodes.
 */
class ClipGradePasteTest {

    private val library = GradeLibrary.of({ LibraryGrade(GradeK().toClipGradeV2()) })

    private fun graded(exposure: Float, nr: Float, crop: Float) =
        GradeK(exposureEv = exposure, contrast = 12f).toClipGradeV2().let {
            it.copy(
                develop = it.develop.copy(noiseReduction = nr),
                nodes = listOf(GradeNodeV2(sat = 1.3f, name = "Look"), GradeNodeV2(hue = 5f)),
                transform = it.transform.copy(cropW = crop),
            )
        }

    private fun clip(id: String, start: Double, grade: JsonValue?, transform: JsonValue? = null) =
        TimelineClip(id, "v", "s-$id", FrameRange(0.0, 10.0), FrameRange(start, start + 10.0), grade = grade, transform = transform)

    private fun value(g: com.ritim.ritimcraw.data.grade2.ClipGradeV2) =
        ClipGradeSnapshotWire.encode(com.ritim.ritimcraw.data.grade2.ClipGradeSnapshot(g, sourceGradeRevision = "v2:x"))

    private fun typed(p: TimelineProject, id: String) =
        (ClipGradeSnapshots.read(p.clip(id)!!) as ClipGradeRead.Typed).snapshot.grade

    private val frameValue = JsonValue.Obj(mapOf("scale" to JsonValue.Num.of(2)))

    private fun project() = TimelineProject(
        tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
        clips = listOf(
            clip("src", 0.0, value(graded(1.5f, nr = 40f, crop = 0.5f)), transform = frameValue),
            clip("t1", 10.0, value(graded(-1f, nr = 5f, crop = 0.9f).copy(nodes = emptyList()))),
            clip("t2", 20.0, null),
        ),
    )

    @Test
    fun paste_to_all_clips_is_one_undo_step_and_defaults_to_colour_only() {
        val h = TimelineHistory(project())
        val copy = ClipGradePaste.copyOf(h.project, "src", library, audio = null)!!
        val before = h.project
        val edit = ClipGradePaste.edit(h.project, ClipGradePaste.allTargets(h.project), copy, GradePasteScope.DEFAULT, library, 7L)!!
        h.apply(edit)

        for (id in listOf("t1", "t2")) {
            val g = typed(h.project, id)
            assertEquals("colour travels", 1.5f, g.develop.exposureEv)
            assertEquals("the node chain travels", copy.grade.nodes, g.nodes)
            assertNotEquals("detail is off by default", 40f, g.develop.noiseReduction)
            assertNotEquals("crop / stab is off by default", 0.5f, g.transform.cropW)
            assertEquals("Frame is off by default", null, h.project.clip(id)!!.transform)
        }
        assertEquals(1, h.recordedSteps)
        h.undo()
        assertEquals("one undo reverts every clip", before, h.project)

        // With the extra scopes on: detail, crop and the clip Frame travel too.
        val all = GradePasteScope.entries.toSet()
        h.apply(ClipGradePaste.edit(h.project, listOf("t1"), copy, all, library, 7L)!!)
        assertEquals(40f, typed(h.project, "t1").develop.noiseReduction)
        assertEquals(0.5f, typed(h.project, "t1").transform.cropW)
        assertEquals(frameValue, h.project.clip("t1")!!.transform)
    }

    @Test
    fun split_pieces_of_a_pasted_clip_share_the_snapshot_and_stay_independent() {
        val h = TimelineHistory(project())
        val copy = ClipGradePaste.copyOf(h.project, "src", library, audio = null)!!
        h.apply(ClipGradePaste.edit(h.project, listOf("t1"), copy, GradePasteScope.DEFAULT, library, 7L)!!)
        h.apply(TimelineEdit.SplitClip("t1", 14.0, "t1b"))
        assertEquals(h.project.clip("t1")!!.grade, h.project.clip("t1b")!!.grade)

        // A later paste onto one piece leaves the other alone.
        val other = ClipGradePaste.copyOf(project(), "t1", library, audio = null)!!
        h.apply(ClipGradePaste.edit(h.project, listOf("t1b"), other, GradePasteScope.DEFAULT, library, 8L)!!)
        assertEquals(1.5f, typed(h.project, "t1").develop.exposureEv)
        assertEquals(-1f, typed(h.project, "t1b").develop.exposureEv)
    }

    @Test
    fun specific_nodes_append_and_a_flat_library_copy_keeps_the_target_chain() {
        val p = project()
        val copy = ClipGradePaste.copyOf(p, "src", library, audio = null)!!
        val target = typed(p, "src").copy(nodes = listOf(GradeNodeV2(contrast = 1.1f)))
        val picked = ClipGradePaste.pastedGrade(copy, target, GradePasteScope.DEFAULT, nodes = listOf(1))
        assertEquals(listOf(GradeNodeV2(contrast = 1.1f), copy.grade.nodes[1]), picked.nodes)
        assertEquals("nothing else changes", target.copy(nodes = picked.nodes), picked)

        // A library (flat GradeK) copy: sliders travel, the target's node chain stays.
        val flat = GradeCopy.flat(GradeK(exposureEv = 2f))
        val pasted = ClipGradePaste.pastedGrade(flat, target, GradePasteScope.DEFAULT)
        assertEquals(2f, pasted.develop.exposureEv)
        assertEquals(target.nodes, pasted.nodes)
    }
}
