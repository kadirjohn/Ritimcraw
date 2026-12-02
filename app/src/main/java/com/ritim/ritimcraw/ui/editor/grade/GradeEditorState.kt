package com.ritim.ritimcraw.ui.editor.grade

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.grade2.GradeNodeV2
import com.ritim.ritimcraw.data.grade2.OutputTransformV2
import com.ritim.ritimcraw.engine.SourcePath
import com.ritim.ritimcraw.ui.editor.EditorCategories
import com.ritim.ritimcraw.ui.editor.EditorPreviewLogic

/**
 * WHOSE grade a [GradeEditorState] edits (WP 5.4, plan Faz 5).
 *
 * The grade panels (Light / Color / Detail / Frame) are the same
 * components everywhere; the scope decides where an edit lands and which
 * tools make sense:
 *  - [LibraryClip]: the library clip editor — the source's own grade
 *    (GradeStore + the v2 record). The only scope with a real
 *    implementation today ([LibraryClipGradeEditorState]).
 *  - [TimelineClip]: one clip on a timeline — its own snapshot grade
 *    (WP 5.1 fills it in).
 *  - [Project]: the optional project-wide grade applied on top of every
 *    clip ([ProjectGradeEditorState], WP 5.2). No crop / rotate / stabilization: those
 *    are per-clip framing, not a look.
 */
sealed interface GradeScope {
    data class LibraryClip(val sourceId: String) : GradeScope
    data class TimelineClip(val projectId: String, val clipId: String) : GradeScope
    data class Project(val projectId: String) : GradeScope
}

/**
 * Which tools the panels show for a scope (the "yetenek bayrakları").
 *
 * Each flag is the pure decision the library editor already made from the
 * clip's [SourcePath] — [forClip] reproduces [EditorPreviewLogic] exactly
 * (JVM-pinned in GradeEditorStateTest), so the library editor shows
 * precisely the tools it showed before WP 5.4.
 */
data class GradeEditorCapabilities(
    /** Highlight Recovery + the CFA-stage switches (MCRAW: [EditorPreviewLogic.showRawStageToggles]). */
    val rawStageToggles: Boolean,
    /** The Wheels sub-tab (MCRAW: [EditorPreviewLogic.showColorTools]). */
    val colorTools: Boolean,
    /** The temporal NR group on the Detail tab (MCRAW: [EditorPreviewLogic.showTemporalNr]). */
    val temporalNr: Boolean,
    /** The Stabilize sub-tab ([EditorPreviewLogic.showStabilization]). */
    val stabilization: Boolean,
    /** Whether the Frame tab exists at all (false for the project grade). */
    val frameTab: Boolean,
    /**
     * WP 5.2: whether the flat develop sliders ([GradeEditorState.grade] routes) apply. False for the project
     * grade: it is a node graph + output only (develop stages run per clip, before the composite).
     */
    val flatGrade: Boolean = true,
) {
    /** The main tabs to offer, in navigation order ([EditorCategories.ALL] minus a scope's missing Frame tab). */
    val visibleTabs: List<Int>
        get() = if (frameTab) EditorCategories.ALL else EditorCategories.ALL - EditorCategories.FRAME

    /** The Color sub-tabs this scope offers (the row and the body read the same list). */
    val visibleColorSubTabs: List<Int>
        get() = EditorCategories.visibleColorSubTabs(colorTools)

    /** The Frame sub-tabs this scope offers; empty when there is no Frame tab. */
    val visibleFrameSubTabs: List<Int>
        get() = if (frameTab) EditorCategories.visibleFrameSubTabs(stabilization) else emptyList()

    companion object {
        /** A clip's tools (library clip today; a timeline clip in WP 5.1 — same source, same tools). */
        fun forClip(path: SourcePath): GradeEditorCapabilities = GradeEditorCapabilities(
            rawStageToggles = EditorPreviewLogic.showRawStageToggles(path),
            colorTools = EditorPreviewLogic.showColorTools(path),
            temporalNr = EditorPreviewLogic.showTemporalNr(path),
            stabilization = EditorPreviewLogic.showStabilization(path),
            frameTab = true,
        )

        /**
         * The project grade's tools: only what applies to EVERY clip kind on
         * a timeline (the source-specific MCRAW stages would be dead controls
         * over encoded clips) and no framing (no Frame tab: crop, rotate and
         * stabilization are per clip). WP 5.2 may widen this.
         */
        fun forProject(): GradeEditorCapabilities = GradeEditorCapabilities(
            rawStageToggles = false,
            colorTools = false,
            temporalNr = false,
            stabilization = false,
            frameTab = false,
            flatGrade = false,
        )
    }
}

