package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.engine.NativeSource
import com.ritim.ritimcraw.export.hevc.HdrStaticInfoCta
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * The native seam of the ProRes writer (WP 8.2): the real one is [NativeProRes] (jni_prores.cpp through
 * [NativeSource]); JVM tests inject a fake. `convert*` writes one double-buffer slot on the caller
 * thread; `encodeSlot`, `writeAudio` and `finish` run on the writer's single worker thread.
 * Boolean doors: false = failed, [lastError] (same thread) says why.
 */
interface ProResNative {
    fun available(): Boolean

    /** Creates/truncates [path] and opens the writer on it. 0 = failure. */
    fun open(path: String, wire: IntArray): Long
    fun convertRgb8(handle: Long, slot: Int, rgb: ByteArray, w: Int, h: Int): Boolean
    fun convertRgb16(handle: Long, slot: Int, rgb: ShortArray, w: Int, h: Int): Boolean
    fun convertI420(handle: Long, slot: Int, i420: ByteArray, w: Int, h: Int): Boolean
    fun convertYuv10(handle: Long, slot: Int, yuv: ShortArray, w: Int, h: Int): Boolean
    fun encodeSlot(handle: Long, slot: Int, ptsFrames: Long): Boolean
    fun writeAudio(handle: Long, pcm: ShortArray, frames: Int, ptsSamples: Long): Boolean
    fun finish(handle: Long): Boolean
    fun release(handle: Long)
    fun lastError(): String?
}

/** The real seam: the output file is opened here and its fd handed (and owned) natively. */
object NativeProRes : ProResNative {
    override fun available(): Boolean = NativeSource.jniProResAvailable()

    override fun open(path: String, wire: IntArray): Long {
        val pfd = android.os.ParcelFileDescriptor.open(
            java.io.File(path),
            android.os.ParcelFileDescriptor.MODE_CREATE or android.os.ParcelFileDescriptor.MODE_TRUNCATE or
                android.os.ParcelFileDescriptor.MODE_READ_WRITE,
        )
        return NativeSource.jniProResOpen(pfd.detachFd(), wire)
    }

    override fun convertRgb8(handle: Long, slot: Int, rgb: ByteArray, w: Int, h: Int) =
        NativeSource.jniProResConvertRgb8(handle, slot, rgb, w, h)

    override fun convertRgb16(handle: Long, slot: Int, rgb: ShortArray, w: Int, h: Int) =
        NativeSource.jniProResConvertRgb16(handle, slot, rgb, w, h)

    override fun convertI420(handle: Long, slot: Int, i420: ByteArray, w: Int, h: Int) =
        NativeSource.jniProResConvertI420(handle, slot, i420, w, h)

    override fun convertYuv10(handle: Long, slot: Int, yuv: ShortArray, w: Int, h: Int) =
        NativeSource.jniProResConvertYuv10(handle, slot, yuv, w, h)

    override fun encodeSlot(handle: Long, slot: Int, ptsFrames: Long) =
        NativeSource.jniProResEncodeSlot(handle, slot, ptsFrames)

    override fun writeAudio(handle: Long, pcm: ShortArray, frames: Int, ptsSamples: Long) =
        NativeSource.jniProResWriteAudio(handle, pcm, frames, ptsSamples)

    override fun finish(handle: Long) = NativeSource.jniProResFinish(handle)

    override fun release(handle: Long) = NativeSource.jniProResRelease(handle)

    override fun lastError(): String? = NativeSource.jniProResLastError()
}

/**
 * The ProRes .mov writer behind the SAME exporter loop as the MediaCodec MP4 writer (WP 8.2, plan D10):
 * prores_ks video (422 family: 10-bit 4:2:2; 4444 family: 10-bit 4:4:4) + PCM audio (24-bit by default)
 * through the minimal LGPL FFmpeg into the exporter's `out.partial` (ExportStaging renames it on success).
 *
 * Frames: the delivery frame itself is preferred ([takesRgbFrames]) — SDR RGB888 or the HDR path's
 * 16-bit signal RGB — and converted to 10-bit Y'CbCr natively (core Yuv422: [1,2,1] left co-sited
 * chroma, the plan's matrix, limited range). Frames that only exist pre-converted (gap/black frames as
 * I420 or 10-bit 4:2:0) are accepted too: their chroma rows are repeated, exact for the solid frames
 * they are.
 *
 * Double buffer, one frame of delay: frame N converts into slot N % 2 on the caller thread while frame
 * N-1 encodes on the writer thread; audio blocks ride the same single writer thread in call order, so
 * the muxer sees exactly the exporter's interleave. A worker failure surfaces at the next call.
 */
