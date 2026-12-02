package com.ritim.ritimcraw.ui.editor.grade

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.grade2.GradeNodeV2
import com.ritim.ritimcraw.data.grade2.OutputTransformV2
import com.ritim.ritimcraw.engine.SourcePath
import com.ritim.ritimcraw.ui.editor.GradeHistory
import com.ritim.ritimcraw.ui.editor.SliderSteps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.File

/**
 * WP 5.4 characterization: the library editor's UNDO RECORDING POINTS for
 * the grade panels.
 *
 * Every panel reports through one of a handful of routes: a slider frame
 * (`onChange`), the drag start/end edge (`onDragActiveChange`), and the
 * discrete routes (`onToggleChange`, `onReset`, `onLutSelect`,
 * `onTonemapChange`, `onCropEdit`). Before WP 5.4 the screen wired each
 * route inline at the panel call sites; [legacyRoute] is a verbatim
 * transcription of those lambdas' HISTORY effects (ClipEditorScreen.kt at
 * main d5593f37):
 *
 *  - onChange            -> applyGradeEdit(g, GradeHistory.SLIDER_GESTURE)
 *  - onDragActiveChange  -> tier event; on false: gradeHistory.settle()
 *  - every discrete route-> applyGradeEdit(g)            (null cause)
 *
 * and applyGradeEdit's history effect is gradeHistory.record(g, cause).
 * These scenarios passed on that tree before any code moved; after the
 * refactor the same scenarios replay through the library
 * [GradeEditorState] (see the equivalence tests at the bottom), so the
 * undo steps a user gets from each panel gesture cannot have changed.
 */
class GradeEditRoutingTest {

    /** One panel callback, as the panel bodies emit them. */
    sealed interface PanelEvent {
        data class SliderFrame(val g: GradeK) : PanelEvent
        data class Drag(val active: Boolean) : PanelEvent
        data class Toggle(val g: GradeK) : PanelEvent
        data class Reset(val g: GradeK) : PanelEvent
        data class LutSelect(val g: GradeK) : PanelEvent
        data class Tonemap(val g: GradeK) : PanelEvent
        data class CropEdit(val g: GradeK) : PanelEvent
    }

    /** The pre-refactor call-site wiring's history effect (see class KDoc). */
    private fun legacyRoute(history: GradeHistory, e: PanelEvent) {
        when (e) {
            is PanelEvent.SliderFrame -> history.record(e.g, GradeHistory.SLIDER_GESTURE)
            is PanelEvent.Drag -> if (!e.active) history.settle()
            is PanelEvent.Toggle -> history.record(e.g)
            is PanelEvent.Reset -> history.record(e.g)
            is PanelEvent.LutSelect -> history.record(e.g)
            is PanelEvent.Tonemap -> history.record(e.g)
            is PanelEvent.CropEdit -> history.record(e.g)
        }
    }

    /** Replays [events] and drains the undo stack: the grades each undo restores, top first. */
    private fun undoTrail(events: List<PanelEvent>, route: (GradeHistory, PanelEvent) -> Unit): List<GradeK> {
        val history = GradeHistory(base)
        events.forEach { route(history, it) }
        val trail = mutableListOf<GradeK>()
        while (true) trail.add(history.undo() ?: break)
        return trail
    }

    private val base = GradeK()
    private fun ev(v: Float) = base.copy(exposureEv = v)

    // ---- scenarios (shared by the legacy pins and the equivalence tests) ----

    /** One finger drag over three frames: ONE undo step back to the start. */
    private val oneDrag = listOf(
        PanelEvent.Drag(true),
        PanelEvent.SliderFrame(ev(0.1f)),
        PanelEvent.SliderFrame(ev(0.2f)),
        PanelEvent.SliderFrame(ev(0.3f)),
        PanelEvent.Drag(false),
    )

    /** Two drags in a row: the drag-end settle splits them into two steps. */
    private val twoDrags = oneDrag + listOf(
        PanelEvent.Drag(true),
        PanelEvent.SliderFrame(ev(0.4f)),
        PanelEvent.SliderFrame(ev(0.5f)),
        PanelEvent.Drag(false),
    )

    /** Discrete routes never coalesce, even back to back. */
    private val discretes = listOf(
        PanelEvent.Toggle(base.copy(highlightRecovery = true)),
        PanelEvent.Tonemap(base.copy(highlightRecovery = true, tonemap = 1)),
        PanelEvent.LutSelect(base.copy(highlightRecovery = true, tonemap = 1, lutStrength = 50f)),
        PanelEvent.CropEdit(base.copy(highlightRecovery = true, tonemap = 1, lutStrength = 50f, cropAspect = 1)),
    )

