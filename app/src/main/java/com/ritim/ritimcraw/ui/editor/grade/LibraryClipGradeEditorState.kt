package com.ritim.ritimcraw.ui.editor.grade

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.grade2.GradeNodeV2
import com.ritim.ritimcraw.data.grade2.OutputTransformV2
import com.ritim.ritimcraw.ui.editor.GradeHistory

/**
 * The library clip editor's [GradeEditorState] (WP 5.4): a thin adapter
 * over the screen's existing edit pipeline. ClipEditorScreen builds one
 * per composition from its current state and its own apply functions, so
 * every panel route lands exactly where the old inline call-site lambdas
 * sent it:
 *
 *  - [previewGrade]  -> applyGradeEdit(g, GradeHistory.SLIDER_GESTURE)
 *  - [setDragActive] -> the slider-tier drag event; on `false` also
 *                       gradeHistory.settle() (closes the undo step)
 *  - [commitGrade] / [resetGrade] -> applyGradeEdit(g) (null cause: a
 *                       discrete undo step, full-tier settle)
 *  - [selectNode] / [editNodes] / [editOutput] -> the screen's node
 *                       selection, applyNodesEdit, applyOutputEdit
 *
 * The adapter holds no state of its own and never renders: persistence,
 * the render pump and the history stay in the screen, untouched by the
 * refactor (GradeEditRoutingTest replays the pre-refactor routes through
 * this class).
 */
class LibraryClipGradeEditorState(
    sourceId: String,
    override val capabilities: GradeEditorCapabilities,
    override val grade: GradeK,
    override val nodes: List<GradeNodeV2>,
    override val output: OutputTransformV2,
    override val selectedNode: Int,
    /** The screen's single recording apply path (applyGradeEdit). */
    private val applyGradeEdit: (grade: GradeK, cause: Any?) -> Unit,
    /** The slider-tier drag edge (SliderTiers DragStarted / DragEnded). */
    private val applyDragTier: (active: Boolean) -> Unit,
    /** Closes the open undo step (gradeHistory.settle). */
    private val settleHistory: () -> Unit,
    private val onSelectNode: (Int) -> Unit,
    private val applyNodesEdit: (List<GradeNodeV2>) -> Unit,
    private val applyOutputEdit: (OutputTransformV2) -> Unit,
    /** WP 6.6: the source's library film (LibraryFilmStore); null = none. */
    override val film: com.ritim.ritimcraw.data.grade2.FilmSpec? = null,
    /** WP 6.6: writes the library film; null = the editor has no film store (the Film tab stays empty). */
    private val applyFilmEdit: ((com.ritim.ritimcraw.data.grade2.FilmSpec?) -> Unit)? = null,
) : GradeEditorState {

    override val filmSupported: Boolean get() = applyFilmEdit != null

    /** The library film is saved per edit (not on the grade's undo history — docs/FILM_PICKER.md). */
    override fun editFilm(film: com.ritim.ritimcraw.data.grade2.FilmSpec?, merge: Boolean) {
        applyFilmEdit?.invoke(film)
    }

    override val scope: GradeScope = GradeScope.LibraryClip(sourceId)

    override fun previewGrade(grade: GradeK) = applyGradeEdit(grade, GradeHistory.SLIDER_GESTURE)

    override fun setDragActive(active: Boolean) {
        applyDragTier(active)
        // Drag end closes the history's open entry, so the NEXT gesture
        // pushes a fresh undo step (feature N7; a tap is a zero-length
        // drag, its start+stop pair closes the entry it opened).
        if (!active) settleHistory()
    }

    override fun commitGrade(grade: GradeK) = applyGradeEdit(grade, null)

    override fun resetGrade(grade: GradeK) = applyGradeEdit(grade, null)

    override fun selectNode(index: Int) = onSelectNode(index)

    override fun editNodes(nodes: List<GradeNodeV2>) = applyNodesEdit(nodes)

    override fun editOutput(output: OutputTransformV2) = applyOutputEdit(output)
}