/**
 * The read/write surface the grade panels need (WP 5.4). The panels are
 * stateless: they render [grade] / [nodes] / [output] and report every
 * user action through these methods; the owner (the library editor today,
 * the timeline's Light mode in WP 5.5) decides how an edit is persisted,
 * rendered and recorded on its undo history.
 *
 * EDIT ROUTES — the undo contract every implementation keeps:
 *  - [previewGrade]: one frame of a continuous gesture (slider drag, wheel
 *    drag, a tap-to-position jump). Frames between [setDragActive] true and
 *    false coalesce into ONE undo step; the preview may render at a
 *    cheaper drag tier.
 *  - [setDragActive]: the gesture edge. `false` closes the open step, so
 *    the next gesture is a new undo step.
 *  - [commitGrade]: a discrete edit (switches, segmented choices, LUT and
 *    tone-mapping picks, crop aspect / group reset): its own undo step,
 *    rendered at the full tier immediately.
 *  - [resetGrade]: a double-tap reset of one control: a discrete step like
 *    [commitGrade] (kept separate so an owner may label or treat resets
 *    differently; the library editor routes both identically).
 *  - [editNodes] / [editOutput]: the v2 node chain and output transform;
 *    value edits (slider drags) merge into one step, structural edits
 *    (add/remove/enable/reorder, mode switches) are discrete.
 *
 * The grade model, its serialization and the render calls are NOT part of
 * this contract; an implementation forwards to whatever pipeline its
 * scope already has.
 */
interface GradeEditorState {
    /** Where the edits land. */
    val scope: GradeScope

    /** Which tools the panels offer for [scope]. */
    val capabilities: GradeEditorCapabilities

    /** The current flat grade (the panels' GradeK view of the clip's ClipGradeV2 develop/legacy groups). */
    val grade: GradeK

    /** The current v2 node chain (ClipGradeV2.nodes). */
    val nodes: List<GradeNodeV2>

    /** The current v2 output transform (ClipGradeV2.output). */
    val output: OutputTransformV2

    /** The node the Nodes body has open; a negative value means the Output chip is open. */
    val selectedNode: Int

    /** One frame of a continuous gesture (coalesces into the open undo step). */
    fun previewGrade(grade: GradeK)

    /** The gesture edge: `false` closes the open undo step. */
    fun setDragActive(active: Boolean)

    /** A discrete edit: its own undo step. */
    fun commitGrade(grade: GradeK)

    /** A double-tap reset of one control: a discrete step (default: [commitGrade]). */
    fun resetGrade(grade: GradeK) = commitGrade(grade)

    /** Selects a node (or the Output chip, negative) in the Nodes body. UI selection, not an edit. */
    fun selectNode(index: Int)

    /** A node-chain edit. */
    fun editNodes(nodes: List<GradeNodeV2>)

    /** An output-transform edit. */
    fun editOutput(output: OutputTransformV2)

    /**
     * WP 6.6 (docs/FILM_PICKER.md): whether this scope owns a film (the clip snapshot's film, the project
     * film, the library film). False = the Film sub-tab shows nothing editable.
     */
    val filmSupported: Boolean get() = false

    /** The scope's film; null = none. */
    val film: com.ritim.ritimcraw.data.grade2.FilmSpec? get() = null

    /**
     * A film edit: [merge] = one frame of a slider gesture (coalesces until [setDragActive] false, like the
     * other value edits); false = a discrete step (a card pick, "No film", a reset).
     */
    fun editFilm(film: com.ritim.ritimcraw.data.grade2.FilmSpec?, merge: Boolean) {}
}
