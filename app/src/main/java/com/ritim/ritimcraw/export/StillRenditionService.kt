package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.CropState
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.RotationState
import com.ritim.ritimcraw.data.grade2.ClipGradeV2
import com.ritim.ritimcraw.data.grade2.OutputTransformV2
import com.ritim.ritimcraw.data.timeline.ProjectGrades
import com.ritim.ritimcraw.engine.NodeChainWire
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * WP 9.1 (docs/FEATURE_EXPANSION_PLAN.md F9): one still's WORKING frame — 16-bit DWG/DI working codes
 * (rawedit/ProjectStage.h, w*h*3, row-major) — plus the arguments of the ONE output transform that turns it
 * into a delivery signal. Both renditions of a still (SDR and HDR) are produced from this one frame.
 */
class StillWorkingFrame(
    val working: ShortArray,
    val width: Int,
    val height: Int,
    /** The project stage's NodeChainWire (nodes + output); null = no nodes and the Rec.709 output. */
    val chainWire: FloatArray?,
    /** The project film (null = none). */
    val film: FilmStageArgs?,
    /** A film already ran on these pixels: the output is the display encode only (D5). */
    val displayEncode: Boolean,
    /** The project output frame (the film grain's frame); 0 for a library still. */
    val frameIndex: Int,
    /** Clockwise degrees the pixels must turn to be upright (0/90/180/270) — the writer's EXIF orientation. */
    val orientationDeg: Int = 0,
    private val onClose: () -> Unit = {},
) : AutoCloseable {
    init {
        require(width > 0 && height > 0 && working.size == width * height * 3) {
            "working frame must hold ${width * height * 3} values for ${width}x$height, got ${working.size}"
        }
    }

    override fun close() = onClose()
}

/** Where a still's working frame comes from (engine thread only; [stage] = the service's stage). */
fun interface StillWorkingSource {
    fun render(stage: ProjectStageSession): StillWorkingFrame
}

/**
 * The two renditions of one still. [sdr]: display RGB888 (Rec.709 OETF codes — the sRGB-tagged SDR
 * primary); [hdr]: BT.2100 signal RGB, BT.2020 primaries, HLG or PQ per [hdrDelivery], 16-bit full-scale
 * codes. Either may be null when it was not asked for.
 */
class StillRendition(
    val width: Int,
    val height: Int,
    val sdr: ByteArray?,
    val hdr: ShortArray?,
    val hdrDelivery: HdrDelivery,
    val orientationDeg: Int,
)

/**
 * WP 9.1: source (a library clip + frame, or a timeline + output frame) -> ONE working frame -> two outputs:
 * SDR through [ProjectStageSession.projectToDisplay] and HDR through [ProjectStageSession.projectToHdr]
 * (HLG or PQ) — the same stage calls, with the same arguments, the timeline export's delivery tail makes.
 * The model-level API the photo export sheet (WP 9.4) calls; [UltraHdrWriter] (WP 9.2) packs the result.
 */
class StillRenditionService(
    private val stage: ProjectStageSession = NativeProjectStage,
    private val engine: ExecutorService = ExportEngine.thread,
) {
    /**
     * Renders [source] once and returns its renditions: SDR when [sdr], HDR when [hdr] is HLG/PQ. Engine
     * thread only. Throws IllegalStateException (stage + cause + recovery wording) on failure.
     */
    fun render(source: StillWorkingSource, hdr: HdrDelivery, sdr: Boolean = true): StillRendition {
        require(sdr || hdr != HdrDelivery.NONE) { "a still needs at least one rendition" }
        source.render(stage).use { f ->
            val sdrRgb = if (!sdr) null else stage.projectToDisplay(
                f.working, f.width, f.height, f.chainWire, f.film, f.displayEncode, f.frameIndex,
            ) ?: throw IllegalStateException(message("sdr output", "the SDR output transform failed"))
            val hdrRgb = if (hdr == HdrDelivery.NONE) null else stage.projectToHdr(
                f.working, f.width, f.height, f.chainWire, f.film, f.displayEncode, f.frameIndex, hdr,
            ) ?: throw IllegalStateException(message("hdr output", "the ${hdr.name} output transform failed"))
            return StillRendition(f.width, f.height, sdrRgb, hdrRgb, hdr, f.orientationDeg)
        }
    }

    /** [render] on the export engine thread (the decoder and the bridge's error state live there). */
    suspend fun renderOnEngine(source: StillWorkingSource, hdr: HdrDelivery, sdr: Boolean = true): Result<StillRendition> =
        suspendCoroutine { cont ->
            try {
                engine.execute { cont.resume(runCatching { render(source, hdr, sdr) }) }
            } catch (e: RejectedExecutionException) {
                cont.resume(Result.failure(IllegalStateException(message("open", "export engine unavailable"))))
            }
        }

    private fun message(stage: String, cause: String): String =
        "Still export failed (stage: $stage): $cause — recovery: retry the export"
}

