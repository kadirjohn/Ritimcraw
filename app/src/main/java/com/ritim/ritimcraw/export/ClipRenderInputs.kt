package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.grade2.OutputTransformV2
import com.ritim.ritimcraw.data.grade2.toGradeKLenient
import com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots
import com.ritim.ritimcraw.data.timeline.ClipRenderGrade
import com.ritim.ritimcraw.data.timeline.GradeLibrary
import com.ritim.ritimcraw.data.timeline.LayerTrack
import com.ritim.ritimcraw.data.timeline.ProjectGrades
import com.ritim.ritimcraw.data.timeline.ProjectStagePlan
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineExportPlan
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineRenderPlan

/** (WP 5.1) What one clip's frames are rendered with (resolved once per clip). */
internal class ClipRenderInputs(
    val render: ClipRenderGrade,
    val gradeK: GradeK,
    val lutPath: String?,
    val chainWire: FloatArray?,
    /** (WP 5.2) The clip chain WITHOUT its output transform (the working-frame render); unused otherwise. */
    val workingChainWire: FloatArray? = null,
    /** (WP 6.3) The clip film's native arguments; null = no clip film (or it cannot run, noted). */
    val film: FilmStageArgs? = null,
)

/**
 * WP 5.3 (docs/PREVIEW_COLOR.md): the ONE place a timeline clip's render parameters and the project stage
 * are derived — the export ([TimelineMp4Exporter]) and the timeline preview call the same functions, so the
 * preview can never drift from the export's colour.
 */
internal object TimelineColorParams {

    /**
     * (WP 5.1, D14) One clip's render inputs — the SAME parameters the library export derives from a
     * grade (Mp4Exporter via AppNav: the GradeK view, `lutPathFor(lutId)`, `ExportStore.chainWireFor(v2)`),
     * here from the clip's snapshot. A legacy-renderer snapshot keeps the pre-5.1 flat path (no chain wire).
     * Missing LUTs are bypassed with a [log] line (never a failed render).
     */
    fun clipInputs(
        clip: TimelineClip?,
        clipId: String,
        sourceId: String,
        library: GradeLibrary,
        lutPathFor: (String?) -> String?,
        workingIn: Boolean,
        log: ((String) -> Unit)? = null,
        films: FilmRunTables? = null,
    ): ClipRenderInputs {
        val render = if (clip != null) {
            ClipGradeSnapshots.renderGrade(clip, library)
        } else {
            val lib = library.gradeFor(sourceId)
            val g = ClipGradeSnapshots.withoutMissingNodeLuts(lib.grade, library)
            ClipRenderGrade(
                g, g.toGradeKLenient(), lib.legacyRenderer != null,
                ClipRenderGrade.Origin.LIBRARY_NO_SNAPSHOT, "the clip is not in the snapshot",
            )
        }
        if (render.origin != ClipRenderGrade.Origin.SNAPSHOT) {
            log?.invoke("timeline grade: clip=$clipId ${render.origin} (${render.note})")
        }
        for (id in ClipGradeSnapshots.missingLuts(render.grade, library)) {
            log?.invoke("timeline grade: clip=$clipId LUT '$id' is missing — bypassed")
        }
        // (WP 6.3) A clip film owns the clip's look tail: the print is display-referred, so the legacy
        // tonemap and the stage-24 output LUT are not rendered (no second tonemap) and the frame takes the
        // working path (output stripped; the display encode comes after the composite).
        val film = films?.args(render.film, clipId)
        if (render.film?.active == true) {
            log?.invoke("timeline film: clip=$clipId pair=${render.film.pairCode} " + (if (film != null) "applied" else "skipped"))
        }
        val working = workingIn || film != null
        val gradeK = if (film != null && (render.gradeK.tonemap != 0 || !render.gradeK.lutId.isNullOrBlank())) {
            log?.invoke("timeline film: clip=$clipId the legacy tonemap / output LUT are not rendered under a film")
            render.gradeK.copy(tonemap = 0, lutId = null)
        } else {
            render.gradeK
        }
        val lutId = if (gradeK.lutId.isNullOrBlank()) null else gradeK.lutId
        val lutPath = lutPathFor(lutId)
        val chainWire = if (render.legacyRenderer) {
            log?.invoke("timeline grade: clip=$clipId legacy renderer — flat grade, no node chain")
            null
        } else {
            ExportStore.chainWireFor(render.grade)
        }
        if (!render.legacyRenderer && chainWire == null &&
            (com.ritim.ritimcraw.engine.GradeV2Usage.activeNodes(render.grade).isNotEmpty() ||
                render.grade.output.mode == OutputTransformV2.MODE_OPENDRT)
        ) {
            log?.invoke("timeline grade: clip=$clipId the node chain could not be encoded — rendered without it")
        }
        val workingChainWire = if (!working || render.legacyRenderer) null
        else ExportStore.chainWireFor(ProjectGrades.withoutOutput(render.grade))
        return ClipRenderInputs(render, gradeK, lutPath, chainWire, workingChainWire, film)
    }

    /**
     * (WP 5.2) The project stage over [entries] (the export plan's own entries — the preview plan reuses
     * them verbatim), or null when it does not run.
     */
    fun stagePlan(
        project: TimelineProject,
        entries: List<TimelineExportPlan.Entry>,
        library: GradeLibrary,
        lutPathFor: (String?) -> String?,
        /** WP 5.9: an HDR delivery forces the stage (see [ProjectGrades.renderPlan]). */
        force: Boolean = false,
    ): ProjectStagePlan? = ProjectGrades.renderPlan(
        project,
        clipOutputs = {
            entries.filterIsInstance<TimelineExportPlan.Entry.Clip>().mapNotNull { e ->
                project.clip(e.clipId)?.let { ClipGradeSnapshots.renderGrade(it, library).grade.output to e.frameCount }
            }
        },
        lutExists = { id -> lutPathFor(id) != null },
        force = force,
    )

    /**
     * (WP 1.3) The project stage of a LAYERED render: always runs (the compositor speaks Working16, so the
     * ONE output transform is the project's), the inherited output weighted over every drawn layer's frames.
     */
    fun layeredStagePlan(
        project: TimelineProject,
        plan: TimelineRenderPlan,
        library: GradeLibrary,
        lutPathFor: (String?) -> String?,
    ): ProjectStagePlan? = ProjectGrades.renderPlan(
        project,
        clipOutputs = {
            val frames = LinkedHashMap<String, Int>()
            fun add(l: LayerTrack?, n: Int) {
                when (l) {
                    is LayerTrack.Clip -> frames[l.clipId] = (frames[l.clipId] ?: 0) + n
                    is LayerTrack.Transition -> { add(l.a, n); add(l.b, n) }
                    else -> {}
                }
            }
            for (run in plan.runs) for (l in run.layers) add(l, run.frameCount)
            frames.mapNotNull { (id, n) ->
                project.clip(id)?.let { ClipGradeSnapshots.renderGrade(it, library).grade.output to n }
            }
        },
        lutExists = { id -> lutPathFor(id) != null },
        force = true,
    )
}
