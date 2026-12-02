package com.ritim.ritimcraw.ui.editor.grade

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.grade2.ClipGradeSnapshot
import com.ritim.ritimcraw.data.grade2.GradeNodeV2
import com.ritim.ritimcraw.data.grade2.LibraryGrade
import com.ritim.ritimcraw.data.grade2.LibraryMatch
import com.ritim.ritimcraw.data.grade2.OpenDrtParamsV2
import com.ritim.ritimcraw.data.grade2.OutputTransformV2
import com.ritim.ritimcraw.data.grade2.toClipGradeV2
import com.ritim.ritimcraw.data.timeline.ClipGradeRead
import com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.GradeLibrary
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineHistory
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineTrack
import com.ritim.ritimcraw.data.timeline.TrackKind
import com.ritim.ritimcraw.engine.SourcePath
import com.ritim.ritimcraw.ui.editor.EditorCategories
import com.ritim.ritimcraw.ui.timeline.LightModeModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 5.5 (docs/LIGHT_MODE.md): the timeline Light mode's clip scope writes the
 * clip's snapshot on the TIMELINE history — one drag = one undo step, the
 * library-only parts survive a slider write — and the scope / tab rules.
 */
class TimelineClipGradeEditorStateTest {

    private val libGrade = GradeK(exposureEv = 0.5f, contrast = 10f).toClipGradeV2().copy(
        nodes = listOf(GradeNodeV2(sat = 1.2f)),
        output = OutputTransformV2(mode = OutputTransformV2.MODE_OPENDRT, opendrt = OpenDrtParamsV2(look = 1)),
    )
    private val library = GradeLibrary.of({ LibraryGrade(libGrade) })

    private fun project(grade: Boolean): TimelineProject {
        val clip = TimelineClip("c1", "v", "s1", FrameRange(0.0, 10.0), FrameRange(0.0, 10.0))
        val p = TimelineProject(
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0), TimelineTrack("a", TrackKind.AUDIO, 1)),
            clips = listOf(clip),
        )
        return if (grade) ClipGradeSnapshots.attachMissing(p, library, 1L) else p
    }

    private fun state(history: TimelineHistory) = TimelineClipGradeEditorState(
        projectId = "timeline", clipId = "c1", history = history, library = library,
        capabilities = GradeEditorCapabilities.forClip(SourcePath.MCRAW),
        selectedNode = 0, onSelectNode = {}, onProject = {}, clock = { 2L },
    )

    private fun snapshot(h: TimelineHistory) =
        (ClipGradeSnapshots.read(h.project.clip("c1")!!) as ClipGradeRead.Typed).snapshot

    @Test
    fun a_slider_drag_is_one_undo_step_and_keeps_chain_output_and_revision() {
        val h = TimelineHistory(project(grade = true))
        val before = h.project.clip("c1")!!.grade
        val rev = snapshot(h).sourceGradeRevision

        // One drag: three frames between the gesture edges.
        state(h).setDragActive(true)
        for (ev in listOf(0.6f, 0.8f, 1.2f)) state(h).previewGrade(state(h).grade.copy(exposureEv = ev))
        state(h).setDragActive(false)

        val s = snapshot(h)
        assertEquals(1.2f, s.grade.develop.exposureEv)
        assertEquals("a flat write keeps the node chain", libGrade.nodes, s.grade.nodes)
        assertEquals("a flat write keeps the output mode / OpenDRT", libGrade.output.mode, s.grade.output.mode)
        assertEquals("the copy's origin revision is kept", rev, s.sourceGradeRevision)
        assertEquals(LibraryMatch.CLIP_EDITED, ClipGradeSnapshots.libraryMatch(h.project.clip("c1")!!, library))

        // A discrete edit is its own step.
        state(h).commitGrade(state(h).grade.copy(asShot = false))
        h.undo()
        assertEquals(1.2f, snapshot(h).grade.develop.exposureEv)
        h.undo()
        assertEquals("ONE undo reverts the whole drag", before, h.project.clip("c1")!!.grade)
        assertFalse(h.canUndo)
    }

    @Test
    fun a_clip_without_a_snapshot_edits_a_copy_of_its_library_grade() {
        val h = TimelineHistory(project(grade = false))
        assertEquals(0.5f, state(h).grade.exposureEv) // reads the library, live
        state(h).commitGrade(state(h).grade.copy(contrast = 20f))
        val s = snapshot(h)
        assertEquals(20f, s.grade.legacy.contrast)
        assertEquals(libGrade.nodes, s.grade.nodes)
        assertEquals(ClipGradeSnapshot.revisionOf(libGrade), s.sourceGradeRevision)
        h.undo()
        assertEquals(null, h.project.clip("c1")!!.grade)
    }

    @Test
    fun scope_falls_back_to_project_and_project_scope_has_only_color_nodes() {
        assertEquals(LightModeModel.Scope.PROJECT, LightModeModel.effectiveScope(LightModeModel.Scope.CLIP, clipGradeable = false))
        assertEquals(LightModeModel.Scope.CLIP, LightModeModel.effectiveScope(LightModeModel.Scope.CLIP, clipGradeable = true))
        assertEquals(LightModeModel.Scope.PROJECT, LightModeModel.effectiveScope(LightModeModel.Scope.PROJECT, clipGradeable = true))

        val project = GradeEditorCapabilities.forProject()
        assertEquals(listOf(EditorCategories.COLOR), LightModeModel.tabs(project))
        assertEquals(listOf(EditorCategories.COLOR_NODES, EditorCategories.COLOR_FILM), LightModeModel.colorSubTabs(project))
        val clip = GradeEditorCapabilities.forClip(SourcePath.MCRAW)
        assertEquals(EditorCategories.ALL, LightModeModel.tabs(clip))
        assertTrue(EditorCategories.FRAME in LightModeModel.tabs(clip))
    }
}