    /** A drag, then a double-tap reset: the reset is its own step. */
    private val dragThenReset = oneDrag + listOf(
        PanelEvent.Reset(SliderSteps.resetToDefault(SliderSteps.Axis.EXPOSURE, ev(0.3f))),
    )

    /** A discrete edit mid-gesture (no drag-end yet) still pushes its own step. */
    private val toggleInsideOpenGesture = listOf(
        PanelEvent.Drag(true),
        PanelEvent.SliderFrame(ev(0.1f)),
        PanelEvent.Toggle(ev(0.1f).copy(highlightRecovery = true)),
        PanelEvent.SliderFrame(ev(0.2f).copy(highlightRecovery = true)),
        PanelEvent.Drag(false),
    )

    private val scenarios = mapOf(
        "oneDrag" to oneDrag,
        "twoDrags" to twoDrags,
        "discretes" to discretes,
        "dragThenReset" to dragThenReset,
        "toggleInsideOpenGesture" to toggleInsideOpenGesture,
    )

    // ---- legacy pins (passed on the pre-refactor tree) -------------------

    @Test
    fun one_drag_is_one_undo_step() {
        assertEquals(listOf(base), undoTrail(oneDrag, ::legacyRoute))
    }

    @Test
    fun drag_end_settles_so_the_next_drag_is_a_new_step() {
        assertEquals(listOf(ev(0.3f), base), undoTrail(twoDrags, ::legacyRoute))
    }

    @Test
    fun discrete_routes_are_one_step_each() {
        val trail = undoTrail(discretes, ::legacyRoute)
        assertEquals(4, trail.size)
        assertEquals(base, trail.last())
    }

    @Test
    fun a_double_tap_reset_is_its_own_step_after_a_drag() {
        assertEquals(listOf(ev(0.3f), base), undoTrail(dragThenReset, ::legacyRoute))
    }

    @Test
    fun a_toggle_inside_an_open_gesture_splits_it() {
        // frame 0.1 (open) | toggle (discrete) | frame 0.2 (new open step)
        val trail = undoTrail(toggleInsideOpenGesture, ::legacyRoute)
        assertEquals(listOf(ev(0.1f).copy(highlightRecovery = true), ev(0.1f), base), trail)
    }

    @Test
    fun the_bottom_is_the_initial_grade() {
        val history = GradeHistory(base)
        oneDrag.forEach { legacyRoute(history, it) }
        history.undo()
        assertNull(history.undo())
    }

    // ---- equivalence: the same scenarios through the library state --------

    /**
     * A [LibraryClipGradeEditorState] whose hooks do what the screen's do to
     * the history (applyGradeEdit records with its cause; the drag-end hook
     * settles), driven the way the panels now drive it: slider frames ->
     * previewGrade, the drag edge -> setDragActive, toggles / LUT / tonemap /
     * crop edits -> commitGrade, double-tap resets -> resetGrade.
     */
    private fun stateRoute(history: GradeHistory, e: PanelEvent) {
        val state = LibraryClipGradeEditorState(
            sourceId = "clip",
            capabilities = GradeEditorCapabilities.forClip(SourcePath.MCRAW),
            grade = base,
            nodes = emptyList(),
            output = OutputTransformV2(),
            selectedNode = 0,
            applyGradeEdit = { g, cause -> history.record(g, cause) },
            applyDragTier = {},
            settleHistory = { history.settle() },
            onSelectNode = {},
            applyNodesEdit = {},
            applyOutputEdit = {},
        )
        when (e) {
            is PanelEvent.SliderFrame -> state.previewGrade(e.g)
            is PanelEvent.Drag -> state.setDragActive(e.active)
            is PanelEvent.Toggle -> state.commitGrade(e.g)
            is PanelEvent.Reset -> state.resetGrade(e.g)
            is PanelEvent.LutSelect -> state.commitGrade(e.g)
            is PanelEvent.Tonemap -> state.commitGrade(e.g)
            is PanelEvent.CropEdit -> state.commitGrade(e.g)
        }
    }

    @Test
    fun the_library_state_records_exactly_the_legacy_undo_steps() {
        for ((name, events) in scenarios) {
            assertEquals(
                "scenario $name",
                undoTrail(events, ::legacyRoute),
                undoTrail(events, ::stateRoute),
            )
        }
    }

