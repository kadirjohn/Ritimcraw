package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.ExposureKeyframes
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.grade2.ClipGradeV2
import com.ritim.ritimcraw.data.grade2.OutputTransformV2
import com.ritim.ritimcraw.data.timeline.GradeLibrary
import com.ritim.ritimcraw.data.timeline.ProjectGradeBypass
import com.ritim.ritimcraw.data.timeline.ProjectGrades
import com.ritim.ritimcraw.data.timeline.ProjectStagePlan
import com.ritim.ritimcraw.data.timeline.TimelineExportPlan
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineRenderPlan
import com.ritim.ritimcraw.engine.NodeChainWire
import com.ritim.ritimcraw.export.ClipRenderInputs
import com.ritim.ritimcraw.export.FilmRunTables
import com.ritim.ritimcraw.export.FilmStageArgs
import com.ritim.ritimcraw.export.ProjectStageSession
import com.ritim.ritimcraw.export.TimelineColorParams
import com.ritim.ritimcraw.ui.editor.ExposureKeyframeUi

/**
 * WP 5.3 (docs/PREVIEW_COLOR.md): one clip's preview render request — the export's own parameters
 * ([TimelineColorParams.clipInputs]), with the preview-only bypass applied.
 */
internal class PreviewClipColor(
    val grade: GradeK,
    val lutPath: String?,
    /** The chain the render call takes: the clip's own, or its output-less working chain under a project stage. */
    val chainWire: FloatArray?,
    val lane: ExposureKeyframes,
    /** The render-cache key part of this clip (grade, LUT, chain, stage, films, bypass). */
    val key: Int,
    /** WP 6.6: the clip film (null = none / cannot run) — on the working frame, before the stage. */
    val film: FilmStageArgs? = null,
    /** WP 6.6: the project film on THIS clip (null after D5: the clip's own film wins). */
    val projectFilm: FilmStageArgs? = null,
    /** WP 6.6: the clip render's own part of [key] (no stage / film): the film cards' base frame key. */
    val baseKey: Int = key,
) {
    /** WP 6.6: true when the frame takes the CPU split pass (stage nodes / output, or any film). */
    fun runsPass(stageWire: FloatArray?): Boolean = stageWire != null || film != null || projectFilm != null

    /** True when the exposure lane moves the grade per frame (the render needs the source pts). */
    val needsPts: Boolean get() = !ExposureKeyframeUi.laneIsNeutral(lane)

    /** The grade frame [f] renders with — the export's per-frame fold (ExposureKeyframeUi.gradeAtFrame). */
    fun gradeAt(f: Int, ptsUs: LongArray?): GradeK =
        if (!needsPts) grade else ExposureKeyframeUi.gradeAtFrame(grade, lane, f, ptsUs)
}

/**
 * The timeline preview's colour for one committed project: per-clip render parameters + the project stage
 * the preview runs after the clip render. Built once per project (the plan's own key); [clip] is memoised.
 */