class ProResMediaWriter(
    private val native: ProResNative = NativeProRes,
    /** FFmpeg encoder threads (0 = auto). */
    private val encoderThreads: Int = 0,
    /** 24 (the default PCM track) or 16. */
    private val audioBits: Int = 24,
) : Mp4MediaWriter {
    private var plan: ExportPlan? = null
    private var expectConfig = false
    private var handle = 0L
    private var width = 0
    private var height = 0
    private var channels = 0
    private var sampleRate = 0
    private var rateNum = 30
    private var rateDen = 1
    private var slot = 0
    private var pending: Future<*>? = null
    private var finished = false
    private var released = false
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ritim-prores").apply { isDaemon = true }
    }

    override fun configureVideo(plan: ExportPlan) {
        this.plan = plan
    }

    override fun expectVideoConfig() {
        expectConfig = true
    }

    override fun encoderIdentity(): EncoderDiagnostics =
        EncoderDiagnostics(ENCODER_NAME, ENCODER_NAME, hardwareAccelerated = false, softwareOnly = true)

    override fun start(outPath: String, width: Int, height: Int, orientationDeg: Int, sampleRate: Int, channels: Int) {
        check(handle == 0L) { "ProRes writer started twice" }
        if (expectConfig && plan == null) throw IllegalStateException(fail(Mp4ExportErrors.STAGE_CONFIGURE, "no export plan reached the ProRes writer"))
        if (!native.available()) {
            throw IllegalStateException(
                Mp4ExportErrors.kotlinMessage(
                    Mp4ExportErrors.STAGE_CONFIGURE,
                    "ProRes export is not available in this build",
                    "pick H.264 or HEVC in the export options",
                ),
            )
        }
        this.width = width
        this.height = height
        this.sampleRate = sampleRate
        this.channels = channels
        val rate = ProResRates.rational(plan?.fps ?: 30.0)
        rateNum = rate.first
        rateDen = rate.second
        val h = native.open(outPath, configWire(plan, width, height, rateNum, rateDen, sampleRate, channels, audioBits, encoderThreads))
        if (h == 0L) throw IllegalStateException(fail(Mp4ExportErrors.STAGE_CONFIGURE, native.lastError() ?: "the ProRes writer did not open"))
        handle = h
    }

    /** The exporter hands this writer the delivery RGB frame instead of an I420 conversion. */
    override fun takesRgbFrames(): Boolean = true

    override fun writeVideoFrameRgb(ptsUs: Long, rgb: ByteArray, width: Int, height: Int): Boolean {
        submitFrame(ptsUs) { s -> native.convertRgb8(handle, s, rgb, width, height) }
        return true
    }

    override fun writeVideoFrameRgb16(ptsUs: Long, rgb16: ShortArray, width: Int, height: Int): Boolean {
        submitFrame(ptsUs) { s -> native.convertRgb16(handle, s, rgb16, width, height) }
        return true
    }

    override fun writeVideoFrame(ptsUs: Long, i420: ByteArray) {
        submitFrame(ptsUs) { s -> native.convertI420(handle, s, i420, width, height) }
    }

    override fun requestTenBitBufferInput() {}

    override fun writeVideoFrame10(ptsUs: Long, yuv10: ShortArray) {
        submitFrame(ptsUs) { s -> native.convertYuv10(handle, s, yuv10, width, height) }
    }

    override fun writeAudioBlock(ptsUs: Long, pcm: ShortArray) {
        checkOpen()
        if (channels <= 0 || pcm.isEmpty()) return
        val copy = pcm.copyOf() // the caller reuses its block buffer
        val frames = copy.size / channels
        val ptsSamples = Math.round(ptsUs * sampleRate / 1_000_000.0)
        val h = handle
        pending = worker.submit {
            if (!native.writeAudio(h, copy, frames, ptsSamples)) {
                throw IllegalStateException(native.lastError() ?: "PCM block refused")
            }
        }
    }

    override fun finish(): Boolean {
        checkOpen()
        awaitPending()
        val h = handle
        val done = worker.submit<Boolean> { native.finish(h) }
        val ok = try {
            done.get()
        } catch (e: ExecutionException) {
            false
        }
        if (!ok) throw IllegalStateException(fail(Mp4ExportErrors.STAGE_FINALIZE, native.lastErrorOn(worker)))
        finished = true
        return true
    }

    override fun release() {
        if (released) return
        released = true
        // Let an in-flight encode finish before the native object goes away.
        runCatching { pending?.get() }
        worker.shutdown()
        runCatching { worker.awaitTermination(30, TimeUnit.SECONDS) }
        if (handle != 0L) {
            native.release(handle)
            handle = 0L
        }
    }

    /** Convert into this frame's slot (caller thread), wait for the previous encode, queue this one. */
    private fun submitFrame(ptsUs: Long, convert: (Int) -> Boolean) {
        checkOpen()
        val s = slot
        if (!convert(s)) throw IllegalStateException(fail(Mp4ExportErrors.STAGE_ENCODE, native.lastError() ?: "frame conversion refused"))
        awaitPending()
        val pts = ptsFrames(ptsUs)
        val h = handle
        pending = worker.submit {
            if (!native.encodeSlot(h, s, pts)) throw IllegalStateException(native.lastError() ?: "prores_ks refused the frame")
        }
        slot = 1 - s
    }

    private fun awaitPending() {
        val p = pending ?: return
        pending = null
        try {
            p.get()
        } catch (e: ExecutionException) {
            throw IllegalStateException(fail(Mp4ExportErrors.STAGE_ENCODE, e.cause?.message ?: "ProRes encode failed"), e.cause)
        }
    }

    private fun checkOpen() {
        check(handle != 0L && !finished && !released) { "ProRes writer is not open" }
    }

    /** Microseconds -> frame periods of rateDen/rateNum (the native side keeps pts strictly increasing). */
    private fun ptsFrames(ptsUs: Long): Long = Math.round(ptsUs * rateNum / (rateDen * 1_000_000.0))

    private fun fail(stage: String, cause: String) =
        Mp4ExportErrors.kotlinMessage(stage, cause, "retry the export, or pick H.264 or HEVC")

    /** The native last error is thread-local: read it on the worker that failed. */
    private fun ProResNative.lastErrorOn(executor: ExecutorService): String =
        runCatching { executor.submit<String?> { lastError() }.get() }.getOrNull() ?: "the ProRes file could not be finished"

    companion object {
        const val ENCODER_NAME = "prores_ks"

        /** CICP code points (ISO/IEC 23091-2) of the plan's colour tags: primaries, transfer, matrix. */
        fun cicp(tags: ExportColorTags): IntArray = when (tags) {
            ExportColorTags.SDR -> intArrayOf(1, 1, 1)
            ExportColorTags.Hlg -> intArrayOf(9, 18, 9)
            ExportColorTags.Pq -> intArrayOf(9, 16, 9)
        }

        /**
         * The 25-int config wire jni_prores.cpp reads: w, h, rateNum, rateDen, profile, primaries, trc,
         * matrix, hdrStatic, maxCll, maxFall, audioRate, audioChannels, audioBits, threads, mdcv[10].
         * HDR10 (PQ) carries the canonical P3-D65 1000-nit mastering display (the MP4 path's same
         * target); MaxCLL/MaxFALL stay unknown (0) — never a guessed number.
         */
        fun configWire(
            plan: ExportPlan?, w: Int, h: Int, rateNum: Int, rateDen: Int,
            sampleRate: Int, channels: Int, audioBits: Int, threads: Int,
        ): IntArray {
            val profile = ProResProfile.of(plan?.profile) ?: ProResProfile.DEFAULT
            val tags = plan?.colorTags ?: ExportColorTags.SDR
            val c = cicp(tags)
            val pq = tags is ExportColorTags.Pq
            val wire = IntArray(25)
            wire[0] = w; wire[1] = h; wire[2] = rateNum; wire[3] = rateDen; wire[4] = profile.id
            wire[5] = c[0]; wire[6] = c[1]; wire[7] = c[2]
            wire[8] = if (pq) 1 else 0
            wire[9] = 0; wire[10] = 0
            wire[11] = sampleRate; wire[12] = channels; wire[13] = audioBits; wire[14] = threads
            if (pq) {
                val d = HdrStaticInfoCta.P3_D65
                val pairs = listOf(d.r, d.g, d.b, d.white)
                for ((i, p) in pairs.withIndex()) {
                    wire[15 + i * 2] = p.codeX
                    wire[16 + i * 2] = p.codeY
                }
                wire[23] = HdrStaticInfoCta.P3_D65_1000NITS.maxMasteringLuminanceCode
                wire[24] = HdrStaticInfoCta.P3_D65_1000NITS.minMasteringLuminanceCode
            }
            return wire
        }
    }
}
