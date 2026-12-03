package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.engine.NativeSource
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.function.DoublePredicate
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * "Clean frame (stack)" job snapshot (feature-expansion WP 10.3, F10). A
 * job whose [ExportJob.stack] is set merges [frameCount] frames around its
 * [ExportJob.frameIndex] into one cleaner 16-bit CFA DNG (rawedit::stackCfa
 * + writeStackDng). [robustness] is the sheet's ghost-protection value
 * (higher = more tolerant merge, lower = stronger ghost rejection).
 *
 * The REPORT rides the same object once the job is DONE: [used] frames
 * merged (reference included), [rejected] frames of the window left out and
 * their 0-based clip indices. Null before the run.
 *
 * Ultra HDR JPEG output (F9) is not part of this WP: the only output is
 * the DNG ([outputs] is the hook a later WP extends).
 */
data class StackDngSettings(
    val frameCount: Int = 8,
    val robustness: Float = 1.0f,
    val used: Int? = null,
    val rejected: Int? = null,
    val rejectedFrames: List<Int> = emptyList(),
) {
    /** Output files this job writes; the DNG today (F9 adds Ultra HDR). */
    val outputs: List<String> get() = listOf("dng")

    companion object {
        /** The sheet's frame-count choices. */
        val FRAME_COUNTS = listOf(4, 8, 16)

        /** Ghost-protection slider range (stackCfa robustness). */
        const val ROBUSTNESS_MIN = 0.25f
        const val ROBUSTNESS_MAX = 4.0f
    }
}

/** The `stack` wire object in the export store (omit-when-null). */
object StackDngWire {
    const val VERSION = 1

    fun render(s: StackDngSettings): String {
        val sb = StringBuilder()
        sb.append("{\"v\":").append(VERSION)
            .append(",\"frames\":").append(s.frameCount)
            .append(",\"robustness\":").append(if (s.robustness.isFinite()) s.robustness else 1.0f)
        if (s.used != null && s.rejected != null) {
            sb.append(",\"used\":").append(s.used)
                .append(",\"rejected\":").append(s.rejected)
                .append(",\"rejectedFrames\":[")
                .append(s.rejectedFrames.joinToString(","))
                .append(']')
        }
        return sb.append('}').toString()
    }

    /** [raw] = the parsed JSON value; null when this build cannot read it. */
    fun parse(raw: Any?): StackDngSettings? {
        val m = raw as? Map<*, *> ?: return null
        val v = (m["v"] as? Double)?.toInt() ?: return null
        if (v != VERSION) return null
        val frames = (m["frames"] as? Double)?.toInt() ?: return null
        val robustness = (m["robustness"] as? Double)?.toFloat() ?: return null
        return StackDngSettings(
            frameCount = frames,
            robustness = robustness,
            used = (m["used"] as? Double)?.toInt(),
            rejected = (m["rejected"] as? Double)?.toInt(),
            rejectedFrames = (m["rejectedFrames"] as? List<*>)
                ?.mapNotNull { (it as? Double)?.toInt() } ?: emptyList(),
        )
    }
}

/** The native stack boundary, as an interface so the exporter is JVM-testable. */
interface StackRender {
    /** See NativeSource.jniStackDngExport; null on failure. */
    fun render(
        fd: Int,
        job: ExportJob,
        settings: StackDngSettings,
        outPath: String,
        progress: DoublePredicate,
    ): FloatArray?

    fun code(): Int
    fun stage(): Int
    fun detail(): String?
}

internal object NativeStackRender : StackRender {
    override fun render(
        fd: Int,
        job: ExportJob,
        settings: StackDngSettings,
        outPath: String,
        progress: DoublePredicate,
    ): FloatArray? = NativeSource.jniStackDngExport(
        fd, job.frameIndex, settings.frameCount, settings.robustness,
        job.manualRotationDeg,
        job.snapshot.cropX, job.snapshot.cropY, job.snapshot.cropW, job.snapshot.cropH,
        outPath, job.snapshot.dcpHandle, progress,
    )