/**
 * WP 9.1: a LIBRARY clip's frame as a still — the timeline's single-clip working path
 * ([TimelineColorParams.clipInputs] with the working door): [Mp4Session.renderFrameWorking] with the clip
 * chain minus its output, then the clip's own output as the ONE stage output (what
 * [ProjectGrades.renderPlan] inherits for a one-clip timeline with no project grade). The library HDR movie
 * export folds the same output to its HLG/PQ 1000-nit display; the stage's HDR door is that fold for a CPU
 * frame. Crop/straighten (the grade's own) are cut on the working frame in source space; the orientation
 * travels to the writer as EXIF.
 */
class LibraryStillSource(
    private val session: Mp4Session,
    private val sourceFd: Int,
    private val frameIndex: Int,
    private val grade: GradeK,
    /** The v2 snapshot; null = a legacy-renderer grade (flat [grade], no node chain). */
    private val gradeV2: ClipGradeV2?,
    private val lutPath: String? = null,
    private val gyroPath: String? = null,
    private val manualRotationDeg: Int = 0,
) : StillWorkingSource {

    override fun render(stage: ProjectStageSession): StillWorkingFrame {
        val info = session.open(sourceFd)
            ?: throw IllegalStateException(Mp4ExportErrors.message(session.code(), session.stage(), session.detail()))
        try {
            val workingChain = gradeV2?.let { ExportStore.chainWireFor(ProjectGrades.withoutOutput(it)) }
            val working = session.renderFrameWorking(info.handle, frameIndex, grade, lutPath, gyroPath, workingChain)
                ?: session.renderFrame(info.handle, frameIndex, grade, lutPath, gyroPath, workingChain)
                    ?.let { stage.displayToWorking(it) }
                ?: throw IllegalStateException(Mp4ExportErrors.message(session.code(), session.stage(), session.detail()))
            val deg = RotationState.effectiveDeg(info.orientationDeg, manualRotationDeg)
            val cut = StillCrop.apply(
                working, info.width, info.height,
                CropState.RectF(grade.cropX, grade.cropY, grade.cropW, grade.cropH), grade.straightenDeg, deg,
            )
            return StillWorkingFrame(cut.rgb16, cut.width, cut.height, stageChainFor(gradeV2), null, false, 0, deg)
        } finally {
            session.close(info.handle)
        }
    }

    companion object {
        /**
         * The one-clip stage chain: no project nodes and the clip's own output — null for the legacy output
         * (the stage's Rec.709 default), the encoded output-only chain for OpenDRT.
         */
        fun stageChainFor(gradeV2: ClipGradeV2?): FloatArray? {
            val output = gradeV2?.output ?: return null
            if (output.mode != OutputTransformV2.MODE_OPENDRT) return null
            return NodeChainWire.encode(ClipGradeV2(output = output), emptyList())
        }
    }
}

/**
 * WP 9.1: a TIMELINE output frame as a still, through the timeline export's own layered walk
 * ([TimelineMp4Exporter.renderStillWorking]). The exporter's project stage should be the service's
 * (production: both [NativeProjectStage]).
 */
class TimelineStillSource(
    private val exporter: TimelineMp4Exporter,
    private val ref: TimelineRef,
    private val outputFrame: Int,
    private val stabAnalyses: Map<String, String?> = emptyMap(),
) : StillWorkingSource {
    override fun render(stage: ProjectStageSession): StillWorkingFrame =
        exporter.renderStillWorking(ref, outputFrame, stabAnalyses)
}

/**
 * WP 9.1: a [ProjectStageSession] that stops the layered executor at its project stage — it keeps the
 * composed working frame and the stage arguments, returns a placeholder signal, and forwards everything
 * else (display -> working, films) to [real].
 */
internal class StillStageCapture(private val real: ProjectStageSession) : ProjectStageSession {
    class Captured(
        val working: ShortArray,
        val chainWire: FloatArray?,
        val film: FilmStageArgs?,
        val displayEncode: Boolean,
        val frameIndex: Int,
    )

    var captured: Captured? = null
        private set

    private fun keep(
        working: ShortArray, chainWire: FloatArray?, film: FilmStageArgs?, displayEncode: Boolean, frameIndex: Int,
    ) {
        captured = Captured(working.copyOf(), chainWire, film, displayEncode, frameIndex)
    }

    override fun projectToDisplay(working: ShortArray, width: Int, height: Int, chainWire: FloatArray?): ByteArray? {
        keep(working, chainWire, null, false, 0)
        return ByteArray(width * height * 3)
    }

    override fun projectToDisplay(
        working: ShortArray, width: Int, height: Int, chainWire: FloatArray?,
        film: FilmStageArgs?, displayEncode: Boolean,
    ): ByteArray? = projectToDisplay(working, width, height, chainWire, film, displayEncode, 0)

    override fun projectToDisplay(
        working: ShortArray, width: Int, height: Int, chainWire: FloatArray?,
        film: FilmStageArgs?, displayEncode: Boolean, frameIndex: Int,
    ): ByteArray? {
        keep(working, chainWire, film, displayEncode, frameIndex)
        return ByteArray(width * height * 3)
    }

