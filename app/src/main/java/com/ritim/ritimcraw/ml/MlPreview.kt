package com.ritim.ritimcraw.ml

import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.export.ExportEngine
import com.ritim.ritimcraw.export.NativeProjectStage
import com.ritim.ritimcraw.export.ProjectStageSession
import com.ritim.ritimcraw.export.StillWorkingFrame
import com.ritim.ritimcraw.export.TimelineMp4Exporter
import com.ritim.ritimcraw.export.TimelineRef
import java.util.concurrent.RejectedExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/** The two display RGB888 crops of one ML preview (same size, same output transform). */
class MlPreviewResult(
    val before: ByteArray,
    val after: ByteArray,
    val width: Int,
    val height: Int,
    val backend: String,
)

/**
 * WP 11.3 (c): Light mode's one-shot "ML preview" (not live). The timeline's output frame at the playhead is
 * rendered at FULL resolution through the still path ([TimelineMp4Exporter.renderStillWorking], the working
 * frame before the one output transform); a centred [REGION]² crop of it is shown as-is and after the ML
 * denoise, both through the same project output (so a project film's grain lands after the denoise, as it
 * would on a still). Runs on the export engine thread (the decoder and bridge state live there).
 */
class MlPreviewRunner(
    private val exporter: TimelineMp4Exporter,
    private val opener: MlDenoiseOpener,
    private val stage: ProjectStageSession = NativeProjectStage,
) {
    suspend fun run(project: TimelineProject, outputFrame: Int, strength: Float, modelId: String): Result<MlPreviewResult> =
        suspendCoroutine { cont ->
            try {
                ExportEngine.thread.execute {
                    cont.resume(
                        runCatching {
                            exporter.renderStillWorking(TimelineRef.capture("ml-preview", project), outputFrame).use { f ->
                                opener.open(modelId).use { engine -> MlPreview.render(f, stage, engine, strength) }
                            }
                        },
                    )
                }
            } catch (e: RejectedExecutionException) {
                cont.resume(Result.failure(IllegalStateException("the render engine is unavailable")))
            }
        }
}

object MlPreview {
    const val REGION = 512

    /** [x, y, w, h] of the centred crop of at most [size]² in a [w]×[h] frame. */
    fun centre(w: Int, h: Int, size: Int = REGION): IntArray {
        val cw = minOf(w, size)
        val ch = minOf(h, size)
        return intArrayOf((w - cw) / 2, (h - ch) / 2, cw, ch)
    }

    /** The [rect] ([centre]'s shape) of the w*h*3 [codes]. */
    fun crop(codes: ShortArray, w: Int, rect: IntArray): ShortArray {
        val (x, y, cw, ch) = rect
        val out = ShortArray(cw * ch * 3)
        for (row in 0 until ch) {
            System.arraycopy(codes, ((y + row) * w + x) * 3, out, row * cw * 3, cw * 3)
        }
        return out
    }

    /** Engine thread: crop → (output) before, (denoise → output) after. Throws with a readable cause. */
    fun render(f: StillWorkingFrame, stage: ProjectStageSession, engine: MlDenoiseEngine, strength: Float): MlPreviewResult {
        val rect = centre(f.width, f.height)
        val cw = rect[2]
        val ch = rect[3]
        val codes = crop(f.working, f.width, rect)
        fun display(c: ShortArray): ByteArray =
            stage.projectToDisplay(c, cw, ch, f.chainWire, f.film, f.displayEncode, f.frameIndex)
                ?: throw IllegalStateException("the output transform failed")
        val before = display(codes)
        if (!engine.denoiseWorking16(codes, cw, ch, strength)) {
            throw IllegalStateException(engine.lastError() ?: "the denoise failed")
        }
        return MlPreviewResult(before, display(codes), cw, ch, engine.backend)
    }
}