    override fun code(): Int = NativeSource.jniPreviewErrorCode()
    override fun stage(): Int = NativeSource.jniPreviewErrorStage()
    override fun detail(): String? = NativeSource.previewLastError()
}

/**
 * Runs a stack job on the shared export engine thread (one decoder, the
 * bridge's thread-local error state — the [DngExporter] rule) with the same
 * staging: the DNG is written to `out.partial` and renamed into place only
 * on success. Progress is reported as merged-frame counts out of
 * [StackDngSettings.frameCount]; a cancel (the queue's [onProgress] throws)
 * is turned into `false` for the native predicate, which stops the stack
 * at its next poll — then the exception is rethrown so the queue resolves
 * the job as CANCELLED.
 */
class StackDngExporter(
    private val render: StackRender = NativeStackRender,
    private val engine: ExecutorService = DngExporter.sharedEngine,
) {
    suspend fun export(
        job: ExportJob,
        sourceFd: Int,
        out: File,
        settings: StackDngSettings,
        onProgress: ((framesDone: Int, framesTotal: Int) -> Unit)? = null,
    ): ExportJob {
        val partial = ExportStaging.partial(out)
        val total = settings.frameCount.coerceAtLeast(1)
        val outcome: Result<FloatArray> = suspendCoroutine { cont ->
            try {
                engine.execute {
                    var stop: Throwable? = null
                    // Every native report goes to the queue (its writer
                    // throttles the store), so a cancel lands at the next
                    // report, not only when the frame count moves.
                    val predicate = DoublePredicate { f ->
                        if (stop != null) return@DoublePredicate false
                        val done = (f * total).toInt().coerceIn(0, total)
                        try {
                            onProgress?.invoke(done, total)
                            true
                        } catch (e: Throwable) {
                            stop = e
                            false
                        }
                    }
                    val res: Result<FloatArray> = try {
                        onProgress?.invoke(0, total)
                        val report = render.render(sourceFd, job, settings, partial.absolutePath, predicate)
                        val stopped = stop
                        when {
                            stopped != null -> {
                                ExportStaging.discard(partial)
                                Result.failure(stopped)
                            }
                            report == null -> {
                                ExportStaging.discard(partial)
                                Result.failure(
                                    IllegalStateException(
                                        DngExportErrors.message(render.code(), render.stage(), render.detail())
                                            .replaceFirst("DNG export", "Clean frame export"),
                                    ),
                                )
                            }
                            ExportStaging.finalize(partial, out) -> Result.success(report)
                            else -> {
                                ExportStaging.discard(partial)
                                Result.failure(
                                    IllegalStateException(
                                        "Clean frame export failed (stage: finalize): " +
                                            "the staged file could not be moved — " +
                                            "recovery: check free space and retry",
                                    ),
                                )
                            }
                        }
                    } catch (e: Throwable) {
                        ExportStaging.discard(partial)
                        Result.failure(e)
                    }
                    cont.resume(res)
                }
            } catch (e: RejectedExecutionException) {
                cont.resume(
                    Result.failure(
                        IllegalStateException(
                            "Clean frame export failed (stage: open): export engine unavailable — " +
                                "recovery: retry the export",
                        ),
                    ),
                )
            }
        }
        return outcome.fold(
            onSuccess = { r ->
                onProgress?.invoke(total, total)
                job.copy(state = State.DONE, detail = out.name, stack = reportOf(settings, r))
            },
            onFailure = { e -> job.copy(state = State.FAILED, detail = e.message) },
        )
    }

    companion object {
        /** Native report {used, rejected, meanEffective, indices...} -> settings with the report. */
        fun reportOf(settings: StackDngSettings, r: FloatArray): StackDngSettings =
            settings.copy(
                used = r.getOrNull(0)?.toInt() ?: 0,
                rejected = r.getOrNull(1)?.toInt() ?: 0,
                rejectedFrames = if (r.size > 3) r.drop(3).map { it.toInt() } else emptyList(),
            )
    }
}