internal class TimelinePreviewColor(
    /** The export's project stage (bypass-free; null = it does not run). */
    val exportStage: ProjectStagePlan?,
    /** The stage the preview applies (bypass-adjusted); null = no stage pass (a ≤1-code Rec.709 round trip). */
    val stageWire: FloatArray?,
    val bypass: ProjectGradeBypass,
    /** WP 6.6: the project film's arguments (bypass-adjusted; null = none / cannot run). */
    val projectFilm: FilmStageArgs? = null,
    private val inputs: (clipId: String, sourceId: String) -> ClipRenderInputs,
) {
    private val memo = HashMap<String, PreviewClipColor>()

    /** True when the preview runs the project stage on its frames. */
    val runsStage: Boolean get() = stageWire != null

    // (WP 1.4) Synchronized: the layered preview thread resolves its layers' colour too.
    fun clip(clipId: String, sourceId: String): PreviewClipColor = synchronized(memo) { clipLocked(clipId, sourceId) }

    private fun clipLocked(clipId: String, sourceId: String): PreviewClipColor = memo.getOrPut(clipId) {
        val stageKey = 31 * (stageWire?.contentHashCode() ?: 0) + filmKey(projectFilm)
        if (bypass.clips) {
            // "Clip colours off": the neutral develop, no LUT, no chain, no clip film (the pre-5.3 look).
            PreviewClipColor(
                NEUTRAL_GRADE, null, null, ExposureKeyframes(), 31 * stageKey + BYPASS_CLIPS_KEY,
                projectFilm = projectFilm, baseKey = BYPASS_CLIPS_KEY,
            )
        } else {
            val i = inputs(clipId, sourceId)
            // The export's rule: a project stage OR a clip film renders the clip's output-less working chain.
            val chain = if (exportStage != null || i.film != null) i.workingChainWire else i.chainWire
            val lane = i.render.grade.develop.exposureKeys
            var k = i.gradeK.hashCode()
            k = 31 * k + (i.lutPath?.hashCode() ?: 0)
            k = 31 * k + (chain?.contentHashCode() ?: 0)
            k = 31 * k + lane.hashCode()
            val base = k
            // D5 (the export's own per-clip flag): a clip film that runs skips the project film.
            val pf = if (i.film != null) null else projectFilm
            k = 31 * k + stageKey
            k = 31 * k + filmKey(i.film)
            k = 31 * k + filmKey(pf)
            PreviewClipColor(i.gradeK, i.lutPath, chain, lane, k, i.film, pf, base)
        }
    }

    /** The cache key of a still clip's frame (only the stage colours a still — the export's rule). */
    val stillKey: Int get() = 31 * (stageWire?.contentHashCode() ?: 0) + filmKey(projectFilm)

    /** WP 6.6: a still takes the stage pass (nodes / output, or the project film — the export's rule). */
    val stillRunsPass: Boolean get() = stageWire != null || projectFilm != null

    companion object {
        private val NEUTRAL_GRADE = GradeK()

        /** The fallback when the colour cannot be resolved: clip colours off, no stage. */
        val NEUTRAL = TimelinePreviewColor(null, null, ProjectGradeBypass(clips = true)) { _, _ ->
            error("unreachable: clip colours are bypassed")
        }
        private const val BYPASS_CLIPS_KEY = 0x5B1C

        /** WP 6.6: a film's part of a cache key (table handle = pack + pair; knobs; seed). */
        fun filmKey(f: FilmStageArgs?): Int {
            if (f == null) return 0
            var k = f.lutHandle.hashCode()
            k = 31 * k + f.exposureEv.hashCode()
            k = 31 * k + f.strength.hashCode()
            k = 31 * k + (f.spatial?.contentHashCode() ?: 0)
            return 31 * k + f.seed
        }

        /**
         * [films] (WP 6.6): the preview's film tables (the export's [FilmRunTables] type, native stage); null =
         * films are not rendered (JVM, no packs) — the preview then shows the film-less colour.
         */
        fun of(
            project: TimelineProject,
            entries: List<TimelineExportPlan.Entry>,
            library: GradeLibrary,
            lutPathFor: (String?) -> String?,
            films: FilmRunTables? = null,
        ): TimelinePreviewColor {
            val stage = TimelineColorParams.stagePlan(project, entries, library, lutPathFor)
            return ofStage(project, stage, library, lutPathFor, films)
        }

        /**
         * (WP 1.4) The LAYERED preview's colour: the layered export's own stage plan
         * ([TimelineColorParams.layeredStagePlan] — it always runs, the compositor speaks working codes),
         * so every layer renders its output-less working chain and the ONE output is the project's.
         */
        fun ofLayered(
            project: TimelineProject,
            plan: TimelineRenderPlan,
            library: GradeLibrary,
            lutPathFor: (String?) -> String?,
            films: FilmRunTables? = null,
        ): TimelinePreviewColor =
            ofStage(project, TimelineColorParams.layeredStagePlan(project, plan, library, lutPathFor), library, lutPathFor, films)

        private fun ofStage(
            project: TimelineProject,
            stage: ProjectStagePlan?,
            library: GradeLibrary,
            lutPathFor: (String?) -> String?,
            films: FilmRunTables?,
        ): TimelinePreviewColor {
            val bypass = ProjectGrades.gradeOf(project).bypass
            val wire = when {
                stage == null -> null
                bypass.project -> outputOnlyWire(stage.output)
                else -> stage.chainWire
            }
            // The export's project film arguments (TimelineMp4Exporter: stagePlan.film -> films.args); the
            // "project colour off" bypass drops it with the nodes.
            val projectFilm = if (bypass.project) null else stage?.film?.let { films?.args(it) }
            return TimelinePreviewColor(stage, wire, bypass, projectFilm) { clipId, sourceId ->
                TimelineColorParams.clipInputs(
                    project.clip(clipId), clipId, sourceId, library, lutPathFor, workingIn = stage != null,
                    films = films,
                )
            }
        }

        /** "Project colour off": the stage keeps the ONE output, drops the nodes (docs/PROJECT_GRADE.md §7). */
        fun outputOnlyWire(output: OutputTransformV2): FloatArray? =
            if (output.mode != OutputTransformV2.MODE_OPENDRT) null
            else NodeChainWire.encode(ClipGradeV2(output = output), emptyList())

        /**
         * The project stage on a display frame ([argb], the clip render with its output-less working chain):
         * into the working space through the inverse Rec.709 OETF, then the project nodes + the ONE output —
         * the export's own display-referred fallback ([ProjectStageSession]). Alpha is kept. Null = the stage
         * failed (the caller shows the ungraded frame).
         */
        fun applyStage(
            argb: IntArray, width: Int, height: Int, wire: FloatArray?, stage: ProjectStageSession,
            /** WP 6.6: the clip film, on the working frame before the stage (the export's order, D4). */
            clipFilm: FilmStageArgs? = null,
            /** WP 6.6: the project film (already null on a clip film's clip — D5). */
            projectFilm: FilmStageArgs? = null,
            /** WP 6.6: the project output frame (the grain's frame, as in the export). */
            frameIndex: Int = 0,
        ): IntArray? {
            val n = width * height
            if (argb.size < n) return null
            val rgb = ByteArray(n * 3)
            for (i in 0 until n) {
                val p = argb[i]
                rgb[3 * i] = (p shr 16).toByte()
                rgb[3 * i + 1] = (p shr 8).toByte()
                rgb[3 * i + 2] = p.toByte()
            }
            val working = stage.displayToWorking(rgb) ?: return null
            // The export's walk: clip film on the working frame (a failure renders without it), then the
            // project nodes + project film + the ONE output (any film -> the display encode only).
            val clipFilmRan = clipFilm != null && stage.applyFilm(working, width, height, clipFilm, frameIndex)
            val out = if (clipFilmRan || projectFilm != null) {
                stage.projectToDisplay(working, width, height, wire, projectFilm, clipFilmRan, frameIndex)
            } else {
                stage.projectToDisplay(working, width, height, wire)
            } ?: return null
            if (out.size < n * 3) return null
            return IntArray(n) { i ->
                (argb[i] and ALPHA) or
                    ((out[3 * i].toInt() and 0xFF) shl 16) or
                    ((out[3 * i + 1].toInt() and 0xFF) shl 8) or
                    (out[3 * i + 2].toInt() and 0xFF)
            }
        }

        private const val ALPHA = -0x1000000 // 0xFF000000
    }
}
