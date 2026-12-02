package com.ritim.ritimcraw.ui.editor.grade

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.grade2.GradeNodeV2
import com.ritim.ritimcraw.data.grade2.OutputTransformV2
import com.ritim.ritimcraw.engine.SourcePath
import com.ritim.ritimcraw.ui.editor.EditorCategories
import com.ritim.ritimcraw.ui.editor.EditorPreviewLogic
import com.ritim.ritimcraw.ui.editor.GradeHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 5.4: the [GradeEditorState] contract's pure parts — scopes,
 * capability flags — and a FAKE in-memory implementation standing in for
 * the timeline-clip (WP 5.1) and project (WP 5.2) scopes, proving the
 * contract is implementable outside the library editor with the same undo
 * semantics.
 */
class GradeEditorStateTest {

    // ---- capabilities ----------------------------------------------------------

    @Test
    fun clip_capabilities_reproduce_the_library_editor_decisions() {
        for (path in SourcePath.entries) {
            val c = GradeEditorCapabilities.forClip(path)
            assertEquals(EditorPreviewLogic.showRawStageToggles(path), c.rawStageToggles)
            assertEquals(EditorPreviewLogic.showColorTools(path), c.colorTools)
            assertEquals(EditorPreviewLogic.showTemporalNr(path), c.temporalNr)
            assertEquals(EditorPreviewLogic.showStabilization(path), c.stabilization)
            assertTrue(c.frameTab)
            assertEquals(EditorCategories.ALL, c.visibleTabs)
            assertEquals(EditorCategories.visibleColorSubTabs(EditorPreviewLogic.showColorTools(path)), c.visibleColorSubTabs)
            assertEquals(EditorCategories.visibleFrameSubTabs(EditorPreviewLogic.showStabilization(path)), c.visibleFrameSubTabs)
        }
    }

    @Test
    fun mcraw_clips_get_the_raw_tools_and_encoded_clips_do_not() {
        val raw = GradeEditorCapabilities.forClip(SourcePath.MCRAW)
        val enc = GradeEditorCapabilities.forClip(SourcePath.ENCODED)
        assertTrue(raw.rawStageToggles && raw.colorTools && raw.temporalNr)
        assertFalse(enc.rawStageToggles || enc.colorTools || enc.temporalNr)
        assertTrue(EditorCategories.COLOR_WHEELS in raw.visibleColorSubTabs)
        assertFalse(EditorCategories.COLOR_WHEELS in enc.visibleColorSubTabs)
    }

    @Test
    fun the_project_grade_has_no_frame_tab_and_no_source_specific_tools() {
        val p = GradeEditorCapabilities.forProject()
        assertFalse(p.frameTab)
        assertFalse(p.stabilization)
        assertFalse(p.rawStageToggles || p.colorTools || p.temporalNr)
        assertEquals(listOf(EditorCategories.LIGHT, EditorCategories.COLOR, EditorCategories.DETAIL), p.visibleTabs)
        assertTrue(p.visibleFrameSubTabs.isEmpty())
        // Balance, Look and Nodes stay: they run on every clip kind.
        assertEquals(
            listOf(EditorCategories.COLOR_BALANCE, EditorCategories.COLOR_LOOK, EditorCategories.COLOR_NODES, EditorCategories.COLOR_FILM),
            p.visibleColorSubTabs,
        )
    }

    // ---- scopes -----------------------------------------------------------------

    @Test
    fun scopes_are_value_types() {
        assertEquals(GradeScope.LibraryClip("a"), GradeScope.LibraryClip("a"))
        assertEquals(GradeScope.TimelineClip("p", "c"), GradeScope.TimelineClip("p", "c"))
        assertNotEquals(GradeScope.TimelineClip("p", "c"), GradeScope.TimelineClip("p", "d"))
        assertNotEquals(GradeScope.Project("p") as GradeScope, GradeScope.LibraryClip("p") as GradeScope)
    }

    // ---- a fake implementation (timeline clip / project scopes) -----------

    /**
     * The minimal honest implementation of the contract: in-memory grade +
     * node chain + output, an undo history with the SAME cause semantics the
     * library editor uses. WP 5.1/5.2 replace this with store-backed states.
     */
    private class FakeGradeEditorState(
        override val scope: GradeScope,
        override val capabilities: GradeEditorCapabilities,
    ) : GradeEditorState {
        override var grade: GradeK = GradeK()
            private set
        override var nodes: List<GradeNodeV2> = emptyList()
            private set
        override var output: OutputTransformV2 = OutputTransformV2()
            private set
        override var selectedNode: Int = 0
            private set
        val history = GradeHistory(grade)
        var dragActive = false
            private set

        override fun previewGrade(grade: GradeK) {
            this.grade = grade
            history.record(grade, GradeHistory.SLIDER_GESTURE)
        }

        override fun setDragActive(active: Boolean) {
            dragActive = active
            if (!active) history.settle()
        }

        override fun commitGrade(grade: GradeK) {
            this.grade = grade
            history.record(grade)
        }

        override fun selectNode(index: Int) { selectedNode = index }

        override fun editNodes(nodes: List<GradeNodeV2>) {
            this.nodes = nodes
            history.recordNodes(nodes)
        }

        override fun editOutput(output: OutputTransformV2) {
            this.output = output
            history.recordOutput(output)
        }
    }

    @Test
    fun a_timeline_clip_state_keeps_the_drag_is_one_step_contract() {
        val s = FakeGradeEditorState(
            GradeScope.TimelineClip("proj", "clip-7"),
            GradeEditorCapabilities.forClip(SourcePath.ENCODED),
        )
        s.setDragActive(true)
        s.previewGrade(GradeK(exposureEv = 0.5f))
        s.previewGrade(GradeK(exposureEv = 1.0f))
        s.setDragActive(false)
        s.commitGrade(GradeK(exposureEv = 1.0f, tonemap = 2))
        assertFalse(s.dragActive)
        assertEquals(GradeK(exposureEv = 1.0f), s.history.undo())
        assertEquals(GradeK(), s.history.undo())
    }

    @Test
    fun reset_defaults_to_a_discrete_commit() {
        val s = FakeGradeEditorState(GradeScope.Project("proj"), GradeEditorCapabilities.forProject())
        s.setDragActive(true)
        s.previewGrade(GradeK(contrast = 20f))
        // The interface's default resetGrade -> commitGrade: its own step,
        // even inside an open gesture.
        s.resetGrade(GradeK())
        s.setDragActive(false)
        assertEquals(GradeK(), s.grade)
        assertEquals(GradeK(contrast = 20f), s.history.undo())
        assertEquals(GradeScope.Project("proj"), s.scope)
        assertFalse(s.capabilities.frameTab)
    }

    @Test
    fun node_and_output_edits_reach_the_state() {
        val s = FakeGradeEditorState(GradeScope.TimelineClip("p", "c"), GradeEditorCapabilities.forClip(SourcePath.MCRAW))
        val chain = listOf(GradeNodeV2(), GradeNodeV2(enabled = false))
        s.editNodes(chain)
        s.selectNode(1)
        assertEquals(chain, s.nodes)
        assertEquals(1, s.selectedNode)
        assertTrue(s.history.canUndo)
    }
}