    @Test
    fun the_library_state_forwards_each_route_with_the_legacy_cause() {
        val calls = mutableListOf<String>()
        val node = GradeNodeV2()
        val out = OutputTransformV2()
        var causeSeen: Any? = "unset"
        val state = LibraryClipGradeEditorState(
            sourceId = "src-1",
            capabilities = GradeEditorCapabilities.forClip(SourcePath.ENCODED),
            grade = base,
            nodes = listOf(node),
            output = out,
            selectedNode = 0,
            applyGradeEdit = { _, cause -> causeSeen = cause; calls += "apply" },
            applyDragTier = { active -> calls += "tier:$active" },
            settleHistory = { calls += "settle" },
            onSelectNode = { calls += "select:$it" },
            applyNodesEdit = { calls += "nodes:${it.size}" },
            applyOutputEdit = { calls += "output" },
        )
        assertEquals(GradeScope.LibraryClip("src-1"), state.scope)
        state.previewGrade(ev(1f))
        assertSame(GradeHistory.SLIDER_GESTURE, causeSeen)
        state.commitGrade(ev(2f))
        assertNull(causeSeen)
        causeSeen = "unset"
        state.resetGrade(ev(0f))
        assertNull(causeSeen)
        calls.clear()
        state.setDragActive(true)
        state.setDragActive(false)
        state.selectNode(-1)
        state.editNodes(listOf(node, node))
        state.editOutput(out)
        // Drag start: the tier event only; drag end: the tier event THEN
        // the history settle (the old onDragActiveChange lambda's order).
        assertEquals(
            listOf("tier:true", "tier:false", "settle", "select:-1", "nodes:2", "output"),
            calls,
        )
    }

    // ---- the panels' route bindings (source pin) ---------------------------

    /**
     * Each panel binds its old callback names to the state ONCE at the top
     * (`val onChange: ... = state::previewGrade`). This pins every binding,
     * so a panel cannot silently move a control onto another undo route.
     * The legacy column is what the pre-refactor call sites passed: every
     * slider path was applyGradeEdit(g, SLIDER_GESTURE) (= previewGrade),
     * every toggle / choice / reset applyGradeEdit(g) (= commitGrade /
     * resetGrade), and the Frame panel received NO onReset (its default
     * no-op — preserved; see FramePanel).
     */
    @Test
    fun panel_route_bindings_match_the_legacy_call_sites() {
        val expected = mapOf(
            "LightPanel" to mapOf(
                "onChange" to "state::previewGrade",
                "onDragActiveChange" to "state::setDragActive",
                "onReset" to "state::resetGrade",
            ),
            "ColorPanel" to mapOf(
                "onChange" to "state::previewGrade",
                "onDragActiveChange" to "state::setDragActive",
                "onToggleChange" to "state::commitGrade",
                "onReset" to "state::resetGrade",
                "onLutSelect" to "state::commitGrade",
                "onTonemapChange" to "state::commitGrade",
                "onSelectNode" to "state::selectNode",
                "onNodesChange" to "state::editNodes",
                "onOutputChange" to "state::editOutput",
            ),
            "DetailPanel" to mapOf(
                "onChange" to "state::previewGrade",
                "onDragActiveChange" to "state::setDragActive",
                "onToggleChange" to "state::commitGrade",
                "onReset" to "state::resetGrade",
            ),
            "FramePanel" to mapOf(
                "onChange" to "state::previewGrade",
                "onDragActiveChange" to "state::setDragActive",
                "onToggleChange" to "state::commitGrade",
                // was "{}" (legacy no-op), wired deliberately after WP 5.4
                "onReset" to "state::resetGrade",
                "onCropEdit" to "state::commitGrade",
            ),
        )
        val binding = Regex("""^\s+val (on[A-Za-z]+): .+ = (state::[A-Za-z]+|\{\})\s*$""")
        for ((panel, routes) in expected) {
            val src = File(gradeRoot(), "$panel.kt").readLines()
            val start = src.indexOfFirst { it.startsWith("fun $panel(") }
            val end = (start until src.size).first { src[it] == "}" }
            val found = src.subList(start, end).mapNotNull { binding.find(it) }
                .associate { it.groupValues[1] to it.groupValues[2] }
            assertEquals("$panel route bindings", routes, found)
        }
    }

    private fun gradeRoot(): File {
        var dir: File? = File(".").absoluteFile.canonicalFile
        repeat(8) {
            for (suffix in listOf("src/main/java/com/ritim/ritimcraw/ui/editor/grade", "app/src/main/java/com/ritim/ritimcraw/ui/editor/grade")) {
                val c = File(dir, suffix)
                if (c.isDirectory) return c
            }
            dir = dir?.parentFile
        }
        throw AssertionError("cannot locate ui/editor/grade from " + File(".").absolutePath)
    }
}
