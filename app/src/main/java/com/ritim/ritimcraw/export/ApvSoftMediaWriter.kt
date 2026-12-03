package com.ritim.ritimcraw.export

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import com.ritim.ritimcraw.engine.NativeSource
import com.ritim.ritimcraw.export.hevc.HdrStaticInfoCta
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * WP 8.3 (plan D10) — the software APV writer: the Ritimcraw OpenAPV encoder (jni_apv.cpp,
 * apv/ApvSoftEncoder) produces the access units, [MediaMuxer] (MPEG_4, API 36) writes them as a
 * `video/apv` track whose csd-0 is the APV decoder configuration record, beside an AAC-LC track
 * (MediaCodec, the MediaCodec writer's same audio format). Used only when the device's APV verdict
 * is [ApvEncoderChoice.Software]; a MediaCodec APV encoder runs in [MediaCodecMp4Writer] instead.
 *
 * Frames: the delivery frame itself ([takesRgbFrames]: SDR RGB888 or the HDR path's 16-bit signal
 * RGB), converted natively to 10-bit 4:2:2 (core Yuv422, the plan's matrix, limited range);
 * pre-converted gap/black frames (I420, 10-bit 4:2:0) are accepted too (chroma rows repeated).
 *
 * Threading (the ProRes writer's double buffer): frame N converts into slot N % 2 on the caller
 * thread while frame N-1 encodes on the single worker thread; the AAC feed, the muxer and finish
 * all run on that worker in call order, so the muxer sees the exporter's interleave. A worker
 * failure surfaces at the next call.
 */
class ApvSoftMediaWriter(
    /** OpenAPV threads (0 = auto). */
    private val encoderThreads: Int = 0,
) : Mp4MediaWriter {
    private var plan: ExportPlan? = null
    private var expectConfig = false
    private var handle = 0L
    private var width = 0
    private var height = 0
    private var channels = 0
    private var sampleRate = 0
    private var slot = 0
    private var pending: Future<*>? = null

    /** The first worker failure (an audio or encode task); surfaced at the next call. */
    @Volatile
    private var workerError: Throwable? = null
    private var finished = false
    private var released = false

    // ---- worker-thread state (muxer + audio) ----
    private var muxer: MediaMuxer? = null
    private var audioCodec: MediaCodec? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private var muxerStarted = false
    private val held = ArrayList<Held>()

    private class Held(val video: Boolean, val bytes: ByteArray, val ptsUs: Long, val flags: Int)

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ritim-apv").apply { isDaemon = true }
    }

    override fun configureVideo(plan: ExportPlan) {
        this.plan = plan
    }

    override fun expectVideoConfig() {
        expectConfig = true
    }

    override fun encoderIdentity(): EncoderDiagnostics =
        EncoderDiagnostics(Apv.SOFT_ENCODER_NAME, Apv.SOFT_ENCODER_NAME, hardwareAccelerated = false, softwareOnly = true)

    override fun start(outPath: String, width: Int, height: Int, orientationDeg: Int, sampleRate: Int, channels: Int) {
        check(handle == 0L) { "APV writer started twice" }
        val p = plan
        if (p == null) {
            throw IllegalStateException(fail(Mp4ExportErrors.STAGE_CONFIGURE, "no export plan reached the APV writer"))
        }
        if (Build.VERSION.SDK_INT < Apv.MIN_SDK || !NativeSource.jniApvSoftAvailable()) {
            throw IllegalStateException(
                Mp4ExportErrors.kotlinMessage(
                    Mp4ExportErrors.STAGE_CONFIGURE,
                    "software APV export is not available in this build or on this Android version",
                    "pick H.264 or HEVC in the export options",
                ),
            )
        }
        this.width = width
        this.height = height
        this.sampleRate = sampleRate
        this.channels = channels
        val rate = ProResRates.rational(p.fps)
        val h = NativeSource.jniApvSoftOpen(configWire(p, width, height, rate.first, rate.second, encoderThreads))
        if (h == 0L) throw IllegalStateException(fail(Mp4ExportErrors.STAGE_CONFIGURE, NativeSource.jniApvLastError() ?: "the APV encoder did not open"))
        handle = h
        try {
            muxer = MediaMuxer(outPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { it.setOrientationHint(orientationDeg) }
            if (sampleRate > 0 && channels > 0) {
                val spec = ExportFormats.audio(sampleRate, channels, p.audioKbps)
                val f = MediaFormat.createAudioFormat(spec.mime, sampleRate, channels)
                for ((k, v) in spec.values) if (v is Int) f.setInteger(k, v)
                audioCodec = MediaCodec.createEncoderByType(spec.mime).also {
                    it.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    it.start()
                }
            }
        } catch (e: Exception) {
            release()
            throw IllegalStateException(fail(Mp4ExportErrors.STAGE_MUX, "the APV file could not be opened: ${e.message}"), e)
        }
    }

    override fun takesRgbFrames(): Boolean = true

    override fun writeVideoFrameRgb(ptsUs: Long, rgb: ByteArray, width: Int, height: Int): Boolean {
        submitFrame(ptsUs) { s -> NativeSource.jniApvSoftConvertBytes(handle, s, ApvFrameKind.RGB8, rgb) }
        return true
    }

    override fun writeVideoFrameRgb16(ptsUs: Long, rgb16: ShortArray, width: Int, height: Int): Boolean {
        submitFrame(ptsUs) { s -> NativeSource.jniApvSoftConvertShorts(handle, s, ApvFrameKind.RGB16, rgb16) }
        return true
    }

    override fun writeVideoFrame(ptsUs: Long, i420: ByteArray) {
        submitFrame(ptsUs) { s -> NativeSource.jniApvSoftConvertBytes(handle, s, ApvFrameKind.I420, i420) }
    }

    override fun requestTenBitBufferInput() {}

    override fun writeVideoFrame10(ptsUs: Long, yuv10: ShortArray) {
        submitFrame(ptsUs) { s -> NativeSource.jniApvSoftConvertShorts(handle, s, ApvFrameKind.YUV10, yuv10) }
    }

    override fun writeAudioBlock(ptsUs: Long, pcm: ShortArray) {
        checkOpen()
        if (audioCodec == null || pcm.isEmpty()) return
        val copy = pcm.copyOf() // the caller reuses its block buffer
        submit { feedAudio(ptsUs, copy) }
    }

    override fun finish(): Boolean {
        checkOpen()
        awaitPending()
        val done = worker.submit<Boolean> {
            workerError?.let { throw it } // a failed audio block queued after the last frame
            audioCodec?.let { a ->
                val i = a.dequeueInputBuffer(INPUT_TIMEOUT_US)
                if (i >= 0) a.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                val deadline = System.nanoTime() + EOS_DEADLINE_NS
                while (!drainAudio(1_000_000)) {
                    if (System.nanoTime() > deadline) throw IllegalStateException("AAC did not finish within the deadline")
                }
            }
            val m = muxer ?: return@submit false
            if (!muxerStarted) return@submit false
            m.stop()
            true
        }
        val ok = try {
            done.get()
        } catch (e: ExecutionException) {
            throw IllegalStateException(fail(Mp4ExportErrors.STAGE_FINALIZE, e.cause?.message ?: "the APV file could not be finished"), e.cause)
        }
        if (!ok) throw IllegalStateException(fail(Mp4ExportErrors.STAGE_FINALIZE, "the APV file has no complete track"))
        finished = true
        return true
    }

    override fun release() {
        if (released) return
        released = true
        runCatching { pending?.get() }
        worker.shutdown()
        runCatching { worker.awaitTermination(30, TimeUnit.SECONDS) }
        audioCodec?.let { c ->
            runCatching { c.stop() }
            runCatching { c.release() }
        }
        audioCodec = null
        muxer?.let { m -> runCatching { m.release() } }
        muxer = null
        if (handle != 0L) {
            NativeSource.jniApvSoftRelease(handle)
            handle = 0L
        }
        held.clear()
    }

    // ---- frames ----

    /** Convert into this frame's slot (caller thread), wait for the previous encode, queue this one. */
    private fun submitFrame(ptsUs: Long, convert: (Int) -> Boolean) {
        checkOpen()
        val s = slot
        if (!convert(s)) throw IllegalStateException(fail(Mp4ExportErrors.STAGE_ENCODE, NativeSource.jniApvLastError() ?: "frame conversion refused"))
        awaitPending()
        val h = handle
        pending = submit {
            val au = NativeSource.jniApvSoftEncodeSlot(h, s)
                ?: throw IllegalStateException(NativeSource.jniApvLastError() ?: "the APV encoder refused the frame")
            if (videoTrack < 0) addVideoTrack(h)
            write(true, au, ptsUs, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        }
        slot = 1 - s
    }

    /** Worker: the video track from the first AU's configuration record (csd-0) and the plan's tags. */
    private fun addVideoTrack(h: Long) {
        val m = muxer ?: throw IllegalStateException("the APV muxer is gone")
        val record = NativeSource.jniApvSoftConfigRecord(h) ?: throw IllegalStateException("no APV configuration record")
        val p = plan!!
        val f = MediaFormat.createVideoFormat(Apv.MIME, width, height)
        f.setByteBuffer("csd-0", ByteBuffer.wrap(record))
        f.setInteger(MediaFormat.KEY_COLOR_STANDARD, p.colorTags.colorStandard)
        f.setInteger(MediaFormat.KEY_COLOR_RANGE, p.colorTags.colorRange)
        f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, p.colorTags.colorTransfer)
        f.setInteger(MediaFormat.KEY_PROFILE, Apv.profileFor(p.colorTags))
        when (val fps = ExportFormats.frameRateValue(p.fps)) {
            is Int -> f.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            else -> f.setFloat(MediaFormat.KEY_FRAME_RATE, fps.toFloat())
        }
        if (p.colorTags is ExportColorTags.Pq) {
            val blob = HdrStaticInfoCta.P3_D65_1000NITS.blob(HdrStaticInfoCta.P3_D65)
            f.setByteBuffer(HdrStaticInfoCta.KEY_HDR_STATIC_INFO, ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN))
        }
        videoTrack = m.addTrack(f)
        maybeStartMuxer()
    }

    // ---- audio (worker) ----

    private fun feedAudio(ptsUs: Long, pcm: ShortArray) {
        val a = audioCodec ?: return
        val i = a.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (i < 0) throw IllegalStateException("AAC returned no input buffer")
        val buf = a.getInputBuffer(i) ?: throw IllegalStateException("AAC gave no input buffer for this block")
        buf.clear()
        buf.order(ByteOrder.nativeOrder())
        for (s in pcm) buf.putShort(s)
        a.queueInputBuffer(i, 0, pcm.size * 2, ptsUs, 0)
        drainAudio(0)
    }

    /** Drains the AAC output; true once its end of stream was seen. */
    private fun drainAudio(timeoutUs: Long): Boolean {
        val a = audioCodec ?: return true
        val m = muxer ?: return true
        val info = MediaCodec.BufferInfo()
        while (true) {
            val o = a.dequeueOutputBuffer(info, timeoutUs)
            if (o == MediaCodec.INFO_TRY_AGAIN_LATER) return false
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                audioTrack = m.addTrack(a.outputFormat)
                maybeStartMuxer()
                continue
            }
            if (o < 0) continue
            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                val b = a.getOutputBuffer(o)
                if (b != null) {
                    b.position(info.offset)
                    b.limit(info.offset + info.size)
                    val bytes = ByteArray(info.size).also { b.get(it) }
                    write(false, bytes, info.presentationTimeUs, info.flags)
                }
            }
            val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
            a.releaseOutputBuffer(o, false)
            if (eos) return true
        }
    }

    // ---- muxer (worker) ----

    private fun maybeStartMuxer() {
        val m = muxer ?: return
        if (muxerStarted || videoTrack < 0 || (audioCodec != null && audioTrack < 0)) return
        m.start()
        muxerStarted = true
        for (s in held) writeNow(s.video, s.bytes, s.ptsUs, s.flags)
        held.clear()
    }

    private fun write(video: Boolean, bytes: ByteArray, ptsUs: Long, flags: Int) {
        if (muxerStarted) writeNow(video, bytes, ptsUs, flags) else held += Held(video, bytes, ptsUs, flags)
    }

    private fun writeNow(video: Boolean, bytes: ByteArray, ptsUs: Long, flags: Int) {
        val info = MediaCodec.BufferInfo().apply { set(0, bytes.size, ptsUs, flags) }
        muxer!!.writeSampleData(if (video) videoTrack else audioTrack, ByteBuffer.wrap(bytes), info)
    }

    /** Queues [task] on the worker; a failure is kept (the first one) and every later task is skipped. */
    private fun submit(task: () -> Unit): Future<*> = worker.submit {
        if (workerError == null) {
            try {
                task()
            } catch (t: Throwable) {
                workerError = t
            }
        }
    }

    private fun awaitPending() {
        val p = pending
        pending = null
        runCatching { p?.get() }
        throwIfFailed()
    }

    private fun throwIfFailed() {
        val e = workerError ?: return
        throw IllegalStateException(fail(Mp4ExportErrors.STAGE_ENCODE, e.message ?: "APV encode failed"), e)
    }

    private fun checkOpen() {
        check(handle != 0L && !finished && !released) { "APV writer is not open" }
        throwIfFailed()
    }

    private fun fail(stage: String, cause: String) =
        Mp4ExportErrors.kotlinMessage(stage, cause, "retry the export, or pick H.264 or HEVC")

    companion object {
        private const val INPUT_TIMEOUT_US = 10_000_000L
        private const val EOS_DEADLINE_NS = 10_000_000_000L

        /**
         * The 20-int config wire jni_apv.cpp reads: w, h, rateNum, rateDen, primaries, trc, matrix,
         * bitrateKbps, threads, hdrStatic, mdcv[10] (ProRes's mastering-display layout: R, G, B, white
         * x/y in 0.00002 units, max cd/m2, min 0.0001 cd/m2). PQ carries the canonical P3-D65 1000-nit
         * display (the MP4 path's same target).
         */
        fun configWire(plan: ExportPlan, w: Int, h: Int, rateNum: Int, rateDen: Int, threads: Int): IntArray {
            val c = ProResMediaWriter.cicp(plan.colorTags)
            val pq = plan.colorTags is ExportColorTags.Pq
            val wire = IntArray(20)
            wire[0] = w; wire[1] = h; wire[2] = rateNum; wire[3] = rateDen
            wire[4] = c[0]; wire[5] = c[1]; wire[6] = c[2]
            wire[7] = plan.bitrateBps / 1000
            wire[8] = threads
            wire[9] = if (pq) 1 else 0
            if (pq) {
                val d = HdrStaticInfoCta.P3_D65
                for ((i, p) in listOf(d.r, d.g, d.b, d.white).withIndex()) {
                    wire[10 + i * 2] = p.codeX
                    wire[11 + i * 2] = p.codeY
                }
                wire[18] = HdrStaticInfoCta.P3_D65_1000NITS.maxMasteringLuminanceCode
                wire[19] = HdrStaticInfoCta.P3_D65_1000NITS.minMasteringLuminanceCode
            }
            return wire
        }
    }
}