    override fun projectToHdr(
        working: ShortArray, width: Int, height: Int, chainWire: FloatArray?,
        film: FilmStageArgs?, displayEncode: Boolean, frameIndex: Int, delivery: HdrDelivery,
    ): ShortArray? {
        keep(working, chainWire, film, displayEncode, frameIndex)
        return ShortArray(width * height * 3)
    }

    override fun displayToWorking(rgb: ByteArray): ShortArray? = real.displayToWorking(rgb)

    override fun applyFilm(working: ShortArray, width: Int, height: Int, film: FilmStageArgs): Boolean =
        real.applyFilm(working, width, height, film)

    override fun applyFilm(working: ShortArray, width: Int, height: Int, film: FilmStageArgs, frameIndex: Int): Boolean =
        real.applyFilm(working, width, height, film, frameIndex)

    override fun loadFilmLut(lut: com.ritim.ritimcraw.film.FilmLut3D): Long = real.loadFilmLut(lut)

    override fun releaseFilmLut(handle: Long) = real.releaseFilmLut(handle)

    override val blackCode: Short get() = real.blackCode
}

/**
 * WP 9.1: [CropState.applyToRgb]'s 16-bit twin for a working frame (3 values per pixel). The frame is in
 * SOURCE space (not rotated), so the effective-upright rect is mapped through [CropState.mapRect] by the
 * effective orientation; straighten commutes with the quarter turns (CropState's own note), so the result
 * is the upright crop seen in the source's orientation.
 */
object StillCrop {
    class Cut(val rgb16: ShortArray, val width: Int, val height: Int)

    fun apply(rgb16: ShortArray, width: Int, height: Int, rect: CropState.RectF, straightenDeg: Float, sourceDeg: Int): Cut {
        require(rgb16.size == width * height * 3) { "rgb16 frame must hold ${width * height * 3} values" }
        val r = CropState.mapRect(rect, sourceDeg)
        val deg = straightenDeg.coerceIn(-CropState.STRAIGHTEN_MAX_DEG, CropState.STRAIGHTEN_MAX_DEG)
        val out = CropState.outputDims(width, height, r)
        if (deg == 0f && CropState.isFull(r) && out.width == width && out.height == height) {
            return Cut(rgb16, width, height)
        }
        val dst = ShortArray(out.width * out.height * 3)
        if (deg == 0f) {
            val px = CropState.pixelRect(r, width, height)
            val x0 = minOf(px.x, width - out.width)
            for (y in 0 until out.height) {
                val srcRow = (px.y + y).coerceAtMost(px.y + px.h - 1)
                System.arraycopy(rgb16, (srcRow * width + x0) * 3, dst, y * out.width * 3, out.width * 3)
            }
            return Cut(dst, out.width, out.height)
        }
        val zoom = CropState.straightenZoom(width, height, r, deg)
        val cx = (r.x + r.w / 2f) * width
        val cy = (r.y + r.h / 2f) * height
        val theta = deg.toDouble() * PI / 180.0
        val c = cos(theta).toFloat()
        val s = sin(theta).toFloat()
        for (oy in 0 until out.height) {
            val dy = (oy + 0.5f) - out.height / 2f
            for (ox in 0 until out.width) {
                val dx = (ox + 0.5f) - out.width / 2f
                val sx = cx + (dx * c + dy * s) / zoom
                val sy = cy + (-dx * s + dy * c) / zoom
                sample(rgb16, width, height, sx, sy, dst, (oy * out.width + ox) * 3)
            }
        }
        return Cut(dst, out.width, out.height)
    }

    /** Bilinear 16-bit sample, clamp-to-edge (CropState's RGB888 sampler, 16-bit). */
    private fun sample(src: ShortArray, w: Int, h: Int, sx: Float, sy: Float, dst: ShortArray, o: Int) {
        val x0 = floor(sx - 0.5f).toInt().coerceIn(0, w - 1)
        val y0 = floor(sy - 0.5f).toInt().coerceIn(0, h - 1)
        val x1 = minOf(x0 + 1, w - 1)
        val y1 = minOf(y0 + 1, h - 1)
        val fx = (sx - 0.5f - x0).coerceIn(0f, 1f)
        val fy = (sy - 0.5f - y0).coerceIn(0f, 1f)
        for (ch in 0 until 3) {
            val p00 = src[(y0 * w + x0) * 3 + ch].toInt() and 0xFFFF
            val p10 = src[(y0 * w + x1) * 3 + ch].toInt() and 0xFFFF
            val p01 = src[(y1 * w + x0) * 3 + ch].toInt() and 0xFFFF
            val p11 = src[(y1 * w + x1) * 3 + ch].toInt() and 0xFFFF
            val top = p00 + (p10 - p00) * fx
            val bottom = p01 + (p11 - p01) * fx
            dst[o + ch] = (top + (bottom - top) * fy + 0.5f).toInt().coerceIn(0, 65535).toShort()
        }
    }
}
