package com.ritim.ritimcraw.ui.editor.grade

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.grade2.ClipGradeSnapshot
import com.ritim.ritimcraw.data.grade2.ClipGradeV2
import com.ritim.ritimcraw.data.grade2.FilmSpec
import com.ritim.ritimcraw.data.grade2.GradeNodeV2
import com.ritim.ritimcraw.data.grade2.OutputTransformV2
import com.ritim.ritimcraw.data.grade2.toClipGradeV2
import com.ritim.ritimcraw.data.grade2.toGradeKLenient
import com.ritim.ritimcraw.data.timeline.ClipGradeRead
import com.ritim.ritimcraw.data.timeline.ClipGradeSnapshotWire
import com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots
import com.ritim.ritimcraw.data.timeline.GradeLibrary
import com.ritim.ritimcraw.data.timeline.SetClipGrade
import com.ritim.ritimcraw.data.timeline.TimelineHistory
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.ui.editor.NodeOutputOps

/**
 * WP 5.5: the [GradeScope.TimelineClip] editor state (docs/LIGHT_MODE.md) — the
 * timeline Light mode's clip scope. Reads and writes ONE clip's grade snapshot
 * (WP 5.1) on the TIMELINE's undo history, with the 5.2 [ProjectGradeEditorState]
 * merge pattern:
 *  - [previewGrade]: a gesture frame; frames merge into ONE step
 *    ([TimelineHistory.applyMerging]) until [setDragActive] false / [settle];
 *    every frame is applied, so the 5.3 preview colour follows live (the pump's
 *    draft tier, then the full tier once the frames stop);
 *  - [commitGrade] / [resetGrade]: discrete steps;
 *  - [editNodes] / [editOutput]: value edits merge, structural edits are discrete.
 *
 * Snapshot rules (docs/CLIP_GRADE_SNAPSHOT.md §11):
 *  - the write is `ClipGradeSnapshotWire.encode(new, previous = clip.grade)` —
 *    unknown members survive, `sourceGradeRevision` is KEPT so the badge says
 *    CLIP_EDITED;
 *  - a clip with no snapshot yet edits a copy of its library grade taken now;
 *  - an unreadable grade (damaged / newer schema) is [readOnly] — "Library
 *    rengini yeniden al" replaces a damaged one;
 *  - a flat (GradeK) write keeps what a GradeK cannot express: the node chain,
 *    the output mode / OpenDRT params, RAW Levels, the exposure lane and the
 *    transform group (crop / stabilization belong to the library source; the
 *    timeline Frame tab edits the clip transform, WP 3.4).
 *
 * Built per composition by the owner (cheap); [onProject] hears every new project.
 */
class TimelineClipGradeEditorState(
    projectId: String,
    val clipId: String,
    private val history: TimelineHistory,
    private val library: GradeLibrary,
    override val capabilities: GradeEditorCapabilities,
    override val selectedNode: Int,
    private val onSelectNode: (Int) -> Unit,
    private val onProject: (TimelineProject) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) : GradeEditorState {

    override val scope: GradeScope = GradeScope.TimelineClip(projectId, clipId)

    private var cachedFor: TimelineProject? = null
    private var cached: ClipGradeSnapshot? = null

    /** The snapshot the panels edit (null = nothing editable). Cached per history project. */
    private fun current(): ClipGradeSnapshot? {
        val p = history.project
        if (cachedFor === p) return cached
        val c = p.clip(clipId)
        val s = if (c == null || !ClipGradeSnapshots.wantsSnapshot(p, c)) {
            null
        } else {
            when (val r = ClipGradeSnapshots.read(c)) {
                is ClipGradeRead.Typed -> r.snapshot
                ClipGradeRead.Absent -> ClipGradeSnapshot.of(library.gradeFor(c.sourceId!!), clock())
                is ClipGradeRead.Unreadable -> null
            }
        }
        cachedFor = p
        cached = s
        return s
    }

    /** True when the clip's grade cannot be edited here (no snapshot-carrying clip, or an unreadable value). */
    val readOnly: Boolean get() = current() == null

    private val v2: ClipGradeV2 get() = current()?.grade ?: ClipGradeSnapshot.NEUTRAL_GRADE

    override val grade: GradeK get() = v2.toGradeKLenient()
    override val nodes: List<GradeNodeV2> get() = v2.nodes
    override val output: OutputTransformV2 get() = v2.output

    override fun previewGrade(grade: GradeK) = write(mergeFlat(v2, grade), KEY_FLAT)

    override fun setDragActive(active: Boolean) {
        if (!active) settle()
    }

    /** Closes the open merged step (gesture end, the owner's pause timer, before undo/redo). */
    fun settle() = history.closeMerge()

    override fun commitGrade(grade: GradeK) = write(mergeFlat(v2, grade), null)

    override fun selectNode(index: Int) = onSelectNode(index)

    override fun editNodes(nodes: List<GradeNodeV2>) {
        val before = v2.nodes
        val valueEdit = before.size == nodes.size && before.indices.all { before[it].enabled == nodes[it].enabled }
        write(v2.copy(nodes = nodes), if (valueEdit) KEY_NODES else null)
    }

    override fun editOutput(output: OutputTransformV2) {
        write(v2.copy(output = output), if (NodeOutputOps.isValueEdit(v2.output, output)) KEY_OUTPUT else null)
    }

    override val filmSupported: Boolean get() = !readOnly

    override val film: FilmSpec? get() = current()?.film

    /** WP 6.6: the clip film on the snapshot (`film` member), on the same history as the grade. */
    override fun editFilm(film: FilmSpec?, merge: Boolean) {
        val base = current() ?: return
        if (film == base.film) return
        writeSnapshot(base.copy(film = film), if (merge) KEY_FILM else null)
    }

    private fun write(next: ClipGradeV2, mergeKey: String?) {
        val base = current() ?: return
        if (next == base.grade) return
        writeSnapshot(base.copy(grade = next), mergeKey)
    }

    private fun writeSnapshot(next: ClipGradeSnapshot, mergeKey: String?) {
        val clip = history.project.clip(clipId) ?: return
        if (mergeKey == null) history.closeMerge()
        val before = history.project
        val value = ClipGradeSnapshotWire.encode(next, previous = clip.grade)
        val after = history.applyMerging(SetClipGrade(clipId, value), mergeKey?.let { "$it:$clipId" })
        if (mergeKey == null) history.closeMerge()
        if (after !== before) onProject(after)
    }

    companion object {
        private const val KEY_FLAT = "clip-grade:flat"
        private const val KEY_NODES = "clip-grade:nodes"
        private const val KEY_OUTPUT = "clip-grade:output"
        private const val KEY_FILM = "clip-grade:film"

        /**
         * [old] with the flat slider values of [g] (GradeStore.putPreservingChain's rule): everything
         * a GradeK cannot express stays — nodes, output mode + OpenDRT, RAW Levels, the exposure lane
         * — and the transform group (library crop / stabilization) is never written from here.
         */
        fun mergeFlat(old: ClipGradeV2, g: GradeK): ClipGradeV2 {
            val fresh = g.toClipGradeV2()
            return old.copy(
                develop = fresh.develop.copy(
                    rawLevels = old.develop.rawLevels,
                    exposureKeys = old.develop.exposureKeys,
                ),
                legacy = fresh.legacy,
                output = old.output.copy(legacy = fresh.output.legacy),
                inputProfile = com.ritim.ritimcraw.data.grade2.InputProfileWire.encode(
                    g.inputProfile,
                    previous = old.inputProfile,
                ),
            )
        }
    }
}
