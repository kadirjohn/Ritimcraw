package com.ritim.ritimcraw.export

import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import com.ritim.ritimcraw.engine.NativeSource
import java.io.File
import java.nio.ByteBuffer

/**
 * WP 8.3 — the APV trial's codec factory for [EncoderTrialProbe]: the MediaCodec APV encoders
 * ([AndroidTrialCodecs], hardware first) plus the Ritimcraw OpenAPV encoder under
 * [Apv.SOFT_ENCODER_NAME], in [Apv.candidates] order. Muxing (MediaMuxer, `video/apv` + csd-0)
 * and the decode-back (MediaExtractor + the platform APV decoder) are the shared Android edge, so
 * the software encoder is verified by exactly the round trip a hardware one is.
 *
 * Device-gated (no JVM test loads it); the choice on top of it is [ApvEncoderChoice.of].
 */
class ApvTrialCodecs(cacheDir: File) : CodecFactory {
    private val platform = AndroidTrialCodecs(cacheDir)

    /** (name, hardware) of every MediaCodec APV encoder, list order. */
    private val mediaCodec: List<Pair<String, Boolean>> by lazy {
        if (Build.VERSION.SDK_INT < Apv.MIN_SDK) {
            emptyList()
        } else {
            runCatching {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                    .filter { it.isEncoder && !it.isAlias && it.supportedTypes.any { t -> t.equals(Apv.MIME, ignoreCase = true) } }
                    .map { it.name to it.isHardwareAccelerated }
            }.getOrDefault(emptyList())
        }
    }

    fun isHardware(name: String): Boolean = mediaCodec.firstOrNull { it.first == name }?.second ?: false

    override fun candidates(intent: TrialIntent): List<String> =
        if (Build.VERSION.SDK_INT < Apv.MIN_SDK) emptyList() else Apv.candidates(mediaCodec, NativeSource.jniApvSoftAvailable())

    override fun encoder(codecName: String): TrialEncoder =
        if (codecName == Apv.SOFT_ENCODER_NAME) SoftApvTrialEncoder() else platform.encoder(codecName)

    override fun mux(file: File, stream: EncodedStream) = platform.mux(file, stream)

    override fun decodeBack(file: File, intent: TrialIntent): DecodedTrial = platform.decodeBack(file, intent)

    override fun tempFile(): File = platform.tempFile()

    override fun classify(t: Throwable): TrialError = platform.classify(t)

    /** The OpenAPV encoder behind the trial's [TrialEncoder] seam (planar 4:2:2 trial frames, one slot). */
    private class SoftApvTrialEncoder : TrialEncoder {
        private var handle = 0L
        private lateinit var intent: TrialIntent
        private val samples = ArrayList<EncodedSample>()

        override fun configure(intent: TrialIntent) {
            require(intent.mime == Apv.MIME && intent.chroma == Chroma.C422 && intent.bitDepth == 10) { "OpenAPV trial is APV 4:2:2 10-bit" }
            this.intent = intent
            val tags = when (intent.transfer) {
                TrialTransfer.SDR709 -> ExportColorTags.SDR
                TrialTransfer.HLG -> ExportColorTags.Hlg
                TrialTransfer.PQ -> ExportColorTags.Pq
            }
            val c = ProResMediaWriter.cicp(tags)
            val wire = IntArray(20)
            wire[0] = intent.width; wire[1] = intent.height
            wire[2] = intent.rate.num; wire[3] = intent.rate.den
            wire[4] = c[0]; wire[5] = c[1]; wire[6] = c[2]
            wire[7] = Apv.bitrateBps(intent.width, intent.height, intent.rate.num.toDouble() / intent.rate.den) / 1000
            val h = NativeSource.jniApvSoftOpen(wire)
            if (h == 0L) error(NativeSource.jniApvLastError() ?: "OpenAPV did not open")
            handle = h
        }

        override fun start() {}

        override fun feed(frame: TrialFrame, ptsUs: Long) {
            if (!NativeSource.jniApvSoftConvertShorts(handle, 0, ApvFrameKind.PLANAR422, frame.planes)) {
                error(NativeSource.jniApvLastError() ?: "trial frame refused")
            }
            val au = NativeSource.jniApvSoftEncodeSlot(handle, 0) ?: error(NativeSource.jniApvLastError() ?: "OpenAPV refused the frame")
            samples += EncodedSample(au, ptsUs, keyFrame = true)
        }

        override fun finish(): EncodedStream {
            val record = NativeSource.jniApvSoftConfigRecord(handle) ?: error("no APV configuration record")
            val c = Cicp.expected(intent.transfer)
            val f = MediaFormat.createVideoFormat(Apv.MIME, intent.width, intent.height)
            f.setByteBuffer("csd-0", ByteBuffer.wrap(record))
            f.setInteger(MediaFormat.KEY_COLOR_STANDARD, c.standard)
            f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, c.transfer)
            f.setInteger(MediaFormat.KEY_COLOR_RANGE, c.range)
            f.setInteger(MediaFormat.KEY_FRAME_RATE, intent.rate.nominal)
            return EncodedStream(AndroidTrialCodecs.AndroidFormat(f), samples)
        }

        override fun close() {
            if (handle != 0L) {
                NativeSource.jniApvSoftRelease(handle)
                handle = 0L
            }
        }
    }
}
