package com.ritim.ritimcraw.ml

import com.ritim.ritimcraw.data.ProjectJson
import com.ritim.ritimcraw.data.timeline.RenderGraph
import com.ritim.ritimcraw.data.timeline.RenderStage
import com.ritim.ritimcraw.data.timeline.StageFrame

/**
 * WP 11.3 (F7): a job's ML noise reduction snapshot, taken at enqueue like the grade.
 *
 * [strength] 0..1 is the residual weight (rawedit/MlTiling.h); [clipIds] limits a timeline export to
 * those clips (null = every clip; a still job ignores it). [modelId] names the installed model the job
 * was queued with ([MlModelStore]). Null on [com.ritim.ritimcraw.export.ExportJob.mlDenoise] = off, and
 * every export without it is byte-identical to before.
 */
data class MlDenoiseSettings(
    val strength: Float,
    val modelId: String,
    val clipIds: List<String>? = null,
) {
    /** Strength 0 (or NaN) leaves every pixel unchanged: the stage is skipped. */
    val isIdentity: Boolean get() = !(strength > 0f)

    fun appliesTo(clipId: String): Boolean = clipIds == null || clipId in clipIds

    companion object {
        const val DEFAULT_STRENGTH = 0.7f
    }
}

/** The `mlDenoise` wire object in the export store (omit-when-null, its own version). */
object MlDenoiseWire {
    const val VERSION = 1

    fun render(s: MlDenoiseSettings): String {
        val sb = StringBuilder("{\"v\":").append(VERSION)
            .append(",\"strength\":").append(if (s.strength.isFinite()) s.strength else 0f)
            .append(",\"model\":").append(ProjectJson.quote(s.modelId))
        if (s.clipIds != null) {
            sb.append(",\"clips\":").append(s.clipIds.joinToString(",", "[", "]") { ProjectJson.quote(it) })
        }
        return sb.append('}').toString()
    }

    /** [raw] = the parsed JSON value; null when this build cannot read it. */
    fun parse(raw: Any?): MlDenoiseSettings? {
        val m = raw as? Map<*, *> ?: return null
        if ((m["v"] as? Double)?.toInt() != VERSION) return null
        val strength = (m["strength"] as? Double)?.toFloat() ?: return null
        val model = m["model"] as? String ?: return null
        val clips = if (m.containsKey("clips")) {
            (m["clips"] as? List<*>)?.map { it as? String ?: return null } ?: return null
        } else {
            null
        }
        return MlDenoiseSettings(strength.coerceIn(0f, 1f), model, clips)
    }
}

/**
 * One compiled denoiser (production: [com.ritim.ritimcraw.engine.MlDenoiseNative]). Every door works in
 * place and returns false on failure ([lastError] says why). Not thread-safe across calls of one frame.
 */
interface MlDenoiseEngine : AutoCloseable {
    /** "gpu" or "cpu": the backend LiteRT really compiled for. */
    val backend: String

    /** Ops placed on the accelerator / in the graph (-1 = unknown) — the export report. */
    val delegatedOps: Int
    val totalOps: Int

    /** 16-bit DWG/DI working codes (rawedit/ProjectStage.h), w*h*3. */
    fun denoiseWorking16(codes: ShortArray, width: Int, height: Int, strength: Float): Boolean

    /** Display-referred RGB888, w*h*3. */
    fun denoiseRgb888(rgb: ByteArray, width: Int, height: Int, strength: Float): Boolean

    fun lastError(): String?
}

/** Opens the engine of [modelId]; throws IllegalStateException with a user-readable cause. */
fun interface MlDenoiseOpener {
    fun open(modelId: String): MlDenoiseEngine
}

/** What one run's ML stage did, for the export report. */
data class MlDenoiseRun(
    val backend: String?,
    val delegatedOps: Int?,
    val totalOps: Int?,
    /** Null = every frame denoised; else why frames were left as they were. */
    val note: String?,
)

/**
 * WP 11.3 (b): "Quality mode: ML noise reduction (slow)" — a POST_CLIP [RenderStage]. A Working16 frame
 * (the project-stage / layered paths) goes to linear float and back in native code; an RGB888 frame (the
 * flat path) goes through the sRGB curve the model was trained on. The ARGB preview frame is never
 * touched (the preview is not live: Light mode's one-shot "ML preview" shows the effect instead).
 *
 * The engine opens lazily on the first frame (on the export engine thread). A failure — no model, no
 * runtime, a refused frame — stops the stage for the rest of the run (no flicker between denoised and
 * raw frames) and is recorded in [run] for the report; the frames themselves render unchanged.
 */
class MlDenoiseStage(
    private val opener: MlDenoiseOpener,
    private val settings: MlDenoiseSettings,
) : RenderStage, AutoCloseable {

    override val id: String = ID
    override val isIdentity: Boolean get() = settings.isIdentity

    private var engine: MlDenoiseEngine? = null
    private var failure: String? = null
    private var frames = 0

    /** (WP 13.2) Total monotonic time spent in the denoise calls (the export report's "ml" stage). */
    var denoiseNanos: Long = 0L
        private set

    override fun apply(frame: StageFrame) {
        if (failure != null || isIdentity) return
        val e = engine ?: try {
            opener.open(settings.modelId).also { engine = it }
        } catch (t: Throwable) {
            failure = "open: " + (t.message ?: t.javaClass.simpleName)
            return
        }
        val t0 = System.nanoTime()
        val ok = when (frame) {
            is StageFrame.Working16 -> {
                if (frame.codes.size != frame.width * frame.height * 3 || frame.width <= 0) {
                    failure = "frame size ${frame.width}x${frame.height} does not match its buffer"
                    return
                }
                e.denoiseWorking16(frame.codes, frame.width, frame.height, settings.strength)
            }
            is StageFrame.Rgb888 -> {
                if (frame.rgb.size != frame.width * frame.height * 3 || frame.width <= 0) {
                    failure = "frame size ${frame.width}x${frame.height} does not match its buffer"
                    return
                }
                e.denoiseRgb888(frame.rgb, frame.width, frame.height, settings.strength)
            }
            is StageFrame.Argb -> return
        }
        denoiseNanos += System.nanoTime() - t0
        if (ok) frames++ else failure = "frame ${frames + 1}: " + (e.lastError() ?: "denoise failed")
    }

    /** The report record; null when the stage never ran (no frame reached it). */
    fun run(): MlDenoiseRun? {
        val e = engine
        if (e == null && failure == null) return null
        return MlDenoiseRun(
            backend = e?.backend,
            delegatedOps = e?.delegatedOps?.takeIf { it >= 0 },
            totalOps = e?.totalOps?.takeIf { it >= 0 },
            note = failure?.let { if (frames > 0) "$it (after $frames denoised frames)" else it },
        )
    }

    override fun close() {
        engine?.close()
        engine = null
    }

    companion object {
        const val ID = "ml-denoise"

        /**
         * [base] with [stage] FIRST in the POST_CLIP slot of the clips [settings] selects (the
         * acceptance rule: the stage runs only on the selected clips). Null settings or stage, or an
         * identity stage, returns [base] itself — nothing changes per frame.
         */
        fun graph(base: RenderGraph, settings: MlDenoiseSettings?, stage: RenderStage?): RenderGraph {
            if (settings == null || stage == null || stage.isIdentity) return base
            return RenderGraph(
                clipStages = { clipId ->
                    if (settings.appliesTo(clipId)) listOf(stage) + base.postClip(clipId) else base.postClip(clipId)
                },
                compositeStages = base.compositeStages,
            )
        }
    }
}
