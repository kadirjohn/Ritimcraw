package com.ritim.ritimcraw.ui.editor.grade

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.grade2.FilmSpec
import com.ritim.ritimcraw.data.grade2.GradeNodeV2
import com.ritim.ritimcraw.ui.editor.NodeOutputOps
import com.ritim.ritimcraw.data.grade2.OutputTransformV2
import com.ritim.ritimcraw.data.timeline.ProjectGrade
import com.ritim.ritimcraw.data.timeline.ProjectGradeBypass
import com.ritim.ritimcraw.data.timeline.ProjectGrades
import com.ritim.ritimcraw.data.timeline.TimelineEdit
import com.ritim.ritimcraw.data.timeline.TimelineHistory
import com.ritim.ritimcraw.data.timeline.TimelineProject

/**
 * WP 5.2: the [GradeScope.Project] editor state (docs/PROJECT_GRADE.md §Editor). Reads and writes the
 * project grade on the TIMELINE's undo history — one history for timeline edits and project color:
 *  - [editNodes] / [editOutput]: value edits merge into one step ([TimelineHistory.applyMerging], key per
 *    gesture kind) until [settle] / [setDragActive] false / a structural edit; structural edits (node
 *    add/remove/enable/reorder, output mode/display switches) are discrete steps;
 *  - [setBypass]: the compare switches, applied UNRECORDED (preview state; the export ignores them);
 *  - the flat develop routes ([previewGrade] / [commitGrade]) do not apply to the project scope
 *    ([GradeEditorCapabilities.flatGrade] = false): they are ignored, nothing is recorded.
 * A read-only project grade (unreadable / newer schema) refuses every edit ([readOnly]).
 *
 * Stateless about rendering: [onProject] hears every new project (persist + re-render; 5.5 wires it).
 */
class ProjectGradeEditorState(
    projectId: String,
    private val history: TimelineHistory,
    private val onProject: (TimelineProject) -> Unit,
    /** The output the project inherits while its own is unset (ProjectGrades.inheritedOutput over the clips). */
    private val inheritedOutput: (TimelineProject) -> OutputTransformV2 = { OutputTransformV2() },
) : GradeEditorState {

    override val scope: GradeScope = GradeScope.Project(projectId)
    override val capabilities: GradeEditorCapabilities = GradeEditorCapabilities.forProject()

    private val projectGrade: ProjectGrade get() = ProjectGrades.gradeOf(history.project)

    /** True when the stored value cannot be edited (reported by the timeline's read report). */
    val readOnly: Boolean get() = ProjectGrades.readOnly(history.project)

    /** The project has no output of its own: [output] shows the inherited one. */
    val outputInherited: Boolean get() = projectGrade.output == null

    val bypass: ProjectGradeBypass get() = projectGrade.bypass

    override val grade: GradeK = GradeK()
    override val nodes: List<GradeNodeV2> get() = projectGrade.nodes
    override val output: OutputTransformV2 get() = projectGrade.output ?: inheritedOutput(history.project)

    override var selectedNode: Int = -1
        private set

    override fun previewGrade(grade: GradeK) = Unit
    override fun commitGrade(grade: GradeK) = Unit

    override fun setDragActive(active: Boolean) {
        if (!active) settle()
    }

    /** Closes the open merged step (the owner's 600 ms pause timer, a gesture end, before undo/redo). */
    fun settle() = history.closeMerge()

    override fun selectNode(index: Int) {
        selectedNode = index
    }

    override fun editNodes(nodes: List<GradeNodeV2>) {
        val before = projectGrade.nodes
        val valueEdit = before.size == nodes.size && before.indices.all { before[it].enabled == nodes[it].enabled }
        write(projectGrade.look().copy(nodes = nodes), if (valueEdit) KEY_NODES else null)
    }

    override fun editOutput(output: OutputTransformV2) {
        val valueEdit = NodeOutputOps.isValueEdit(this.output, output)
        write(projectGrade.look().copy(output = output), if (valueEdit) KEY_OUTPUT else null)
    }

    override val filmSupported: Boolean get() = !readOnly

    override val film: FilmSpec? get() = projectGrade.film

    /** WP 6.6: the project film (`projectGrade.film`), on the timeline history. */
    override fun editFilm(film: FilmSpec?, merge: Boolean) {
        if (film == projectGrade.film) return
        write(projectGrade.look().copy(film = film), if (merge) KEY_FILM else null)
    }

    /** Back to the inherited output (one discrete step). */
    fun inheritOutput() = write(projectGrade.look().copy(output = null), null)

    /** The compare switches: preview only, never an undo step. */
    fun setBypass(bypass: ProjectGradeBypass) {
        if (readOnly) return
        onProject(history.applyUnrecorded(TimelineEdit.SetProjectGradeBypass(bypass)))
    }

    private fun write(look: ProjectGrade, mergeKey: String?) {
        if (readOnly) return
        if (mergeKey == null) history.closeMerge()
        val before = history.project
        val after = history.applyMerging(TimelineEdit.SetProjectGrade(look), mergeKey)
        if (mergeKey == null) history.closeMerge()
        if (after !== before) onProject(after)
    }

    private companion object {
        const val KEY_NODES = "project-grade:nodes"
        const val KEY_OUTPUT = "project-grade:output"
        const val KEY_FILM = "project-grade:film"
    }
}
