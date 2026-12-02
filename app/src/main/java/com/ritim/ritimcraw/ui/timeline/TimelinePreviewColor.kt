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
import com.ritim.ritimcraw.engine.NodeChainWire
import com.ritim.ritimcraw.export.ClipRenderInputs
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
    /** The render-cache key part of this clip (grade, LUT, chain, stage, bypass). */
    val key: Int,
) {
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
    private val inputs: (clipId: String, sourceId: String) -> ClipRenderInputs,
) {
    private val memo = HashMap<String, PreviewClipColor>()

    /** True when the preview runs the project stage on its frames. */
    val runsStage: Boolean get() = stageWire != null

    fun clip(clipId: String, sourceId: String): PreviewClipColor = memo.getOrPut(clipId) {
        val stageKey = stageWire?.contentHashCode() ?: 0
        if (bypass.clips) {
            // "Clip colours off": the neutral develop, no LUT, no chain (the pre-5.3 preview look).
            PreviewClipColor(NEUTRAL_GRADE, null, null, ExposureKeyframes(), 31 * stageKey + BYPASS_CLIPS_KEY)
        } else {
            val i = inputs(clipId, sourceId)
            val chain = if (exportStage != null) i.workingChainWire else i.chainWire
            val lane = i.render.grade.develop.exposureKeys
            var k = i.gradeK.hashCode()
            k = 31 * k + (i.lutPath?.hashCode() ?: 0)
            k = 31 * k + (chain?.contentHashCode() ?: 0)
            k = 31 * k + lane.hashCode()
            k = 31 * k + stageKey
            PreviewClipColor(i.gradeK, i.lutPath, chain, lane, k)
        }
    }

    /** The cache key of a still clip's frame (only the stage colours a still — the export's rule). */
    val stillKey: Int get() = stageWire?.contentHashCode() ?: 0

    companion object {
        private val NEUTRAL_GRADE = GradeK()

        /** The fallback when the colour cannot be resolved: clip colours off, no stage. */
        val NEUTRAL = TimelinePreviewColor(null, null, ProjectGradeBypass(clips = true)) { _, _ ->
            error("unreachable: clip colours are bypassed")
        }
        private const val BYPASS_CLIPS_KEY = 0x5B1C

        fun of(
            project: TimelineProject,
            entries: List<TimelineExportPlan.Entry>,
            library: GradeLibrary,
            lutPathFor: (String?) -> String?,
        ): TimelinePreviewColor {
            val bypass = ProjectGrades.gradeOf(project).bypass
            val stage = TimelineColorParams.stagePlan(project, entries, library, lutPathFor)
            val wire = when {
                stage == null -> null
                bypass.project -> outputOnlyWire(stage.output)
                else -> stage.chainWire
            }
            return TimelinePreviewColor(stage, wire, bypass) { clipId, sourceId ->
                TimelineColorParams.clipInputs(
                    project.clip(clipId), clipId, sourceId, library, lutPathFor, workingIn = stage != null,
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
        fun applyStage(argb: IntArray, width: Int, height: Int, wire: FloatArray?, stage: ProjectStageSession): IntArray? {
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
            val out = stage.projectToDisplay(working, width, height, wire) ?: return null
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
